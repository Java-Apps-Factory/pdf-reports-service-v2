package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.orchestration.OrchestrationApplication;
import com.acme.orchestration.reporting.support.Db2TestSupport;
import com.acme.orchestration.reporting.support.MqTestSupport;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.jms.ConnectionFactory;
import javax.jms.Message;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** FR-12: two threads sending the same delivery row at the same time put exactly one message on the queue. */
@SpringBootTest(classes = OrchestrationApplication.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConcurrentClaimIT {

    private static final int ROUNDS = 10;
    private static final LocalDate DAY = LocalDate.of(2026, 1, 15);
    private static final byte[] PDF = "%PDF-1.4 concurrent".getBytes(StandardCharsets.US_ASCII);

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        MqTestSupport.register(registry);
        Db2TestSupport.springProperties().forEach((key, value) -> registry.add(key, () -> value));
    }

    @Autowired
    private ReportSender sender;

    @Autowired
    private ReportDeliveryRepository repository;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Test
    void twoConcurrentClaimAndSendCallsGiveExactlyOneMessage() throws Exception {
        Db2TestSupport.deleteAll();
        var jms = new JmsTemplate(connectionFactory);
        jms.setReceiveTimeout(JmsTemplate.RECEIVE_TIMEOUT_NO_WAIT);
        while (jms.receive(MqTestSupport.REPORT_QUEUE) != null) {
            // discard leftovers
        }

        var pool = Executors.newFixedThreadPool(2);
        var outcomes = new ArrayList<ReportSender.Outcome>();
        try {
            for (int round = 0; round < ROUNDS; round++) {
                var file = new ReportFile("G-" + round, Map.of("courtTypeCode", "G"), 1, () -> PDF);
                ReportDelivery delivery = repository.upsertForRun("CONCURRENT", DAY, 1,
                        "CONCURRENT-" + DAY + "-G-" + round, file, PDF, "a".repeat(64)).orElseThrow();
                var barrier = new CyclicBarrier(2);
                Callable<ReportSender.Outcome> send = () -> {
                    barrier.await();
                    return sender.claimAndSend(delivery, PDF);
                };
                List<Future<ReportSender.Outcome>> results = pool.invokeAll(List.of(send, send));
                var roundOutcomes = new ArrayList<ReportSender.Outcome>();
                for (Future<ReportSender.Outcome> result : results) {
                    roundOutcomes.add(result.get());
                }
                assertThat(roundOutcomes).as("round %d", round)
                        .containsExactlyInAnyOrder(ReportSender.Outcome.SENT, ReportSender.Outcome.SKIPPED);
                outcomes.addAll(roundOutcomes);
            }
        } finally {
            pool.shutdownNow();
        }

        jms.setReceiveTimeout(5_000);
        var correlationIds = new ArrayList<String>();
        for (Message m = jms.receive(MqTestSupport.REPORT_QUEUE); m != null;
                m = jms.receive(MqTestSupport.REPORT_QUEUE)) {
            correlationIds.add(m.getJMSCorrelationID());
        }
        assertThat(correlationIds).hasSize(ROUNDS).doesNotHaveDuplicates()
                .allSatisfy(id -> assertThat(id).endsWith("-1-1"));
        assertThat(Db2TestSupport.jdbc().queryForObject("SELECT COUNT(*) FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT",
                Map.of(), Integer.class)).isEqualTo(ROUNDS);
    }
}
