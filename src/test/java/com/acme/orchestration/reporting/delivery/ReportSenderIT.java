package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

import com.acme.orchestration.OrchestrationApplication;
import com.acme.orchestration.reporting.support.MqTestSupport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.jms.BytesMessage;
import javax.jms.ConnectionFactory;
import javax.jms.DeliveryMode;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Queue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.jms.config.DefaultJmsListenerContainerFactory;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(classes = {OrchestrationApplication.class, ReportSenderIT.TestListeners.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ReportSenderIT {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 21);
    private static final byte[] PDF = "%PDF-1.4 report bytes \u0000ÿ".getBytes(StandardCharsets.ISO_8859_1);

    @DynamicPropertySource
    static void mq(DynamicPropertyRegistry registry) {
        MqTestSupport.register(registry);
    }

    @MockBean
    private ReportDeliveryRepository repository;

    @Autowired
    private ReportSender sender;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private TestListeners listeners;

    private JmsTemplate reader;

    @BeforeEach
    void setUp() {
        when(repository.claim(anyLong(), anyInt())).thenReturn(true);
        reader = new JmsTemplate(connectionFactory);
        reader.setReceiveTimeout(JmsTemplate.RECEIVE_TIMEOUT_NO_WAIT);
        drain(MqTestSupport.REPORT_QUEUE);
        reader.setReceiveTimeout(10_000);
    }

    @Test
    void sendsPersistentBytesMessageWithAllProperties() throws Exception {
        ReportDelivery delivery = delivery(0);

        assertThat(sender.claimAndSend(delivery, PDF)).isEqualTo(ReportSender.Outcome.SENT);

        Message received = reader.receive(MqTestSupport.REPORT_QUEUE);
        assertThat(received).isInstanceOf(BytesMessage.class);
        BytesMessage message = (BytesMessage) received;
        byte[] body = new byte[(int) message.getBodyLength()];
        message.readBytes(body);
        assertThat(body).isEqualTo(PDF);
        assertThat(message.getStringProperty("sha256")).isEqualTo(sha256(body));

        assertThat(message.getJMSDeliveryMode()).isEqualTo(DeliveryMode.PERSISTENT);
        assertThat(message.getJMSCorrelationID()).isEqualTo("EXCEPTION-2026-11-21-C-51059-1-1");
        // MQ reports the reply-to queue with its queue manager: queue://QM1/DEV.QUEUE.3
        assertThat(((Queue) message.getJMSReplyTo()).getQueueName())
                .isEqualTo("queue://QM1/" + MqTestSupport.ACK_QUEUE);
        assertThat(message.getStringProperty("reportType")).isEqualTo("EXCEPTION");
        assertThat(message.getStringProperty("reportId")).isEqualTo("EXCEPTION-2026-11-21-C-51059");
        assertThat(message.getIntProperty("reportVersion")).isEqualTo(1);
        assertThat(message.getStringProperty("reportDate")).isEqualTo("2026-11-21");
        assertThat(message.getStringProperty("groupKey")).isEqualTo("C-51059");
        assertThat(message.getIntProperty("itemCount")).isEqualTo(42);
        assertThat(message.getIntProperty("attemptNo")).isEqualTo(1);
        assertThat(message.getStringProperty("contentType")).isEqualTo("application/pdf");
        assertThat(message.getStringProperty("schemaVersion")).isEqualTo("1.0");
        assertThat(message.getStringProperty("courtTypeCode")).isEqualTo("C");
        assertThat(message.getStringProperty("fipsCode")).isEqualTo("51059");
        List<String> names = new ArrayList<>();
        for (Object name : Collections.list(message.getPropertyNames())) {
            names.add((String) name);
        }
        assertThat(names).filteredOn(name -> !name.startsWith("JMS"))
                .containsExactlyInAnyOrder("reportType", "reportId", "reportVersion", "reportDate", "groupKey",
                        "itemCount", "attemptNo", "sha256", "contentType", "schemaVersion", "courtTypeCode",
                        "fipsCode");
    }

    @Test
    void reportSendSurvivesRollbackOfTheTransactedTrigger() throws Exception {
        new JmsTemplate(connectionFactory).convertAndSend(MqTestSupport.TRIGGER_QUEUE, "", m -> {
            m.setStringProperty("jobType", "TX_ISOLATION_TEST");
            return m;
        });

        assertThat(listeners.redelivered.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(listeners.calls).hasValue(2);

        var correlationIds = new ArrayList<String>();
        for (Message m = reader.receive(MqTestSupport.REPORT_QUEUE); m != null;
                m = correlationIds.size() < 2 ? reader.receive(MqTestSupport.REPORT_QUEUE) : null) {
            correlationIds.add(m.getJMSCorrelationID());
        }
        // attempt 1 was sent before the listener threw; the rollback of the trigger did not take it back
        assertThat(correlationIds).containsExactly("EXCEPTION-2026-11-21-C-51059-1-1",
                "EXCEPTION-2026-11-21-C-51059-1-2");
    }

    @Test
    void reportingAddsNoConnectionFactoryJmsTemplateExecutorOrClockBean() {
        assertThat(context.getBeanNamesForType(ConnectionFactory.class)).hasSize(1);
        assertThat(context.getBeanNamesForType(JmsTemplate.class)).containsExactly("jmsTemplate");
        assertThat(context.getBean(JmsTemplate.class).getConnectionFactory()).isSameAs(connectionFactory);
        assertThat(context.getBeanNamesForType(java.util.concurrent.Executor.class))
                .containsExactly("applicationTaskExecutor");
        assertThat(context.getBeanNamesForType(Clock.class)).containsExactly("reportingClock");
        assertThat(context.getBeanNamesForType(DefaultJmsListenerContainerFactory.class))
                .containsExactlyInAnyOrder("jmsListenerContainerFactory", "reportTriggerContainerFactory",
                        "reportingAutoAckContainerFactory");
    }

    private void drain(String queue) {
        while (reader.receive(queue) != null) {
            // discard leftovers from earlier tests
        }
    }

    static ReportDelivery delivery(int attemptCount) {
        var attrs = new LinkedHashMap<String, String>();
        attrs.put("courtTypeCode", "C");
        attrs.put("fipsCode", "51059");
        return new ReportDelivery(1L, "EXCEPTION", DAY, "C-51059", attrs, "EXCEPTION-2026-11-21-C-51059", 1,
                DeliveryStatus.PENDING, 42, PDF.length, sha256(PDF), attemptCount, 0);
    }

    static String sha256(byte[] bytes) {
        try {
            var hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Test only: a transacted trigger listener that sends a report, then fails the first delivery. Not annotated, so
     * component scanning in other tests' contexts never picks it up.
     */
    static class TestListeners {

        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch redelivered = new CountDownLatch(1);

        @Autowired
        private ReportSender sender;

        @JmsListener(destination = MqTestSupport.TRIGGER_QUEUE, selector = "jobType = 'TX_ISOLATION_TEST'",
                containerFactory = "reportTriggerContainerFactory")
        void onTrigger(Message trigger) throws JMSException {
            int call = calls.incrementAndGet();
            sender.claimAndSend(delivery(call - 1), PDF);
            if (!trigger.getJMSRedelivered()) {
                throw new IllegalStateException("simulated failure after the send");
            }
            redelivered.countDown();
        }
    }
}
