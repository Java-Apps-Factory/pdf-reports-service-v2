package com.acme.orchestration.reporting.testreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.acme.orchestration.OrchestrationApplication;
import com.acme.orchestration.reporting.support.Db2TestSupport;
import com.acme.orchestration.reporting.support.MqTestSupport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.jms.BytesMessage;
import javax.jms.ConnectionFactory;
import javax.jms.Message;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** FR-15: a second report type runs end to end next to the exception report, with core and delivery unchanged. */
@SpringBootTest(classes = {OrchestrationApplication.class, TestReportConfig.class},
        properties = "reporting.jms.generate-selector=jobType IN ('EXCEPTION_REPORT','TEST_REPORT')")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExtensibilityIT {

    private static final Duration WAIT = Duration.ofSeconds(60);

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        MqTestSupport.register(registry);
        Db2TestSupport.springProperties().forEach((key, value) -> registry.add(key, () -> value));
    }

    @Autowired
    private ConnectionFactory connectionFactory;

    private final NamedParameterJdbcTemplate jdbc = Db2TestSupport.jdbc();

    @Test
    void bothReportTypesAreDeliveredAndAckedIndependently() throws Exception {
        Db2TestSupport.deleteAll();
        var jms = new JmsTemplate(connectionFactory);
        jms.setReceiveTimeout(JmsTemplate.RECEIVE_TIMEOUT_NO_WAIT);
        while (jms.receive(MqTestSupport.REPORT_QUEUE) != null) {
            // discard leftovers
        }
        jms.setReceiveTimeout(15_000);
        Db2TestSupport.insertException("C1", "SUB", "C", "51059", "S-1", "BUSINESS", "OPEN", 60);

        trigger(jms, "EXCEPTION_REPORT");
        trigger(jms, TestReport.JOB_TYPE);

        await().atMost(WAIT).until(() -> runStatuses().equals(Map.of("EXCEPTION", "COMPLETED", "TEST", "COMPLETED")));
        var messages = new ArrayList<BytesMessage>();
        for (int i = 0; i < 3; i++) {
            Message message = jms.receive(MqTestSupport.REPORT_QUEUE);
            assertThat(message).as("message %d", i + 1).isInstanceOf(BytesMessage.class);
            messages.add((BytesMessage) message);
        }
        List<BytesMessage> test = byType(messages, "TEST");
        List<BytesMessage> exception = byType(messages, "EXCEPTION");
        assertThat(test).hasSize(2);
        assertThat(exception).hasSize(1);
        var regions = new ArrayList<String>();
        for (BytesMessage m : test) {
            regions.add(m.getStringProperty("region"));
            assertThat(m.getStringProperty("courtTypeCode")).isNull();
            assertThat(m.getStringProperty("reportId")).startsWith("TEST-");
            assertThat(m.getIntProperty("reportVersion")).isEqualTo(1);
            assertThat(m.getStringProperty("contentType")).isEqualTo("application/pdf");
        }
        assertThat(regions).containsExactlyInAnyOrder("north", "south");
        assertThat(exception.get(0).getStringProperty("region")).isNull();
        assertThat(exception.get(0).getStringProperty("courtTypeCode")).isEqualTo("C");

        for (BytesMessage m : test) {
            ack(jms, m.getJMSCorrelationID());
        }
        await().atMost(WAIT).until(() -> deliveryStatuses("TEST").equals(List.of("ACKED", "ACKED")));
        assertThat(deliveryStatuses("EXCEPTION")).containsExactly("SENT");

        ack(jms, exception.get(0).getJMSCorrelationID());
        await().atMost(WAIT).until(() -> deliveryStatuses("EXCEPTION").equals(List.of("ACKED")));
        assertThat(deliveryStatuses("TEST")).containsExactly("ACKED", "ACKED");
        assertThat(jdbc.queryForList("SELECT GROUP_ATTRIBUTES FROM ORCH_EXC.REPORT_DELIVERY WHERE REPORT_TYPE = 'TEST'"
                + " ORDER BY GROUP_KEY", Map.of(), String.class)).containsExactly("region=north", "region=south");
    }

    private static List<BytesMessage> byType(List<BytesMessage> messages, String reportType) throws Exception {
        var matching = new ArrayList<BytesMessage>();
        for (BytesMessage m : messages) {
            if (reportType.equals(m.getStringProperty("reportType"))) {
                matching.add(m);
            }
        }
        return matching;
    }

    private Map<String, String> runStatuses() {
        return jdbc.queryForList("SELECT REPORT_TYPE, STATUS FROM ORCH_EXC.REPORT_RUN", Map.of()).stream()
                .collect(Collectors.toMap(r -> (String) r.get("REPORT_TYPE"), r -> (String) r.get("STATUS")));
    }

    private List<String> deliveryStatuses(String reportType) {
        return jdbc.queryForList("SELECT STATUS FROM ORCH_EXC.REPORT_DELIVERY WHERE REPORT_TYPE = :type"
                + " ORDER BY GROUP_KEY", Map.of("type", reportType), String.class);
    }

    private static void trigger(JmsTemplate jms, String jobType) {
        jms.convertAndSend(MqTestSupport.TRIGGER_QUEUE, "", message -> {
            message.setStringProperty("jobType", jobType);
            return message;
        });
    }

    private static void ack(JmsTemplate jms, String correlationId) {
        jms.send(MqTestSupport.ACK_QUEUE, session -> {
            Message message = session.createTextMessage("");
            message.setJMSCorrelationID(correlationId);
            message.setStringProperty("ackStatus", "SUCCESS");
            return message;
        });
    }
}
