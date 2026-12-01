package com.acme.orchestration.reporting.crash;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.acme.orchestration.OrchestrationApplication;
import com.acme.orchestration.reporting.support.Db2TestSupport;
import com.acme.orchestration.reporting.support.MqTestSupport;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.jms.Message;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jms.connection.SingleConnectionFactory;
import org.springframework.jms.core.JmsTemplate;

/**
 * FR-11: a pod is killed (SIGKILL) in the middle of a run; MQ backs the trigger out, the redelivered trigger resumes
 * the run on a fresh application, and every group is delivered exactly once.
 */
class CrashRecoveryIT {

    private static final Duration WAIT = Duration.ofSeconds(120);
    private static final int GROUPS = 6;
    private static final int SENDS_BEFORE_CRASH = 2;

    private final NamedParameterJdbcTemplate jdbc = Db2TestSupport.jdbc();

    @Test
    void killedPodRunIsResumedAndEveryGroupIsDeliveredExactlyOnce() throws Exception {
        Db2TestSupport.deleteAll();
        for (int i = 1; i <= GROUPS; i++) {
            Db2TestSupport.insertException("O" + i, "SUB", "G", "5100" + i, "S-1", "BUSINESS", "OPEN", 60);
        }
        ConfigurableApplicationContext fresh = null;
        Process pod = null;
        var reportQueue = new ArrayList<Message>();
        var connectionFactory = new SingleConnectionFactory(MqTestSupport.connectionFactory());
        try {
            var jms = new JmsTemplate(connectionFactory);
            drain(jms, MqTestSupport.TRIGGER_QUEUE);
            drain(jms, MqTestSupport.REPORT_QUEUE);

            pod = startPod();
            await().atMost(WAIT).until(() -> isStarted());
            jms.convertAndSend(MqTestSupport.TRIGGER_QUEUE, "", message -> {
                message.setStringProperty("jobType", "EXCEPTION_REPORT");
                return message;
            });
            await().atMost(WAIT).until(() -> count("SELECT COUNT(*) FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT")
                    == SENDS_BEFORE_CRASH && podLog().contains("PAUSED after " + SENDS_BEFORE_CRASH));

            pod.destroyForcibly();
            assertThat(pod.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("SELECT STATUS FROM ORCH_EXC.REPORT_RUN", Map.of(), String.class))
                    .isEqualTo("IN_PROGRESS");

            fresh = new SpringApplicationBuilder(OrchestrationApplication.class).run(args(Map.of()));
            await().atMost(WAIT).until(() -> "COMPLETED".equals(
                    jdbc.queryForObject("SELECT STATUS FROM ORCH_EXC.REPORT_RUN", Map.of(), String.class)));

            jms.setReceiveTimeout(5_000);
            for (Message m = jms.receive(MqTestSupport.REPORT_QUEUE); m != null;
                    m = jms.receive(MqTestSupport.REPORT_QUEUE)) {
                reportQueue.add(m);
            }
        } finally {
            if (pod != null && pod.isAlive()) {
                pod.destroyForcibly();
            }
            if (fresh != null) {
                fresh.close();
            }
            connectionFactory.destroy();
        }

        var groupKeys = new ArrayList<String>();
        for (Message m : reportQueue) {
            groupKeys.add(m.getStringProperty("groupKey"));
            assertThat(m.getIntProperty("attemptNo")).isEqualTo(1);
            assertThat(m.getIntProperty("reportVersion")).isEqualTo(1);
        }
        assertThat(groupKeys).hasSize(GROUPS).doesNotHaveDuplicates();
        assertThat(count("SELECT COUNT(*) FROM ORCH_EXC.REPORT_RUN")).isEqualTo(1);
        Map<String, Object> run = jdbc.queryForMap("SELECT * FROM ORCH_EXC.REPORT_RUN", Map.of());
        assertThat(run).containsEntry("RUN_SEQ", 1).containsEntry("FILES_FOUND", GROUPS)
                .containsEntry("PDFS_SENT", GROUPS - SENDS_BEFORE_CRASH).containsEntry("PDFS_FAILED", 0);
        assertThat(count("SELECT COUNT(*) FROM ORCH_EXC.REPORT_DELIVERY WHERE STATUS = 'SENT' AND ATTEMPT_COUNT = 1"))
                .isEqualTo(GROUPS);
        assertThat(count("SELECT COUNT(*) FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT")).isEqualTo(GROUPS);
    }

    private Process startPod() throws Exception {
        var command = new ArrayList<String>();
        command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(CrashingPodApplication.class.getName());
        command.addAll(List.of(args(Map.of(
                "spring.main.allow-bean-definition-overriding", "true",
                "reporting.run.parallelism", "1",
                "test.pause-after-sends", Integer.toString(SENDS_BEFORE_CRASH)))));
        Files.createDirectories(podLogFile().getParent());
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(podLogFile().toFile()).start();
    }

    private boolean isStarted() throws Exception {
        return podLog().contains("Started CrashingPodApplication");
    }

    private String podLog() throws Exception {
        return Files.exists(podLogFile()) ? Files.readString(podLogFile()) : "";
    }

    private static Path podLogFile() {
        return Path.of("target", "crash-recovery-pod.log");
    }

    private static String[] args(Map<String, String> overrides) {
        var properties = new LinkedHashMap<String, String>();
        properties.putAll(MqTestSupport.springProperties());
        properties.putAll(Db2TestSupport.springProperties());
        properties.putAll(overrides);
        return properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Map.of(), Integer.class);
    }

    private static void drain(JmsTemplate jms, String queue) {
        jms.setReceiveTimeout(JmsTemplate.RECEIVE_TIMEOUT_NO_WAIT);
        while (jms.receive(queue) != null) {
            // discard leftovers
        }
    }
}
