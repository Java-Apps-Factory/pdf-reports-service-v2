package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.acme.orchestration.OrchestrationApplication;
import com.acme.orchestration.reporting.support.Db2TestSupport;
import com.acme.orchestration.reporting.support.MqTestSupport;
import java.time.Duration;
import java.util.Map;
import javax.jms.BytesMessage;
import javax.jms.ConnectionFactory;
import javax.jms.JMSException;
import javax.jms.Message;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Acks and retries end to end on DB2 and MQ, starting from a delivery sent by a real exception report run. */
@SpringBootTest(classes = OrchestrationApplication.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AckAndRetryIT {

    private static final Duration WAIT = Duration.ofSeconds(60);

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        MqTestSupport.register(registry);
        Db2TestSupport.springProperties().forEach((key, value) -> registry.add(key, () -> value));
    }

    @Autowired
    private ConnectionFactory connectionFactory;

    private final NamedParameterJdbcTemplate jdbc = Db2TestSupport.jdbc();
    private JmsTemplate jms;

    @BeforeAll
    static void seed() {
        Db2TestSupport.deleteAll();
        Db2TestSupport.insertException("C1", "SUB", "C", "51059", "S-1", "BUSINESS", "OPEN", 60);
        Db2TestSupport.insertException("C2", "SUB", "C", "51059", "S-2", "BUSINESS", "OPEN", 60);
    }

    @BeforeEach
    void setUp() {
        jms = new JmsTemplate(connectionFactory);
        jms.setReceiveTimeout(JmsTemplate.RECEIVE_TIMEOUT_NO_WAIT);
        for (String queue : new String[] {MqTestSupport.TRIGGER_QUEUE, MqTestSupport.REPORT_QUEUE}) {
            while (jms.receive(queue) != null) {
                // discard leftovers
            }
        }
        jms.setReceiveTimeout(15_000);
    }

    @Test
    void successAckMarksAckedAndClearsThePdf() throws Exception {
        BytesMessage sent = freshSentDelivery();

        ack(sent.getJMSCorrelationID(), "SUCCESS", "stored");

        await().atMost(WAIT).until(() -> "ACKED".equals(delivery("STATUS")));
        assertThat(delivery("PDF_CONTENT")).isNull();
        assertThat(delivery("ACK_REASON")).isEqualTo("stored");
        assertThat(attempt(1, "OUTCOME")).isEqualTo("ACKED");
    }

    @Test
    void mqStyleAckIsMatchedByTheSentMessageId() throws Exception {
        BytesMessage sent = freshSentDelivery();

        ack(sent.getJMSMessageID(), "SUCCESS", null);

        await().atMost(WAIT).until(() -> "ACKED".equals(delivery("STATUS")));
        assertThat(attempt(1, "OUTCOME")).isEqualTo("ACKED");
    }

    @Test
    void nackThenRetryResendsIdenticalBytesAndAttributesAsAttemptTwo() throws Exception {
        BytesMessage first = freshSentDelivery();
        byte[] firstBody = body(first);

        ack(first.getJMSCorrelationID(), "FAILURE", "unreadable");
        await().atMost(WAIT).until(() -> "NACKED".equals(delivery("STATUS")));
        trigger("REPORT_RETRY");

        BytesMessage second = (BytesMessage) jms.receive(MqTestSupport.REPORT_QUEUE);
        assertThat(second).isNotNull();
        assertThat(body(second)).isEqualTo(firstBody);
        assertThat(second.getIntProperty("attemptNo")).isEqualTo(2);
        assertThat(second.getJMSCorrelationID()).isEqualTo("EXCEPTION-" + first.getStringProperty("reportDate")
                + "-C-51059-1-2");
        for (String name : new String[] {"reportType", "reportId", "reportDate", "groupKey", "sha256",
            "courtTypeCode", "fipsCode"}) {
            assertThat(second.getStringProperty(name)).as(name).isEqualTo(first.getStringProperty(name));
        }
        assertThat(second.getIntProperty("reportVersion")).isEqualTo(first.getIntProperty("reportVersion"));
        assertThat(second.getIntProperty("itemCount")).isEqualTo(2);
        await().atMost(WAIT).until(() -> "SENT".equals(delivery("STATUS")));
        assertThat(delivery("ATTEMPT_COUNT")).isEqualTo(2);
        assertThat(attempt(1, "OUTCOME")).isEqualTo("NACKED");
        assertThat(attempt(2, "OUTCOME")).isEqualTo("SENT");
    }

    @Test
    void atMaxAttemptsTheNextRetryGivesFailedPermanent() throws Exception {
        freshSentDelivery();
        jdbc.update("UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = 'NACKED', ATTEMPT_COUNT = 5", Map.of());

        trigger("REPORT_RETRY");

        await().atMost(WAIT).until(() -> "FAILED_PERMANENT".equals(delivery("STATUS")));
        jms.setReceiveTimeout(3_000);
        assertThat(jms.receive(MqTestSupport.REPORT_QUEUE)).as("attempt 6 never happens").isNull();
    }

    @Test
    void sentRowAgedPastTheAckTimeoutIsTimedOutAndResent() throws Exception {
        BytesMessage first = freshSentDelivery();
        jdbc.update("UPDATE ORCH_EXC.REPORT_DELIVERY SET LAST_SENT_TS = CURRENT TIMESTAMP - 5 HOURS", Map.of());
        jdbc.update("UPDATE ORCH_EXC.REPORT_DELIVERY_ATTEMPT SET SENT_TS = CURRENT TIMESTAMP - 5 HOURS", Map.of());

        trigger("REPORT_RETRY");

        BytesMessage second = (BytesMessage) jms.receive(MqTestSupport.REPORT_QUEUE);
        assertThat(second).isNotNull();
        assertThat(second.getIntProperty("attemptNo")).isEqualTo(2);
        assertThat(body(second)).isEqualTo(body(first));
        assertThat(attempt(1, "OUTCOME")).isEqualTo("TIMED_OUT");
        await().atMost(WAIT).until(() -> Integer.valueOf(2).equals(delivery("ATTEMPT_COUNT")));
        assertThat(delivery("STATUS")).isEqualTo("SENT");
    }

    // ---- helpers ----

    /** Clears earlier runs, triggers today's exception report and returns its single report message. */
    private BytesMessage freshSentDelivery() {
        var jdbcTemplate = jdbc.getJdbcTemplate();
        jdbcTemplate.update("DELETE FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT");
        jdbcTemplate.update("DELETE FROM ORCH_EXC.REPORT_DELIVERY");
        jdbcTemplate.update("DELETE FROM ORCH_EXC.REPORT_RUN");
        trigger("EXCEPTION_REPORT");
        await().atMost(WAIT).until(() -> jdbc.queryForObject("SELECT COUNT(*) FROM ORCH_EXC.REPORT_RUN"
                + " WHERE STATUS = 'COMPLETED'", Map.of(), Integer.class) == 1);
        Message message = jms.receive(MqTestSupport.REPORT_QUEUE);
        assertThat(message).isInstanceOf(BytesMessage.class);
        assertThat(delivery("STATUS")).isEqualTo("SENT");
        return (BytesMessage) message;
    }

    private void trigger(String jobType) {
        jms.convertAndSend(MqTestSupport.TRIGGER_QUEUE, "", message -> {
            message.setStringProperty("jobType", jobType);
            return message;
        });
    }

    private void ack(String correlationId, String status, String reason) {
        jms.send(MqTestSupport.ACK_QUEUE, session -> {
            Message message = session.createTextMessage("");
            message.setJMSCorrelationID(correlationId);
            message.setStringProperty("ackStatus", status);
            if (reason != null) {
                message.setStringProperty("reason", reason);
            }
            return message;
        });
    }

    private Object delivery(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM ORCH_EXC.REPORT_DELIVERY", Map.of(), Object.class);
    }

    private Object attempt(int attemptNo, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT WHERE ATTEMPT_NO = :n",
                Map.of("n", attemptNo), Object.class);
    }

    private static byte[] body(BytesMessage message) throws JMSException {
        message.reset();
        byte[] body = new byte[(int) message.getBodyLength()];
        message.readBytes(body);
        return body;
    }
}
