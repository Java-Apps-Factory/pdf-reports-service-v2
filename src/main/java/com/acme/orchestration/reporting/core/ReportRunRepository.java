package com.acme.orchestration.reporting.core;

import com.acme.orchestration.reporting.support.DbText;
import java.sql.Date;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** REPORT_RUN access with short auto-committed statements; UK_RUN guards concurrency. FR-10, FR-11, NFR-5, NFR-7 */
@Repository
class ReportRunRepository {

    static final int REPORT_TYPE_MAX_BYTES = 20;
    static final int ERROR_TEXT_MAX_BYTES = 2000;

    static final String FIND_LATEST = "SELECT RUN_ID, REPORT_TYPE, RUN_DATE, RUN_SEQ, STATUS FROM ORCH_EXC.REPORT_RUN\n"
            + "WHERE REPORT_TYPE = :reportType AND RUN_DATE = :runDate ORDER BY RUN_SEQ DESC FETCH FIRST 1 ROW ONLY";

    static final String INSERT_IN_PROGRESS =
            "INSERT INTO ORCH_EXC.REPORT_RUN (REPORT_TYPE, RUN_DATE, RUN_SEQ, STATUS, STARTED_TS)\n"
            + "VALUES (:reportType, :runDate, :runSeq, 'IN_PROGRESS', CURRENT TIMESTAMP)";

    static final String REOPEN =
            "UPDATE ORCH_EXC.REPORT_RUN SET STATUS = 'IN_PROGRESS', ENDED_TS = NULL, ERROR_TEXT = NULL\n"
            + "WHERE RUN_ID = :runId AND STATUS = 'FAILED'";

    static final String COMPLETE =
            "UPDATE ORCH_EXC.REPORT_RUN SET STATUS = 'COMPLETED', ENDED_TS = CURRENT TIMESTAMP,\n"
            + "       PREPARED_COUNT = :prepared, FILES_FOUND = :files, PDFS_SENT = :sent, PDFS_FAILED = :failed\n"
            + "WHERE RUN_ID = :runId";

    static final String FAIL =
            "UPDATE ORCH_EXC.REPORT_RUN SET STATUS = 'FAILED', ENDED_TS = CURRENT TIMESTAMP, ERROR_TEXT = :errorText\n"
            + "WHERE RUN_ID = :runId";

    private static final RowMapper<ReportRun> RUN_MAPPER = (rs, rowNum) -> new ReportRun(rs.getLong("RUN_ID"),
            rs.getString("REPORT_TYPE"), rs.getDate("RUN_DATE").toLocalDate(), rs.getInt("RUN_SEQ"),
            ReportRun.Status.valueOf(rs.getString("STATUS")));

    private final NamedParameterJdbcTemplate jdbc;

    ReportRunRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns the run with the highest runSeq for this report type and date. */
    Optional<ReportRun> findLatest(String reportType, LocalDate runDate) {
        var params = Map.of("reportType", reportType, "runDate", Date.valueOf(runDate));
        return jdbc.query(FIND_LATEST, params, RUN_MAPPER).stream().findFirst();
    }

    /** Inserts an IN_PROGRESS run; false when another trigger already inserted this runSeq. */
    boolean insertInProgress(String reportType, LocalDate runDate, int runSeq) {
        var params = new MapSqlParameterSource()
                .addValue("reportType", DbText.truncateUtf8(reportType, REPORT_TYPE_MAX_BYTES))
                .addValue("runDate", Date.valueOf(runDate))
                .addValue("runSeq", runSeq);
        try {
            jdbc.update(INSERT_IN_PROGRESS, params);
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    void reopen(long runId) {
        jdbc.update(REOPEN, Map.of("runId", runId));
    }

    void complete(long runId, int prepared, int files, int sent, int failed) {
        var params = new MapSqlParameterSource()
                .addValue("runId", runId)
                .addValue("prepared", prepared)
                .addValue("files", files)
                .addValue("sent", sent)
                .addValue("failed", failed);
        jdbc.update(COMPLETE, params);
    }

    void fail(long runId, String errorText) {
        var params = new MapSqlParameterSource()
                .addValue("runId", runId)
                .addValue("errorText", DbText.truncateUtf8(errorText, ERROR_TEXT_MAX_BYTES));
        jdbc.update(FAIL, params);
    }
}
