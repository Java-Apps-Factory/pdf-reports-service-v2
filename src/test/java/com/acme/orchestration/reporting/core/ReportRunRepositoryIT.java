package com.acme.orchestration.reporting.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.orchestration.reporting.support.Db2TestSupport;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class ReportRunRepositoryIT {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 21);

    private final NamedParameterJdbcTemplate jdbc = Db2TestSupport.jdbc();
    private final ReportRunRepository repository = new ReportRunRepository(jdbc);

    @BeforeEach
    void clean() {
        Db2TestSupport.deleteAll();
    }

    @Test
    void insertInProgressReturnsFalseOnDuplicate() {
        assertThat(repository.insertInProgress("EXCEPTION", DAY, 1)).isTrue();
        assertThat(repository.insertInProgress("EXCEPTION", DAY, 1)).isFalse();
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void sameDateAndSeqForTwoReportTypesBothSucceed() {
        assertThat(repository.insertInProgress("EXCEPTION", DAY, 1)).isTrue();
        assertThat(repository.insertInProgress("TEST", DAY, 1)).isTrue();
        assertThat(count()).isEqualTo(2);
    }

    @Test
    void findLatestReturnsHighestRunSeqOfThatReportTypeOnly() {
        repository.insertInProgress("EXCEPTION", DAY, 1);
        repository.insertInProgress("EXCEPTION", DAY, 2);
        repository.insertInProgress("TEST", DAY, 3);
        repository.insertInProgress("EXCEPTION", DAY.plusDays(1), 4);

        ReportRun latest = repository.findLatest("EXCEPTION", DAY).orElseThrow();
        assertThat(latest.getReportType()).isEqualTo("EXCEPTION");
        assertThat(latest.getRunDate()).isEqualTo(DAY);
        assertThat(latest.getRunSeq()).isEqualTo(2);
        assertThat(latest.getStatus()).isEqualTo(ReportRun.Status.IN_PROGRESS);
        assertThat(repository.findLatest("EXCEPTION", DAY.minusDays(1))).isEmpty();
        assertThat(repository.findLatest("OTHER", DAY)).isEmpty();
    }

    @Test
    void completeStoresCountsAndEndTime() {
        repository.insertInProgress("EXCEPTION", DAY, 1);
        long runId = repository.findLatest("EXCEPTION", DAY).orElseThrow().getRunId();

        repository.complete(runId, 4, 7, 6, 1);

        Map<String, Object> row = row(runId);
        assertThat(row.get("STATUS")).isEqualTo("COMPLETED");
        assertThat(row.get("ENDED_TS")).isNotNull();
        assertThat(row).contains(Map.entry("PREPARED_COUNT", 4), Map.entry("FILES_FOUND", 7),
                Map.entry("PDFS_SENT", 6), Map.entry("PDFS_FAILED", 1));
    }

    @Test
    void failThenReopen() {
        repository.insertInProgress("EXCEPTION", DAY, 1);
        long runId = repository.findLatest("EXCEPTION", DAY).orElseThrow().getRunId();

        repository.fail(runId, "boom");
        assertThat(row(runId)).contains(Map.entry("STATUS", "FAILED"), Map.entry("ERROR_TEXT", "boom"));

        repository.reopen(runId);
        Map<String, Object> row = row(runId);
        assertThat(row.get("STATUS")).isEqualTo("IN_PROGRESS");
        assertThat(row.get("ENDED_TS")).isNull();
        assertThat(row.get("ERROR_TEXT")).isNull();
    }

    @Test
    void reopenLeavesNonFailedRunAlone() {
        repository.insertInProgress("EXCEPTION", DAY, 1);
        long runId = repository.findLatest("EXCEPTION", DAY).orElseThrow().getRunId();
        repository.complete(runId, 0, 0, 0, 0);

        repository.reopen(runId);

        assertThat(row(runId).get("STATUS")).isEqualTo("COMPLETED");
    }

    @Test
    void failTruncatesLongErrorText() {
        repository.insertInProgress("EXCEPTION", DAY, 1);
        long runId = repository.findLatest("EXCEPTION", DAY).orElseThrow().getRunId();

        repository.fail(runId, "é".repeat(1500)); // 3000 bytes

        String stored = (String) row(runId).get("ERROR_TEXT");
        assertThat(stored).isEqualTo("é".repeat(1000));
        assertThat(stored.getBytes(StandardCharsets.UTF_8)).hasSize(2000);
    }

    private int count() {
        return jdbc.getJdbcTemplate().queryForObject("SELECT COUNT(*) FROM ORCH_EXC.REPORT_RUN", Integer.class);
    }

    private Map<String, Object> row(long runId) {
        return jdbc.queryForMap("SELECT * FROM ORCH_EXC.REPORT_RUN WHERE RUN_ID = :id", Map.of("id", runId));
    }
}
