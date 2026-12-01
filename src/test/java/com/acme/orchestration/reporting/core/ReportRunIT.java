package com.acme.orchestration.reporting.core;

import static com.acme.orchestration.reporting.support.Db2TestSupport.insertCaseItem;
import static com.acme.orchestration.reporting.support.Db2TestSupport.insertException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.acme.orchestration.OrchestrationApplication;
import com.acme.orchestration.reporting.support.Db2TestSupport;
import com.acme.orchestration.reporting.support.MqTestSupport;
import java.sql.Date;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.jms.BytesMessage;
import javax.jms.ConnectionFactory;
import javax.jms.JMSException;
import javax.jms.Message;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jms.config.JmsListenerEndpointRegistry;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** End to end on DB2 and MQ: trigger, guard, sync, grouping, PDFs, rerun, and redelivery when DB2 is down. */
@SpringBootTest(classes = OrchestrationApplication.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReportRunIT {

    private static final Duration WAIT = Duration.ofSeconds(60);

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        MqTestSupport.register(registry);
        Db2TestSupport.springProperties().forEach((key, value) -> registry.add(key, () -> value));
    }

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private JmsListenerEndpointRegistry listeners;

    private final NamedParameterJdbcTemplate jdbc = Db2TestSupport.jdbc();
    private final LocalDate today = LocalDate.now(ZoneId.of("America/New_York"));
    private JmsTemplate jms;

    @BeforeEach
    void setUp() {
        jms = new JmsTemplate(connectionFactory);
        jms.setReceiveTimeout(10_000);
    }

    @Test
    @Order(1)
    void triggerCreatesOneRunAndOnePdfPerCourtTypeAndFips() throws Exception {
        Db2TestSupport.deleteAll();
        drain(MqTestSupport.TRIGGER_QUEUE);
        drain(MqTestSupport.REPORT_QUEUE);
        insertException("G1", "SUB", "G", "51001", "S-1", "BUSINESS", "OPEN", 60);
        insertException("G2", "SUB", "G", "51001", "S-2", "BUSINESS", "OPEN", 60);
        insertException("J1", "SUB", "J", "51003", "S-1", "BUSINESS", "OPEN", 60);
        insertException("C1", "SUB", "C", "51059", "S-1", "BUSINESS", "OPEN", 60);
        insertException("C2", "SUB", "C", "51059", "S-3", "BUSINESS", "OPEN", 60);
        insertException("T1", "SUB", "C", "51059", "S-1", "TECHNICAL", "OPEN", 60);
        // guard-resolved: case item COMPLETED after the exception was last seen, outside the settle window
        insertException("R1", "SUB", "G", "51999", "S-1", "BUSINESS", "OPEN", 60);
        insertCaseItem("R1", "COMPLETED", 30);

        trigger("EXCEPTION_REPORT");

        await().atMost(WAIT).until(() -> "COMPLETED".equals(runStatus(1)));
        List<Map<String, Object>> messages = receive(3);
        assertThat(messages).extracting(m -> m.get("groupKey"))
                .containsExactlyInAnyOrder("G-51001", "J-51003", "C-51059");
        assertThat(messages).allSatisfy(m -> {
            assertThat(m).containsEntry("reportType", "EXCEPTION").containsEntry("reportVersion", 1)
                    .containsEntry("attemptNo", 1).containsEntry("reportDate", today.toString());
            assertThat(m.get("sha256")).isEqualTo(ReportRunService.sha256Hex((byte[]) m.get("body")));
            assertThat(new String((byte[]) m.get("body"), 0, 4)).isEqualTo("%PDF");
        });
        assertThat(messages).filteredOn(m -> "G-51001".equals(m.get("groupKey")))
                .extracting(m -> m.get("itemCount")).containsExactly(2);

        assertThat(exceptionStatus("R1")).isEqualTo("RESOLVED");
        assertThat(exceptionStatus("T1")).isEqualTo("OPEN");
        Map<String, Object> run = run(1);
        assertThat(run).containsEntry("PREPARED_COUNT", 1).containsEntry("FILES_FOUND", 3)
                .containsEntry("PDFS_SENT", 3).containsEntry("PDFS_FAILED", 0);
        assertThat(deliveryStatuses()).containsOnly(Map.entry("C-51059", "SENT"), Map.entry("G-51001", "SENT"),
                Map.entry("J-51003", "SENT"));
    }

    @Test
    @Order(2)
    void secondTriggerTheSameDayDoesNothingWhenRerunIsOff() throws Exception {
        trigger("EXCEPTION_REPORT");

        await().atMost(WAIT).until(() -> depth(MqTestSupport.TRIGGER_QUEUE) == 0);
        jms.setReceiveTimeout(3_000);
        assertThat(jms.receive(MqTestSupport.REPORT_QUEUE)).isNull();
        assertThat(runCount()).isEqualTo(1);
    }

    @Test
    @Order(3)
    void rerunSendsVersionTwoAndDropsResolvedGroups() throws Exception {
        jdbc.update("UPDATE ORCH_EXC.ORDER_EXCEPTION SET STATUS = 'RESOLVED' WHERE COURT_TYPE_CODE = 'J'", Map.of());
        listeners.stop();
        try (ConfigurableApplicationContext rerun = startContext(Map.of("reporting.run.allow-same-day-rerun", "true"))) {
            trigger("EXCEPTION_REPORT");

            await().atMost(WAIT).until(() -> "COMPLETED".equals(runStatus(2)));
            List<Map<String, Object>> messages = receive(2);
            assertThat(messages).extracting(m -> m.get("groupKey")).containsExactlyInAnyOrder("G-51001", "C-51059");
            assertThat(messages).extracting(m -> m.get("reportVersion")).containsOnly(2);
            assertThat(messages).extracting(m -> m.get("correlationId")).allSatisfy(
                    id -> assertThat((String) id).endsWith("-2-1"));
        } finally {
            listeners.start();
        }
        assertThat(deliveryStatuses()).containsOnly(Map.entry("C-51059", "SENT"), Map.entry("G-51001", "SENT"),
                Map.entry("J-51003", "NOT_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ORCH_EXC.REPORT_DELIVERY WHERE GROUP_KEY = 'J-51003'"
                + " AND PDF_CONTENT IS NULL", Map.of(), Integer.class)).isEqualTo(1);
        assertThat(run(2)).containsEntry("FILES_FOUND", 2).containsEntry("PDFS_SENT", 2);
    }

    @Test
    @Order(4)
    void triggerIsRedeliveredWhileDb2IsDownAndRunsOnceItIsBack() throws Exception {
        var jdbcTemplate = jdbc.getJdbcTemplate();
        jdbcTemplate.update("DELETE FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT");
        jdbcTemplate.update("DELETE FROM ORCH_EXC.REPORT_DELIVERY");
        jdbcTemplate.update("DELETE FROM ORCH_EXC.REPORT_RUN");
        var failures = new ListAppender<ILoggingEvent>();
        var containerLog = (Logger) LoggerFactory.getLogger(DefaultMessageListenerContainer.class);
        failures.start();

        listeners.stop();
        try {
            try (ConfigurableApplicationContext dbDown = startContext(Map.of(
                    "spring.datasource.url", "jdbc:db2://localhost:1/test",
                    "spring.datasource.hikari.connection-timeout", "1000"))) {
                // attach after startup: Spring Boot re-initializes Logback when a context starts
                containerLog.addAppender(failures);
                trigger("EXCEPTION_REPORT");
                // each failed attempt rolls the trigger back; a second failure proves MQ redelivered it
                await().atMost(WAIT).until(() -> failures.list.stream()
                        .filter(e -> e.getLevel() == Level.WARN).count() >= 2);
            }
            assertThat(runCount()).isZero();
            assertThat(depth(MqTestSupport.TRIGGER_QUEUE)).isEqualTo(1);
        } finally {
            containerLog.detachAppender(failures);
            listeners.start();
        }

        await().atMost(WAIT).until(() -> "COMPLETED".equals(runStatus(1)));
        assertThat(receive(2)).extracting(m -> m.get("groupKey")).containsExactlyInAnyOrder("G-51001", "C-51059");
        assertThat(depth(MqTestSupport.TRIGGER_QUEUE)).isZero();
    }

    // ---- helpers ----

    private ConfigurableApplicationContext startContext(Map<String, String> overrides) {
        var properties = new LinkedHashMap<String, String>();
        properties.putAll(MqTestSupport.springProperties());
        properties.putAll(Db2TestSupport.springProperties());
        properties.putAll(overrides);
        String[] args = properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        return new SpringApplicationBuilder(OrchestrationApplication.class).run(args);
    }

    private void trigger(String jobType) {
        jms.convertAndSend(MqTestSupport.TRIGGER_QUEUE, "", message -> {
            message.setStringProperty("jobType", jobType);
            return message;
        });
    }

    private List<Map<String, Object>> receive(int count) throws JMSException {
        var messages = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < count; i++) {
            Message message = jms.receive(MqTestSupport.REPORT_QUEUE);
            assertThat(message).as("report message %d of %d", i + 1, count).isInstanceOf(BytesMessage.class);
            var bytes = (BytesMessage) message;
            byte[] body = new byte[(int) bytes.getBodyLength()];
            bytes.readBytes(body);
            var values = new LinkedHashMap<String, Object>();
            values.put("body", body);
            values.put("correlationId", bytes.getJMSCorrelationID());
            for (String name : List.of("reportType", "reportId", "reportDate", "groupKey", "sha256", "courtTypeCode",
                    "fipsCode")) {
                values.put(name, bytes.getStringProperty(name));
            }
            for (String name : List.of("reportVersion", "itemCount", "attemptNo")) {
                values.put(name, bytes.getIntProperty(name));
            }
            messages.add(values);
        }
        return messages;
    }

    private void drain(String queue) {
        var drainer = new JmsTemplate(connectionFactory);
        drainer.setReceiveTimeout(JmsTemplate.RECEIVE_TIMEOUT_NO_WAIT);
        while (drainer.receive(queue) != null) {
            // discard leftovers
        }
    }

    private int depth(String queue) {
        return jms.browse(queue, (session, browser) -> {
            int depth = 0;
            for (var e = browser.getEnumeration(); e.hasMoreElements(); e.nextElement()) {
                depth++;
            }
            return depth;
        });
    }

    private String runStatus(int runSeq) {
        List<String> statuses = jdbc.queryForList("SELECT STATUS FROM ORCH_EXC.REPORT_RUN WHERE REPORT_TYPE ="
                + " 'EXCEPTION' AND RUN_DATE = :day AND RUN_SEQ = :seq", Map.of("day", Date.valueOf(today),
                        "seq", runSeq), String.class);
        return statuses.isEmpty() ? null : statuses.get(0);
    }

    private Map<String, Object> run(int runSeq) {
        return jdbc.queryForMap("SELECT * FROM ORCH_EXC.REPORT_RUN WHERE REPORT_TYPE = 'EXCEPTION' AND RUN_DATE = :day"
                + " AND RUN_SEQ = :seq", Map.of("day", Date.valueOf(today), "seq", runSeq));
    }

    private int runCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ORCH_EXC.REPORT_RUN", Map.of(), Integer.class);
    }

    private String exceptionStatus(String orderId) {
        return jdbc.queryForObject("SELECT STATUS FROM ORCH_EXC.ORDER_EXCEPTION WHERE ORDER_ID = :id",
                Map.of("id", orderId), String.class);
    }

    private Map<String, String> deliveryStatuses() {
        return jdbc.queryForList("SELECT GROUP_KEY, STATUS FROM ORCH_EXC.REPORT_DELIVERY", Map.of()).stream()
                .collect(Collectors.toMap(r -> (String) r.get("GROUP_KEY"), r -> (String) r.get("STATUS")));
    }
}
