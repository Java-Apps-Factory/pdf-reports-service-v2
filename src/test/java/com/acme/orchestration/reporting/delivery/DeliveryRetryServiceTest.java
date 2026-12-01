package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.acme.orchestration.reporting.config.ReportingProperties;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

class DeliveryRetryServiceTest {

    private static final byte[] PDF = {'%', 'P', 'D', 'F'};

    private final ReportDeliveryRepository repository = mock(ReportDeliveryRepository.class);
    private final ReportSender sender = mock(ReportSender.class);
    private final DeliveryRetryService service = new DeliveryRetryService(repository, sender, new ReportingProperties(
            new ReportingProperties.Run(false, ZoneId.of("America/New_York"), 4),
            new ReportingProperties.Delivery(4_000_000, Duration.ofHours(4), 5),
            new ReportingProperties.Jms("T", "jobType IN ('EXCEPTION_REPORT')", "jobType = 'REPORT_RETRY'", "R",
                    "A")));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DeliveryRetryService.class);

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
    void marksTimeOutsFirstUsingTheAckTimeoutInMinutes() {
        service.run();

        var order = inOrder(repository);
        order.verify(repository).markTimedOut(240);
        order.verify(repository).findRetryCandidates();
    }

    @Test
    void atMaxAttemptsMarksFailedPermanentAndSendsNothing() {
        ReportDelivery exhausted = delivery(1, 5, 9);
        when(repository.findRetryCandidates()).thenReturn(List.of(exhausted));
        when(repository.markFailedPermanent(1, 9)).thenReturn(true);

        service.run();

        verify(repository).markFailedPermanent(1, 9);
        verify(repository, never()).loadPdf(anyLong());
        verify(sender, never()).claimAndSend(any(), any());
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "event=RPT_DELIVERY_FAILED_PERMANENT reportType=EXCEPTION reportId=EXCEPTION-2026-11-21-G-1"
                        + " runDate=2026-11-21 runSeq=1 deliveryId=1 attempts=5");
    }

    @Test
    void lostFailedPermanentRaceIsNotLogged() {
        when(repository.findRetryCandidates()).thenReturn(List.of(delivery(1, 6, 9)));
        service.run();
        assertThat(logs.list).isEmpty();
    }

    @Test
    void belowMaxAttemptsResendsTheStoredPdf() {
        ReportDelivery retryable = delivery(2, 4, 3);
        when(repository.findRetryCandidates()).thenReturn(List.of(retryable));
        when(repository.loadPdf(2)).thenReturn(PDF);

        service.run();

        verify(sender).claimAndSend(retryable, PDF);
        verify(repository, never()).markFailedPermanent(anyLong(), anyInt());
    }

    @Test
    void oneFailingRowDoesNotStopTheOthers() {
        ReportDelivery first = delivery(1, 1, 0);
        ReportDelivery broken = delivery(2, 1, 0);
        ReportDelivery last = delivery(3, 1, 0);
        when(repository.findRetryCandidates()).thenReturn(List.of(first, broken, last));
        when(repository.loadPdf(anyLong())).thenReturn(PDF);
        when(repository.loadPdf(2)).thenThrow(new DataAccessResourceFailureException("db down"));

        service.run();

        verify(sender).claimAndSend(first, PDF);
        verify(sender).claimAndSend(last, PDF);
        verify(sender, never()).claimAndSend(broken, PDF);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "event=RPT_SEND_FAILED reportType=EXCEPTION reportId=EXCEPTION-2026-11-21-G-2"
                        + " runDate=2026-11-21 runSeq=1 deliveryId=2");
    }

    private static ReportDelivery delivery(long id, int attemptCount, int version) {
        return new ReportDelivery(id, "EXCEPTION", LocalDate.of(2026, 11, 21), "G-" + id, Map.of(),
                "EXCEPTION-2026-11-21-G-" + id, 1, DeliveryStatus.NACKED, 1, PDF.length, "a".repeat(64), attemptCount,
                version);
    }
}
