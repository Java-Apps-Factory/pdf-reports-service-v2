package com.acme.orchestration.reporting.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.acme.orchestration.OrchestrationApplication;
import com.acme.orchestration.reporting.support.Db2TestSupport;
import com.acme.orchestration.reporting.support.MqTestSupport;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.time.Duration;
import java.util.Map;
import javax.jms.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * NFR-2 smoke: 10,000 open exceptions over 600 court type + FIPS combinations. Reports duration, largest PDF and
 * heap against the targets (run under 5 minutes, PDF under 4 MB, heap growth under 200 MB); only completion is
 * asserted, the targets are reported, not gated.
 */
@SpringBootTest(classes = OrchestrationApplication.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PerformanceSmokeIT {

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        MqTestSupport.register(registry);
        Db2TestSupport.springProperties().forEach((key, value) -> registry.add(key, () -> value));
    }

    @Autowired
    private ConnectionFactory connectionFactory;

    @Test
    void tenThousandExceptionsOverSixHundredGroups() throws Exception {
        Db2TestSupport.deleteAll();
        var jms = new JmsTemplate(connectionFactory);
        jms.setReceiveTimeout(JmsTemplate.RECEIVE_TIMEOUT_NO_WAIT);
        while (jms.receive(MqTestSupport.REPORT_QUEUE) != null) {
            // discard leftovers
        }
        Db2TestSupport.jdbc().getJdbcTemplate().update("INSERT INTO ORCH_EXC.ORDER_EXCEPTION (ORDER_ID, CASE_ITEM_ID,"
                + " SUBSYSTEM_CODE, COURT_TYPE_CODE, FIPS_CODE, CODE_SECTION, ERROR_CATEGORY, ERROR_CODE,"
                + " ERROR_MESSAGE, CORRELATION_ID, STATUS, FIRST_SEEN_TS, LAST_SEEN_TS)"
                + " WITH n(i) AS (VALUES 0 UNION ALL SELECT i + 1 FROM n WHERE i < 9999)"
                + " SELECT 'ORD-' || RTRIM(CHAR(i)), 'CI-' || RTRIM(CHAR(i)), 'SUB-' || RTRIM(CHAR(MOD(i, 4))),"
                + " CASE MOD(i, 3) WHEN 0 THEN 'G' WHEN 1 THEN 'J' ELSE 'C' END,"
                + " RTRIM(CHAR(51000 + MOD(i / 3, 200))), '18.2-' || RTRIM(CHAR(MOD(i, 7))), 'BUSINESS', 'E-422',"
                + " 'Business validation failed for the submitted case item; please review the order data ' ||"
                + " RTRIM(CHAR(i)), 'corr-' || RTRIM(CHAR(i)), 'OPEN',"
                + " CURRENT TIMESTAMP - 60 MINUTES, CURRENT TIMESTAMP - 60 MINUTES FROM n");

        var completed = new ListAppender<ILoggingEvent>();
        completed.start();
        var runLog = (Logger) LoggerFactory.getLogger(ReportRunService.class);
        runLog.addAppender(completed);
        long heapBefore = usedHeapAfterGc();
        resetPeaks();
        long started = System.nanoTime();
        try {
            jms.convertAndSend(MqTestSupport.TRIGGER_QUEUE, "", message -> {
                message.setStringProperty("jobType", "EXCEPTION_REPORT");
                return message;
            });
            await().atMost(Duration.ofMinutes(10)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> completed.list.stream()
                            .anyMatch(e -> e.getFormattedMessage().startsWith("event=RPT_RUN_COMPLETED")));
        } finally {
            runLog.detachAppender(completed);
        }
        long wallMs = (System.nanoTime() - started) / 1_000_000;
        long heapPeak = peakHeap();
        long heapAfter = usedHeapAfterGc();

        String line = completed.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("event=RPT_RUN_COMPLETED")).findFirst().orElseThrow();
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        for (String pair : line.split(" ")) {
            String[] kv = pair.split("=", 2);
            fields.put(kv[0], kv[1]);
        }
        jms.setReceiveTimeout(5_000);
        int received = 0;
        while (jms.receive(MqTestSupport.REPORT_QUEUE) != null) {
            received++;
        }

        System.out.printf("%n==== PERFORMANCE SMOKE (NFR-2) ====%n");
        System.out.printf("exceptions=10000 groups=%s sent=%s failed=%s received=%d%n", fields.get("files"),
                fields.get("sent"), fields.get("failed"), received);
        System.out.printf("durationMs=%s (target < 300000) prepareMs=%s produceMs=%s wallMs=%d%n",
                fields.get("durationMs"), fields.get("prepareMs"), fields.get("produceMs"), wallMs);
        System.out.printf("maxPdfBytes=%s (target < 4000000) totalPdfBytes=%s%n", fields.get("maxPdfBytes"),
                fields.get("totalPdfBytes"));
        System.out.printf("heapBeforeMb=%d heapPeakMb=%d heapAfterMb=%d heapGrowthMb=%d (target < 200)%n",
                mb(heapBefore), mb(heapPeak), mb(heapAfter), mb(heapAfter - heapBefore));
        System.out.printf("===================================%n%n");

        assertThat(fields).containsEntry("files", "600").containsEntry("sent", "600").containsEntry("failed", "0");
        assertThat(received).isEqualTo(600);
    }

    private static long usedHeapAfterGc() {
        System.gc();
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static void resetPeaks() {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                pool.resetPeakUsage();
            }
        }
    }

    private static long peakHeap() {
        long peak = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                peak += pool.getPeakUsage().getUsed();
            }
        }
        return peak;
    }

    private static long mb(long bytes) {
        return bytes / (1024 * 1024);
    }
}
