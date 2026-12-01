package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.Optional;
import javax.jms.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class AckListenerTest {

    private static final String CORRELATION_ID = "EXCEPTION-2026-11-21-C-51059-2-1";
    private static final DeliveryAttempt ATTEMPT = new DeliveryAttempt(11, 7, 2, 1, CORRELATION_ID);

    private final ReportDeliveryRepository repository = mock(ReportDeliveryRepository.class);
    private final AckListener listener = new AckListener(repository);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(AckListener.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    @Test
    void successMarksAcked() throws Exception {
        when(repository.findAttemptByCorrelationId(CORRELATION_ID)).thenReturn(Optional.of(ATTEMPT));
        when(repository.markAcked(7, 2, "stored")).thenReturn(true);

        listener.onAck(ack(CORRELATION_ID, "SUCCESS", "stored"));

        verify(repository).recordAck(11, true, "stored");
        verify(repository).markAcked(7, 2, "stored");
        verify(repository, never()).markNacked(anyLong(), anyInt(), any());
        verify(repository, never()).findAttemptByMessageId(any());
        assertThat(logs.list).isEmpty();
    }

    @Test
    void failureMarksNacked() throws Exception {
        when(repository.findAttemptByCorrelationId(CORRELATION_ID)).thenReturn(Optional.of(ATTEMPT));
        when(repository.markNacked(7, 2, "bad pdf")).thenReturn(true);

        listener.onAck(ack(CORRELATION_ID, "FAILURE", "bad pdf"));

        verify(repository).recordAck(11, false, "bad pdf");
        verify(repository).markNacked(7, 2, "bad pdf");
        verify(repository, never()).markAcked(anyLong(), anyInt(), any());
    }

    @Test
    void unexpectedAckStatusIsTreatedAsFailure() throws Exception {
        when(repository.findAttemptByCorrelationId(CORRELATION_ID)).thenReturn(Optional.of(ATTEMPT));
        when(repository.markNacked(7, 2, null)).thenReturn(true);

        listener.onAck(ack(CORRELATION_ID, "MAYBE", null));

        verify(repository).recordAck(11, false, null);
        verify(repository).markNacked(7, 2, null);
    }

    @Test
    void mqStyleReplyIsMatchedByMessageId() throws Exception {
        when(repository.findAttemptByCorrelationId("ID:414d51")).thenReturn(Optional.empty());
        when(repository.findAttemptByMessageId("ID:414d51")).thenReturn(Optional.of(ATTEMPT));
        when(repository.markAcked(7, 2, null)).thenReturn(true);

        listener.onAck(ack("ID:414d51", "SUCCESS", null));

        verify(repository).recordAck(11, true, null);
        verify(repository).markAcked(7, 2, null);
    }

    @Test
    void unknownOnBothLookupsLogsAckUnknown() throws Exception {
        when(repository.findAttemptByCorrelationId("nope")).thenReturn(Optional.empty());
        when(repository.findAttemptByMessageId("nope")).thenReturn(Optional.empty());

        listener.onAck(ack("nope", "SUCCESS", null));
        listener.onAck(ack(null, "SUCCESS", null));

        verify(repository, never()).recordAck(anyLong(), anyBoolean(), any());
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "event=RPT_ACK_UNKNOWN reportType=unknown correlationId=nope ackStatus=SUCCESS",
                "event=RPT_ACK_UNKNOWN reportType=unknown correlationId=null ackStatus=SUCCESS");
    }

    @Test
    void falseReturnLogsAckStale() throws Exception {
        when(repository.findAttemptByCorrelationId(CORRELATION_ID)).thenReturn(Optional.of(ATTEMPT));
        when(repository.markAcked(7, 2, null)).thenReturn(false);

        listener.onAck(ack(CORRELATION_ID, "SUCCESS", null));

        verify(repository).recordAck(11, true, null);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "event=RPT_ACK_STALE reportType=EXCEPTION correlationId=" + CORRELATION_ID
                        + " deliveryId=7 runSeq=2 ackStatus=SUCCESS");
    }

    private static Message ack(String correlationId, String status, String reason) throws Exception {
        Message message = mock(Message.class);
        when(message.getJMSCorrelationID()).thenReturn(correlationId);
        when(message.getStringProperty("ackStatus")).thenReturn(status);
        when(message.getStringProperty("reason")).thenReturn(reason);
        return message;
    }
}
