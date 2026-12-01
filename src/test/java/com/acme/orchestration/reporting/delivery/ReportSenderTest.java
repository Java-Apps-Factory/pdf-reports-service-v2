package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.acme.orchestration.reporting.config.ReportingProperties;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import javax.jms.BytesMessage;
import javax.jms.Queue;
import javax.jms.Session;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jms.UncategorizedJmsException;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.core.MessageCreator;

class ReportSenderTest {

    private static final int MAX_BYTES = 100;

    private final JmsTemplate jmsTemplate = mock(JmsTemplate.class);
    private final ReportDeliveryRepository repository = mock(ReportDeliveryRepository.class);
    private final Session session = mock(Session.class);
    private final BytesMessage message = mock(BytesMessage.class);
    private final Queue ackQueue = mock(Queue.class);
    private ReportSender sender;

    @BeforeEach
    void setUp() throws Exception {
        var properties = new ReportingProperties(
                new ReportingProperties.Run(false, ZoneId.of("America/New_York"), 4),
                new ReportingProperties.Delivery(MAX_BYTES, Duration.ofHours(4), 5),
                new ReportingProperties.Jms("TRIGGER.Q", "jobType IN ('EXCEPTION_REPORT')", "jobType = 'REPORT_RETRY'",
                        "REPORT.Q", "ACK.Q"));
        sender = new ReportSender(jmsTemplate, repository, properties);
        when(session.createBytesMessage()).thenReturn(message);
        when(session.createQueue("ACK.Q")).thenReturn(ackQueue);
        when(message.getJMSMessageID()).thenReturn("ID:414d51204d5131");
        doAnswer(invocation -> {
            MessageCreator creator = invocation.getArgument(1);
            creator.createMessage(session);
            return null;
        }).when(jmsTemplate).send(eq("REPORT.Q"), any(MessageCreator.class));
    }

    @Test
    void oversizedPdfIsMarkedAndNeverSent() {
        ReportDelivery delivery = delivery(0);

        ReportSender.Outcome outcome = sender.claimAndSend(delivery, new byte[MAX_BYTES + 1]);

        assertThat(outcome).isEqualTo(ReportSender.Outcome.SIZE_EXCEEDED);
        verify(repository).markSizeExceeded(eq(7L), startsWith("PDF of 101 bytes exceeds max-message-bytes 100"));
        verify(repository, never()).claim(anyLong(), anyInt());
        verifyNoInteractions(jmsTemplate);
    }

    @Test
    void pdfAtTheLimitIsSent() {
        when(repository.claim(7L, 3)).thenReturn(true);
        assertThat(sender.claimAndSend(delivery(0), new byte[MAX_BYTES])).isEqualTo(ReportSender.Outcome.SENT);
    }

    @Test
    void lostClaimIsSkipped() {
        when(repository.claim(7L, 3)).thenReturn(false);

        assertThat(sender.claimAndSend(delivery(0), pdf())).isEqualTo(ReportSender.Outcome.SKIPPED);
        verifyNoInteractions(jmsTemplate);
        verify(repository, never()).insertAttempt(any(), anyInt(), anyString(), any(), any(), any());
    }

    @Test
    void successSendsBytesMessageAndRecordsSentAttempt() throws Exception {
        ReportDelivery delivery = delivery(2);
        when(repository.claim(7L, 3)).thenReturn(true);

        assertThat(sender.claimAndSend(delivery, pdf())).isEqualTo(ReportSender.Outcome.SENT);

        String correlationId = "EXCEPTION-2026-11-21-C-51059-2-3";
        var order = inOrder(repository, jmsTemplate);
        order.verify(repository).claim(7L, 3);
        order.verify(jmsTemplate).send(eq("REPORT.Q"), any(MessageCreator.class));
        order.verify(repository).insertAttempt(delivery, 3, correlationId, "ID:414d51204d5131",
                DeliveryStatus.SENT, null);
        verify(message).writeBytes(pdf());
        verify(message).setJMSCorrelationID(correlationId);
        verify(message).setJMSReplyTo(ackQueue);
        verify(message).setStringProperty("reportType", "EXCEPTION");
        verify(message).setStringProperty("reportId", "EXCEPTION-2026-11-21-C-51059");
        verify(message).setIntProperty("reportVersion", 2);
        verify(message).setStringProperty("reportDate", "2026-11-21");
        verify(message).setStringProperty("groupKey", "C-51059");
        verify(message).setIntProperty("itemCount", 42);
        verify(message).setIntProperty("attemptNo", 3);
        verify(message).setStringProperty("sha256", "f".repeat(64));
        verify(message).setStringProperty("contentType", "application/pdf");
        verify(message).setStringProperty("schemaVersion", "1.0");
        verify(message).setStringProperty("courtTypeCode", "C");
        verify(message).setStringProperty("fipsCode", "51059");
        verify(repository, never()).markSendFailed(anyLong(), anyString());
    }

    @Test
    void jmsExceptionMarksSendFailedAndRecordsFailedAttempt() {
        ReportDelivery delivery = delivery(0);
        when(repository.claim(7L, 3)).thenReturn(true);
        doThrow(new UncategorizedJmsException("MQRC 2009")).when(jmsTemplate)
                .send(eq("REPORT.Q"), any(MessageCreator.class));

        assertThat(sender.claimAndSend(delivery, pdf())).isEqualTo(ReportSender.Outcome.SEND_FAILED);

        verify(repository).markSendFailed(eq(7L), startsWith("UncategorizedJmsException: MQRC 2009"));
        verify(repository).insertAttempt(eq(delivery), eq(1), eq("EXCEPTION-2026-11-21-C-51059-2-1"), isNull(),
                eq(DeliveryStatus.SEND_FAILED), startsWith("UncategorizedJmsException"));
        verify(repository, never()).insertAttempt(any(), anyInt(), anyString(), any(), eq(DeliveryStatus.SENT),
                any());
    }

    private static ReportDelivery delivery(int attemptCount) {
        var attrs = new LinkedHashMap<String, String>();
        attrs.put("courtTypeCode", "C");
        attrs.put("fipsCode", "51059");
        return new ReportDelivery(7L, "EXCEPTION", LocalDate.of(2026, 11, 21), "C-51059", attrs,
                "EXCEPTION-2026-11-21-C-51059", 2, DeliveryStatus.PENDING, 42, 4, "f".repeat(64), attemptCount, 3);
    }

    private static byte[] pdf() {
        return new byte[] {'%', 'P', 'D', 'F'};
    }
}
