package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.orchestration.reporting.support.Db2TestSupport;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class ReportDeliveryRepositoryIT {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 21);
    private static final String TYPE = "EXCEPTION";

    private final NamedParameterJdbcTemplate jdbc = Db2TestSupport.jdbc();
    private final ReportDeliveryRepository repository = new ReportDeliveryRepository(jdbc);

    @BeforeEach
    void clean() {
        Db2TestSupport.deleteAll();
    }

    // ---- upsertForRun ----

    @Test
    void upsertInsertsNewRowAndAttributesRoundTripInOrder() {
        var attrs = new LinkedHashMap<String, String>();
        attrs.put("fipsCode", "51059");
        attrs.put("courtTypeCode", "C");
        attrs.put("zeta", "z");
        var file = new ReportFile("C-51059", attrs, 42, () -> pdf("v1"));

        ReportDelivery d = repository.upsertForRun(TYPE, DAY, 1, reportId("C-51059"), file, pdf("v1"), "a".repeat(64))
                .orElseThrow();

        assertThat(d.getDeliveryId()).isPositive();
        assertThat(d.getReportType()).isEqualTo(TYPE);
        assertThat(d.getRunDate()).isEqualTo(DAY);
        assertThat(d.getGroupKey()).isEqualTo("C-51059");
        assertThat(d.getGroupAttributes()).containsExactly(Map.entry("fipsCode", "51059"),
                Map.entry("courtTypeCode", "C"), Map.entry("zeta", "z"));
        assertThat(d.getReportId()).isEqualTo("EXCEPTION-2026-11-21-C-51059");
        assertThat(d.getRunSeq()).isEqualTo(1);
        assertThat(d.getStatus()).isEqualTo(DeliveryStatus.PENDING);
        assertThat(d.getItemCount()).isEqualTo(42);
        assertThat(d.getPdfBytes()).isEqualTo(pdf("v1").length);
        assertThat(d.getPdfSha256()).isEqualTo("a".repeat(64));
        assertThat(d.getAttemptCount()).isZero();
        assertThat(d.getVersion()).isZero();
        assertThat(repository.loadPdf(d.getDeliveryId())).isEqualTo(pdf("v1"));
        assertThat(column(d.getDeliveryId(), "GROUP_ATTRIBUTES")).isEqualTo("fipsCode=51059;courtTypeCode=C;zeta=z");
    }

    @Test
    void upsertOverwritesOlderRunSeqRowEvenWhenAcked() {
        ReportDelivery v1 = upsert("C-51059", 1, "v1");
        setStatus(v1.getDeliveryId(), DeliveryStatus.ACKED);
        jdbc.update("UPDATE ORCH_EXC.REPORT_DELIVERY SET ATTEMPT_COUNT = 3, PDF_CONTENT = NULL, ACK_REASON = 'ok',"
                + " LAST_ERROR = 'x' WHERE DELIVERY_ID = :id", Map.of("id", v1.getDeliveryId()));

        ReportDelivery v2 = upsert("C-51059", 2, "version two");

        assertThat(v2.getDeliveryId()).isEqualTo(v1.getDeliveryId());
        assertThat(v2.getRunSeq()).isEqualTo(2);
        assertThat(v2.getStatus()).isEqualTo(DeliveryStatus.PENDING);
        assertThat(v2.getAttemptCount()).isZero();
        assertThat(v2.getVersion()).isGreaterThan(v1.getVersion());
        assertThat(v2.getPdfBytes()).isEqualTo(pdf("version two").length);
        assertThat(repository.loadPdf(v2.getDeliveryId())).isEqualTo(pdf("version two"));
        assertThat(column(v2.getDeliveryId(), "ACK_REASON")).isNull();
        assertThat(column(v2.getDeliveryId(), "LAST_ERROR")).isNull();
    }

    @Test
    void upsertOverwritesSameRunSeqPendingRow() {
        ReportDelivery first = upsert("C-51059", 1, "first");
        ReportDelivery again = upsert("C-51059", 1, "second");

        assertThat(again.getDeliveryId()).isEqualTo(first.getDeliveryId());
        assertThat(again.getStatus()).isEqualTo(DeliveryStatus.PENDING);
        assertThat(repository.loadPdf(again.getDeliveryId())).isEqualTo(pdf("second"));
    }

    @Test
    void upsertOverwritesSameRunSeqSizeExceededRow() {
        ReportDelivery first = upsert("C-51059", 1, "first");
        repository.markSizeExceeded(first.getDeliveryId(), "too big");

        assertThat(upsert("C-51059", 1, "second").getStatus()).isEqualTo(DeliveryStatus.PENDING);
    }

    @Test
    void upsertReturnsEmptyForSameRunSeqSentRow() {
        ReportDelivery first = upsert("C-51059", 1, "first");
        assertThat(repository.claim(first.getDeliveryId(), first.getVersion())).isTrue();

        assertThat(repository.upsertForRun(TYPE, DAY, 1, reportId("C-51059"), file("C-51059"), pdf("second"),
                "b".repeat(64))).isEmpty();
        assertThat(repository.loadPdf(first.getDeliveryId())).isEqualTo(pdf("first"));
        assertThat(column(first.getDeliveryId(), "STATUS")).isEqualTo("SENT");
    }

    @Test
    void upsertNeverTouchesAnotherReportTypesRow() {
        ReportDelivery other = repository.upsertForRun("TEST", DAY, 1, "TEST-2026-11-21-C-51059", file("C-51059"),
                pdf("other"), "c".repeat(64)).orElseThrow();
        setStatus(other.getDeliveryId(), DeliveryStatus.ACKED);

        ReportDelivery mine = upsert("C-51059", 2, "mine");

        assertThat(mine.getDeliveryId()).isNotEqualTo(other.getDeliveryId());
        assertThat(column(other.getDeliveryId(), "STATUS")).isEqualTo("ACKED");
        assertThat(column(other.getDeliveryId(), "RUN_SEQ")).isEqualTo(1);
        assertThat(repository.loadPdf(other.getDeliveryId())).isEqualTo(pdf("other"));
    }

    // ---- claim ----

    @Test
    void claimMovesToSentOnceAndCountsAttempt() {
        ReportDelivery d = upsert("C-51059", 1, "x");
        assertThat(repository.claim(d.getDeliveryId(), d.getVersion())).isTrue();
        assertThat(repository.claim(d.getDeliveryId(), d.getVersion())).isFalse();
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("SENT");
        assertThat(column(d.getDeliveryId(), "ATTEMPT_COUNT")).isEqualTo(1);
        assertThat(column(d.getDeliveryId(), "LAST_SENT_TS")).isNotNull();
    }

    @Test
    void twoConcurrentClaimsOnSameRowAndVersionGiveExactlyOneWinner() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                ReportDelivery d = upsert("G-" + round, 1, "x");
                var barrier = new CyclicBarrier(2);
                Callable<Boolean> claim = () -> {
                    barrier.await();
                    return repository.claim(d.getDeliveryId(), d.getVersion());
                };
                List<Future<Boolean>> results = pool.invokeAll(List.of(claim, claim));
                var outcomes = new ArrayList<Boolean>();
                for (Future<Boolean> f : results) {
                    outcomes.add(f.get());
                }
                assertThat(outcomes).as("round %d", round).containsExactlyInAnyOrder(true, false);
                assertThat(column(d.getDeliveryId(), "ATTEMPT_COUNT")).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- attempts and acks ----

    @Test
    void attemptsAreFoundByCorrelationIdOrMessageId() {
        ReportDelivery d = upsert("C-51059", 1, "x");
        repository.insertAttempt(d, 1, "EXCEPTION-2026-11-21-C-51059-1-1", "ID:414d5120", DeliveryStatus.SENT, null);

        DeliveryAttempt byCorr = repository.findAttemptByCorrelationId("EXCEPTION-2026-11-21-C-51059-1-1")
                .orElseThrow();
        assertThat(byCorr.getDeliveryId()).isEqualTo(d.getDeliveryId());
        assertThat(byCorr.getRunSeq()).isEqualTo(1);
        assertThat(byCorr.getAttemptNo()).isEqualTo(1);
        assertThat(repository.findAttemptByMessageId("ID:414d5120")).contains(byCorr);
        assertThat(repository.findAttemptByCorrelationId("ID:414d5120")).isEmpty();
        assertThat(repository.findAttemptByMessageId("nope")).isEmpty();

        repository.recordAck(byCorr.getAttemptId(), true, "stored");
        Map<String, Object> attempt = attempt(byCorr.getAttemptId());
        assertThat(attempt).containsEntry("OUTCOME", "ACKED").containsEntry("ACK_REASON", "stored");
        assertThat(attempt.get("ACK_TS")).isNotNull();
        repository.recordAck(byCorr.getAttemptId(), false, null);
        assertThat(attempt(byCorr.getAttemptId())).containsEntry("OUTCOME", "NACKED");
    }

    @Test
    void markAckedClearsPdfAndOnlyMatchesCurrentRunSeqAndNonFinalStatus() {
        ReportDelivery d = upsert("C-51059", 2, "x");
        repository.claim(d.getDeliveryId(), d.getVersion());

        assertThat(repository.markAcked(d.getDeliveryId(), 1, "old run")).isFalse();
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("SENT");
        assertThat(repository.loadPdf(d.getDeliveryId())).isNotNull();

        assertThat(repository.markAcked(d.getDeliveryId(), 2, "stored")).isTrue();
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("ACKED");
        assertThat(column(d.getDeliveryId(), "ACK_REASON")).isEqualTo("stored");
        assertThat(repository.loadPdf(d.getDeliveryId())).isNull();

        assertThat(repository.markAcked(d.getDeliveryId(), 2, "again")).isFalse();
        assertThat(repository.markNacked(d.getDeliveryId(), 2, "late nack")).isFalse();
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("ACKED");
    }

    @Test
    void markAckedAcceptsTimedOutNackedAndSendFailedRows() {
        for (DeliveryStatus status : List.of(DeliveryStatus.TIMED_OUT, DeliveryStatus.NACKED,
                DeliveryStatus.SEND_FAILED)) {
            ReportDelivery d = upsert("G-" + status.name().replace('_', '.'), 1, "x");
            setStatus(d.getDeliveryId(), status);
            assertThat(repository.markAcked(d.getDeliveryId(), 1, null)).as(status.name()).isTrue();
        }
    }

    @Test
    void markNackedOnlyMatchesCurrentRunSeqAndSentOrTimedOut() {
        ReportDelivery d = upsert("C-51059", 2, "x");
        repository.claim(d.getDeliveryId(), d.getVersion());

        assertThat(repository.markNacked(d.getDeliveryId(), 1, "old run")).isFalse();
        assertThat(repository.markNacked(d.getDeliveryId(), 2, "rejected")).isTrue();
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("NACKED");
        assertThat(repository.loadPdf(d.getDeliveryId())).isNotNull();
        assertThat(repository.markNacked(d.getDeliveryId(), 2, "again")).isFalse();

        for (DeliveryStatus status : List.of(DeliveryStatus.FAILED_PERMANENT, DeliveryStatus.NOT_REQUIRED,
                DeliveryStatus.FAILED_SIZE_EXCEEDED, DeliveryStatus.SEND_FAILED, DeliveryStatus.PENDING)) {
            setStatus(d.getDeliveryId(), status);
            assertThat(repository.markNacked(d.getDeliveryId(), 2, "x")).as(status.name()).isFalse();
            assertThat(repository.markAcked(d.getDeliveryId(), 2, "x")).as(status.name())
                    .isEqualTo(status == DeliveryStatus.SEND_FAILED);
        }
        setStatus(d.getDeliveryId(), DeliveryStatus.TIMED_OUT);
        assertThat(repository.markNacked(d.getDeliveryId(), 2, "late")).isTrue();
    }

    @Test
    void markSizeExceededOnlyFromPendingAndMarkSendFailedOnlyFromSent() {
        ReportDelivery d = upsert("C-51059", 1, "x");
        repository.markSendFailed(d.getDeliveryId(), "not sent yet");
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("PENDING");
        repository.markSizeExceeded(d.getDeliveryId(), "5000000 > 4000000");
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("FAILED_SIZE_EXCEEDED");
        assertThat(column(d.getDeliveryId(), "LAST_ERROR")).isEqualTo("5000000 > 4000000");

        ReportDelivery e = upsert("G-1", 1, "x");
        repository.claim(e.getDeliveryId(), e.getVersion());
        repository.markSizeExceeded(e.getDeliveryId(), "late");
        assertThat(column(e.getDeliveryId(), "STATUS")).isEqualTo("SENT");
        repository.markSendFailed(e.getDeliveryId(), "MQRC 2009");
        assertThat(column(e.getDeliveryId(), "STATUS")).isEqualTo("SEND_FAILED");
        assertThat(column(e.getDeliveryId(), "LAST_ERROR")).isEqualTo("MQRC 2009");
    }

    // ---- retry support ----

    @Test
    void markTimedOutOnlyTouchesSentRowsOlderThanCutoff() {
        ReportDelivery old = sent("G-OLD", 300);
        ReportDelivery fresh = sent("G-FRESH", 10);
        ReportDelivery oldNacked = sent("G-NACKED", 300);
        setStatus(oldNacked.getDeliveryId(), DeliveryStatus.NACKED);
        repository.insertAttempt(old, 1, "corr-old", "m1", DeliveryStatus.SENT, null);
        repository.insertAttempt(fresh, 1, "corr-fresh", "m2", DeliveryStatus.SENT, null);
        jdbc.update("UPDATE ORCH_EXC.REPORT_DELIVERY_ATTEMPT SET SENT_TS = CURRENT TIMESTAMP - 300 MINUTES"
                + " WHERE CORRELATION_ID = 'corr-old'", Map.of());

        assertThat(repository.markTimedOut(240)).isEqualTo(1);

        assertThat(column(old.getDeliveryId(), "STATUS")).isEqualTo("TIMED_OUT");
        assertThat(column(fresh.getDeliveryId(), "STATUS")).isEqualTo("SENT");
        assertThat(column(oldNacked.getDeliveryId(), "STATUS")).isEqualTo("NACKED");
        assertThat(outcome("corr-old")).isEqualTo("TIMED_OUT");
        assertThat(outcome("corr-fresh")).isEqualTo("SENT");
        assertThat(repository.markTimedOut(240)).isZero();
    }

    @Test
    void findRetryCandidatesReturnsRetryableRowsOfCompletedRunsOnly() {
        run(TYPE, 1, "COMPLETED");
        run("TEST", 1, "IN_PROGRESS");
        ReportDelivery nacked = statusRow(TYPE, "G-1", 1, DeliveryStatus.NACKED);
        ReportDelivery timedOut = statusRow(TYPE, "G-2", 1, DeliveryStatus.TIMED_OUT);
        ReportDelivery sendFailed = statusRow(TYPE, "G-3", 1, DeliveryStatus.SEND_FAILED);
        statusRow(TYPE, "G-4", 1, DeliveryStatus.SENT);
        statusRow(TYPE, "G-5", 1, DeliveryStatus.ACKED);
        statusRow(TYPE, "G-6", 1, DeliveryStatus.FAILED_PERMANENT);
        // same date, same seq, same group key, but another report type whose run is not COMPLETED
        statusRow("TEST", "G-1", 1, DeliveryStatus.NACKED);
        // run seq 2 of EXCEPTION has no COMPLETED run
        statusRow(TYPE, "G-7", 2, DeliveryStatus.NACKED);

        List<ReportDelivery> candidates = repository.findRetryCandidates();

        assertThat(candidates).extracting(ReportDelivery::getDeliveryId).containsExactly(nacked.getDeliveryId(),
                timedOut.getDeliveryId(), sendFailed.getDeliveryId());
        ReportDelivery first = candidates.get(0);
        assertThat(first.getReportType()).isEqualTo(TYPE);
        assertThat(first.getGroupAttributes()).containsEntry("courtTypeCode", "C");
        assertThat(first.getStatus()).isEqualTo(DeliveryStatus.NACKED);
    }

    @Test
    void findRetryCandidatesNeverLoadsTheBlob() {
        assertThat(ReportDeliveryRepository.FIND_RETRY_CANDIDATES).doesNotContain("PDF_CONTENT");
        assertThat(Arrays.stream(ReportDelivery.class.getDeclaredFields()).map(Field::getType))
                .doesNotContain(byte[].class);
    }

    @Test
    void markFailedPermanentNeedsMatchingVersion() {
        ReportDelivery d = statusRow(TYPE, "G-1", 1, DeliveryStatus.NACKED);
        int version = ((Number) column(d.getDeliveryId(), "VERSION")).intValue();
        assertThat(repository.markFailedPermanent(d.getDeliveryId(), version + 1)).isFalse();
        assertThat(repository.markFailedPermanent(d.getDeliveryId(), version)).isTrue();
        assertThat(column(d.getDeliveryId(), "STATUS")).isEqualTo("FAILED_PERMANENT");
    }

    @Test
    void markNotRequiredIsScopedToReportTypeSkipsFinalStatusesAndClearsPdf() {
        ReportDelivery pending = statusRow(TYPE, "G-1", 1, DeliveryStatus.PENDING);
        ReportDelivery nacked = statusRow(TYPE, "G-2", 1, DeliveryStatus.NACKED);
        ReportDelivery acked = statusRow(TYPE, "G-3", 1, DeliveryStatus.ACKED);
        ReportDelivery permanent = statusRow(TYPE, "G-4", 1, DeliveryStatus.FAILED_PERMANENT);
        ReportDelivery current = statusRow(TYPE, "G-5", 2, DeliveryStatus.SENT);
        ReportDelivery otherType = statusRow("TEST", "G-1", 1, DeliveryStatus.NACKED);

        assertThat(repository.markNotRequired(TYPE, DAY, 2)).isEqualTo(2);

        assertThat(column(pending.getDeliveryId(), "STATUS")).isEqualTo("NOT_REQUIRED");
        assertThat(column(nacked.getDeliveryId(), "STATUS")).isEqualTo("NOT_REQUIRED");
        assertThat(repository.loadPdf(nacked.getDeliveryId())).isNull();
        assertThat(column(acked.getDeliveryId(), "STATUS")).isEqualTo("ACKED");
        assertThat(column(permanent.getDeliveryId(), "STATUS")).isEqualTo("FAILED_PERMANENT");
        assertThat(repository.loadPdf(permanent.getDeliveryId())).isNotNull();
        assertThat(column(current.getDeliveryId(), "STATUS")).isEqualTo("SENT");
        assertThat(column(otherType.getDeliveryId(), "STATUS")).isEqualTo("NACKED");
        assertThat(repository.loadPdf(otherType.getDeliveryId())).isNotNull();
    }

    // ---- truncation ----

    @Test
    void longTextIsTruncatedNotRejected() {
        ReportDelivery d = upsert("C-51059", 1, "x");
        repository.claim(d.getDeliveryId(), d.getVersion());
        String longError = "汉".repeat(1000); // 3000 bytes
        repository.markSendFailed(d.getDeliveryId(), longError);
        assertThat(bytes(column(d.getDeliveryId(), "LAST_ERROR"))).isEqualTo(1998); // 666 whole characters

        repository.insertAttempt(d, 1, "corr-1", "m".repeat(150), DeliveryStatus.SEND_FAILED, longError);
        DeliveryAttempt attempt = repository.findAttemptByCorrelationId("corr-1").orElseThrow();
        Map<String, Object> row = attempt(attempt.getAttemptId());
        assertThat(bytes(row.get("ERROR_TEXT"))).isEqualTo(1998);
        assertThat(bytes(row.get("JMS_MESSAGE_ID"))).isEqualTo(100);

        repository.recordAck(attempt.getAttemptId(), false, "é".repeat(800)); // 1600 bytes
        assertThat(attempt(attempt.getAttemptId()).get("ACK_REASON")).isEqualTo("é".repeat(500));

        setStatus(d.getDeliveryId(), DeliveryStatus.SENT);
        assertThat(repository.markNacked(d.getDeliveryId(), 1, "x".repeat(1200))).isTrue();
        assertThat(bytes(column(d.getDeliveryId(), "ACK_REASON"))).isEqualTo(1000);
    }

    // ---- helpers ----

    private ReportDelivery upsert(String groupKey, int runSeq, String content) {
        return repository.upsertForRun(TYPE, DAY, runSeq, reportId(groupKey), file(groupKey), pdf(content),
                "a".repeat(64)).orElseThrow();
    }

    private ReportDelivery sent(String groupKey, int sentMinutesAgo) {
        ReportDelivery d = upsert(groupKey, 1, "x");
        repository.claim(d.getDeliveryId(), d.getVersion());
        jdbc.update("UPDATE ORCH_EXC.REPORT_DELIVERY SET LAST_SENT_TS = CURRENT TIMESTAMP - CAST(:ago AS INTEGER)"
                + " MINUTES WHERE DELIVERY_ID = :id", Map.of("ago", sentMinutesAgo, "id", d.getDeliveryId()));
        return d;
    }

    private ReportDelivery statusRow(String reportType, String groupKey, int runSeq, DeliveryStatus status) {
        ReportDelivery d = repository.upsertForRun(reportType, DAY, runSeq,
                reportType + "-" + DAY + "-" + groupKey, file(groupKey), pdf("x"), "a".repeat(64)).orElseThrow();
        setStatus(d.getDeliveryId(), status);
        return d;
    }

    private void run(String reportType, int runSeq, String status) {
        jdbc.update("INSERT INTO ORCH_EXC.REPORT_RUN (REPORT_TYPE, RUN_DATE, RUN_SEQ, STATUS, STARTED_TS)"
                + " VALUES (:type, :day, :seq, :status, CURRENT TIMESTAMP)", new MapSqlParameterSource()
                        .addValue("type", reportType).addValue("day", java.sql.Date.valueOf(DAY))
                        .addValue("seq", runSeq).addValue("status", status));
    }

    private void setStatus(long deliveryId, DeliveryStatus status) {
        jdbc.update("UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = :status WHERE DELIVERY_ID = :id",
                Map.of("status", status.name(), "id", deliveryId));
    }

    private Object column(long deliveryId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM ORCH_EXC.REPORT_DELIVERY WHERE DELIVERY_ID = :id",
                Map.of("id", deliveryId), Object.class);
    }

    private Map<String, Object> attempt(long attemptId) {
        return jdbc.queryForMap("SELECT * FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT WHERE ATTEMPT_ID = :id",
                Map.of("id", attemptId));
    }

    private String outcome(String correlationId) {
        return jdbc.queryForObject("SELECT OUTCOME FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT WHERE CORRELATION_ID = :c",
                Map.of("c", correlationId), String.class);
    }

    private static int bytes(Object text) {
        return ((String) text).getBytes(StandardCharsets.UTF_8).length;
    }

    private static ReportFile file(String groupKey) {
        var attrs = new LinkedHashMap<String, String>();
        attrs.put("courtTypeCode", "C");
        attrs.put("fipsCode", "51059");
        return new ReportFile(groupKey, attrs, 3, () -> pdf(groupKey));
    }

    private static String reportId(String groupKey) {
        return TYPE + "-" + DAY + "-" + groupKey;
    }

    private static byte[] pdf(String content) {
        return ("%PDF-1.4 " + content).getBytes(StandardCharsets.US_ASCII);
    }
}
