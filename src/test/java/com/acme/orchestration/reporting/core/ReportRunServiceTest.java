package com.acme.orchestration.reporting.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.acme.orchestration.reporting.config.ReportingProperties;
import com.acme.orchestration.reporting.delivery.DeliveryStatus;
import com.acme.orchestration.reporting.delivery.ReportDelivery;
import com.acme.orchestration.reporting.delivery.ReportDeliveryRepository;
import com.acme.orchestration.reporting.delivery.ReportFile;
import com.acme.orchestration.reporting.delivery.ReportSender;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.slf4j.LoggerFactory;

class ReportRunServiceTest {

    private static final String TYPE = "EXCEPTION";
    // 2026-11-22 03:00 UTC is still 2026-11-21 in New York: the run date follows the run zone
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-22T03:00:00Z"),
            ZoneId.of("America/New_York"));
    private static final LocalDate DAY = LocalDate.of(2026, 11, 21);
    private static final long LATEST_RUN_ID = 30;
    private static final long NEW_RUN_ID = 99;

    private final ReportRunRepository runs = mock(ReportRunRepository.class);
    private final ReportDeliveryRepository deliveries = mock(ReportDeliveryRepository.class);
    private final ReportSender sender = mock(ReportSender.class);
    private final ReportDefinition definition = mock(ReportDefinition.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ReportRunService.class);
    private ReportRunService service;

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
        when(definition.reportType()).thenReturn(TYPE);
        when(definition.jobType()).thenReturn("EXCEPTION_REPORT");
        service = service(false);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        service.shutdown();
    }

    // ---- run guard (design §8.1) ----

    @ParameterizedTest(name = "latest={0} redelivered={1} rerun={2} insertOk={3} -> {4}")
    @CsvSource({
        "NONE,        false, false, true,  START_1",
        "NONE,        true,  true,  true,  START_1",
        "NONE,        false, false, false, IGNORE",
        "IN_PROGRESS, true,  false,      , RESUME",
        "IN_PROGRESS, true,  true,       , RESUME",
        "IN_PROGRESS, false, false,      , IGNORE",
        "IN_PROGRESS, false, true,       , IGNORE",
        "COMPLETED,   false, false,      , IGNORE",
        "COMPLETED,   true,  false,      , IGNORE",
        "COMPLETED,   false, true,  true,  START_4",
        "COMPLETED,   true,  true,  true,  START_4",
        "COMPLETED,   false, true,  false, IGNORE",
        "FAILED,      false, false,      , REOPEN",
        "FAILED,      true,  true,       , REOPEN"})
    void runGuard(String latestStatus, boolean redelivered, boolean rerun, Boolean insertOk, String expected) {
        service.shutdown();
        service = service(rerun);
        Optional<ReportRun> latest = "NONE".equals(latestStatus) ? Optional.empty()
                : Optional.of(new ReportRun(LATEST_RUN_ID, TYPE, DAY, 3, ReportRun.Status.valueOf(latestStatus)));
        int newSeq = latest.map(r -> r.getRunSeq() + 1).orElse(1);
        when(runs.findLatest(TYPE, DAY)).thenReturn(latest,
                Optional.of(new ReportRun(NEW_RUN_ID, TYPE, DAY, newSeq, ReportRun.Status.IN_PROGRESS)));
        when(runs.insertInProgress(eq(TYPE), eq(DAY), anyInt())).thenReturn(Boolean.TRUE.equals(insertOk));

        service.run(definition, redelivered);

        switch (expected) {
            case "START_1":
            case "START_4":
                int seq = Integer.parseInt(expected.substring(6));
                verify(runs).insertInProgress(TYPE, DAY, seq);
                verify(runs, never()).reopen(anyLong());
                verify(definition).produce(DAY, seq);
                verify(runs).complete(NEW_RUN_ID, 0, 0, 0, 0);
                break;
            case "RESUME":
                verify(runs, never()).insertInProgress(anyString(), any(), anyInt());
                verify(runs, never()).reopen(anyLong());
                verify(definition).produce(DAY, 3);
                verify(runs).complete(LATEST_RUN_ID, 0, 0, 0, 0);
                break;
            case "REOPEN":
                verify(runs, never()).insertInProgress(anyString(), any(), anyInt());
                verify(runs).reopen(LATEST_RUN_ID);
                verify(definition).produce(DAY, 3);
                verify(runs).complete(LATEST_RUN_ID, 0, 0, 0, 0);
                break;
            case "IGNORE":
                verify(definition, never()).prepare(any());
                verify(definition, never()).produce(any(), anyInt());
                verify(runs, never()).complete(anyLong(), anyInt(), anyInt(), anyInt(), anyInt());
                verify(runs, never()).reopen(anyLong());
                assertThat(events()).containsExactly("RPT_TRIGGER_IGNORED");
                break;
            default:
                throw new IllegalArgumentException(expected);
        }
    }

    @Test
    void ignoreReasonsAreLogged() {
        when(runs.findLatest(TYPE, DAY)).thenReturn(
                Optional.of(new ReportRun(1, TYPE, DAY, 1, ReportRun.Status.IN_PROGRESS)),
                Optional.of(new ReportRun(1, TYPE, DAY, 1, ReportRun.Status.COMPLETED)), Optional.empty());
        service.run(definition, false);
        service.run(definition, false);
        service.run(definition, false); // insertInProgress returns false (mock default)

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "event=RPT_TRIGGER_IGNORED reportType=EXCEPTION runDate=2026-11-21 runSeq=1 reason=runInProgress",
                "event=RPT_TRIGGER_IGNORED reportType=EXCEPTION runDate=2026-11-21 runSeq=1 reason=dayComplete",
                "event=RPT_TRIGGER_IGNORED reportType=EXCEPTION runDate=2026-11-21 runSeq=1 reason=lostInsertRace");
    }

    // ---- errors inside a run ----

    @Test
    void prepareFailureIsLoggedAndTheRunCompletes() {
        startNewRun();
        when(definition.prepare(DAY)).thenThrow(new IllegalStateException("sync failed"));
        when(definition.produce(DAY, 1)).thenReturn(List.of(file("G-1", "a")));
        whenUpsertReturnsDelivery();
        when(sender.claimAndSend(any(), any())).thenReturn(ReportSender.Outcome.SENT);

        service.run(definition, false);

        verify(runs).complete(NEW_RUN_ID, 0, 1, 1, 0);
        assertThat(events()).containsExactly("RPT_PREPARE_FAILED", "RPT_RUN_COMPLETED");
    }

    @Test
    void emptyUpsertMeansNoSend() {
        startNewRun();
        when(definition.produce(DAY, 1)).thenReturn(List.of(file("G-1", "a")));
        when(deliveries.upsertForRun(any(), any(), anyInt(), any(), any(), any(), any())).thenReturn(Optional.empty());

        service.run(definition, false);

        verify(sender, never()).claimAndSend(any(), any());
        verify(runs).complete(NEW_RUN_ID, 0, 1, 0, 0);
    }

    @Test
    void failingRenderCountsAsFailedAndOtherFilesAreStillSent() {
        startNewRun();
        var broken = new ReportFile("G-2", Map.of(), 1, () -> {
            throw new IllegalStateException("render failed");
        });
        when(definition.produce(DAY, 1)).thenReturn(List.of(file("G-1", "a"), broken, file("G-3", "c")));
        whenUpsertReturnsDelivery();
        when(sender.claimAndSend(any(), any())).thenReturn(ReportSender.Outcome.SENT);

        service.run(definition, false);

        verify(runs).complete(NEW_RUN_ID, 0, 3, 2, 1);
        assertThat(logs.list).filteredOn(e -> e.getFormattedMessage().startsWith("event=RPT_PDF_FAILED"))
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("event=RPT_PDF_FAILED reportType=EXCEPTION reportId=EXCEPTION-2026-11-21-G-2"
                        + " runDate=2026-11-21 runSeq=1");
    }

    @Test
    void exceptionInALaterStepFailsTheRunAndReturnsNormally() {
        startNewRun();
        doThrow(new DataAccessResourceFailureException("db down")).when(deliveries)
                .markNotRequired(TYPE, DAY, 1);

        service.run(definition, false);

        verify(runs).fail(eq(NEW_RUN_ID), startsWith("DataAccessResourceFailureException: db down"));
        verify(runs, never()).complete(anyLong(), anyInt(), anyInt(), anyInt(), anyInt());
        assertThat(events()).containsExactly("RPT_RUN_FAILED");
    }

    @Test
    void produceFailureFailsTheRun() {
        startNewRun();
        when(definition.produce(DAY, 1)).thenThrow(new IllegalStateException("query failed"));

        service.run(definition, false);

        verify(runs).fail(eq(NEW_RUN_ID), startsWith("IllegalStateException: query failed"));
    }

    @Test
    void failureToRecordTheFailureStillReturnsNormally() {
        startNewRun();
        when(definition.produce(DAY, 1)).thenThrow(new IllegalStateException("query failed"));
        doThrow(new DataAccessResourceFailureException("db down")).when(runs).fail(anyLong(), anyString());

        service.run(definition, false);

        assertThat(events()).containsExactly("RPT_RUN_FAILED");
    }

    // ---- bookkeeping ----

    @Test
    void notRequiredAndCompleteGetReportTypeAndCounts() {
        startNewRun();
        when(definition.prepare(DAY)).thenReturn(5);
        when(definition.produce(DAY, 1)).thenReturn(List.of(file("G-1", "a"), file("G-2", "bb"), file("G-3", "ccc"),
                file("G-4", "dddd")));
        whenUpsertReturnsDelivery();
        when(sender.claimAndSend(any(), any())).thenReturn(ReportSender.Outcome.SENT,
                ReportSender.Outcome.SIZE_EXCEEDED, ReportSender.Outcome.SEND_FAILED, ReportSender.Outcome.SKIPPED);

        service.run(definition, false);

        verify(deliveries).markNotRequired(TYPE, DAY, 1);
        verify(runs).complete(NEW_RUN_ID, 5, 4, 1, 2);
        String completed = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("event=RPT_RUN_COMPLETED")).collect(Collectors.joining());
        assertThat(completed).contains("reportType=EXCEPTION", "runDate=2026-11-21", "runSeq=1", "runId=99",
                "durationMs=", "prepareMs=", "produceMs=", "prepared=5", "files=4", "sent=1", "failed=2",
                "maxPdfBytes=" + pdf("dddd").length, "totalPdfBytes=" + (pdf("a").length + pdf("bb").length
                        + pdf("ccc").length + pdf("dddd").length));
    }

    @Test
    void upsertGetsReportIdAndSha256OfTheRenderedBytes() {
        startNewRun();
        ReportFile file = new ReportFile("C-51059", Map.of("courtTypeCode", "C"), 2,
                () -> "abc".getBytes(StandardCharsets.US_ASCII));
        when(definition.produce(DAY, 1)).thenReturn(List.of(file));

        service.run(definition, false);

        verify(deliveries).upsertForRun(TYPE, DAY, 1, "EXCEPTION-2026-11-21-C-51059", file,
                "abc".getBytes(StandardCharsets.US_ASCII),
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    // ---- propagation before a run row is secured ----

    @Test
    void findLatestFailurePropagates() {
        when(runs.findLatest(TYPE, DAY)).thenThrow(new DataAccessResourceFailureException("db down"));
        assertThatThrownBy(() -> service.run(definition, false))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verify(runs, never()).fail(anyLong(), anyString());
    }

    @Test
    void insertInProgressFailurePropagates() {
        when(runs.findLatest(TYPE, DAY)).thenReturn(Optional.empty());
        when(runs.insertInProgress(TYPE, DAY, 1)).thenThrow(new DataAccessResourceFailureException("db down"));
        assertThatThrownBy(() -> service.run(definition, false))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void reopenFailurePropagates() {
        when(runs.findLatest(TYPE, DAY)).thenReturn(
                Optional.of(new ReportRun(LATEST_RUN_ID, TYPE, DAY, 1, ReportRun.Status.FAILED)));
        doThrow(new DataAccessResourceFailureException("db down")).when(runs).reopen(LATEST_RUN_ID);
        assertThatThrownBy(() -> service.run(definition, true))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verify(definition, never()).prepare(any());
    }

    // ---- helpers ----

    private ReportRunService service(boolean rerun) {
        var properties = new ReportingProperties(
                new ReportingProperties.Run(rerun, ZoneId.of("America/New_York"), 2),
                new ReportingProperties.Delivery(4_000_000, Duration.ofHours(4), 5),
                new ReportingProperties.Jms("T", "jobType IN ('EXCEPTION_REPORT')", "jobType = 'REPORT_RETRY'", "R",
                        "A"));
        return new ReportRunService(runs, deliveries, sender, properties, CLOCK);
    }

    private void startNewRun() {
        when(runs.findLatest(TYPE, DAY)).thenReturn(Optional.empty(),
                Optional.of(new ReportRun(NEW_RUN_ID, TYPE, DAY, 1, ReportRun.Status.IN_PROGRESS)));
        when(runs.insertInProgress(TYPE, DAY, 1)).thenReturn(true);
    }

    private void whenUpsertReturnsDelivery() {
        when(deliveries.upsertForRun(any(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    ReportFile file = invocation.getArgument(4);
                    return Optional.of(new ReportDelivery(1, TYPE, DAY, file.getGroupKey(), Map.of(),
                            invocation.getArgument(3), 1, DeliveryStatus.PENDING, 1, 1, "a".repeat(64), 0, 0));
                });
    }

    private List<String> events() {
        return logs.list.stream().map(e -> e.getFormattedMessage().split(" ")[0].substring("event=".length()))
                .collect(Collectors.toList());
    }

    private static ReportFile file(String groupKey, String content) {
        return new ReportFile(groupKey, Map.of(), 1, () -> pdf(content));
    }

    private static byte[] pdf(String content) {
        return ("%PDF " + content).getBytes(StandardCharsets.US_ASCII);
    }
}
