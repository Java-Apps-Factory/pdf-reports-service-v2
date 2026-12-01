package com.acme.orchestration.reporting.exception;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Reads reportable ORDER_EXCEPTION rows and resolves guard-resolved ones in chunks. FR-2, FR-3, NFR-5, NFR-7 */
@Repository
class OrderExceptionRepository {

    private static final String CASE_ITEM_TABLE = "<caseItemTable>";
    private static final String CHUNK_SIZE = "<chunkSize>";

    static final String RESOLVE_CHUNK = "UPDATE ORCH_EXC.ORDER_EXCEPTION\n"
            + "SET    STATUS = 'RESOLVED', RESOLVED_TS = CURRENT TIMESTAMP, RESOLVED_BY = 'SYSTEM:CASE_ITEM',\n"
            + "       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  STATUS = 'OPEN'\n"
            + "  AND  EXCEPTION_ID IN (\n"
            + "         SELECT e.EXCEPTION_ID FROM ORCH_EXC.ORDER_EXCEPTION e\n"
            + "         WHERE  e.STATUS = 'OPEN'\n"
            + "           AND  e.LAST_SEEN_TS < CURRENT TIMESTAMP - CAST(:settleMinutes AS INTEGER) MINUTES\n"
            + "           AND  EXISTS (SELECT 1 FROM " + CASE_ITEM_TABLE + " ci\n"
            + "                        WHERE ci.ORDER_ID = e.ORDER_ID AND ci.CASE_ITEM_ID = e.CASE_ITEM_ID\n"
            + "                          AND ci.STATUS IN (:resolvedStatuses)\n"
            + "                          AND ci.LAST_MODIFIED_TS > e.LAST_SEEN_TS)\n"
            + "         FETCH FIRST " + CHUNK_SIZE + " ROWS ONLY)";

    static final String FIND_REPORTABLE =
            "SELECT e.COURT_TYPE_CODE, e.FIPS_CODE, e.CODE_SECTION, e.ORDER_ID, e.CASE_ITEM_ID,\n"
            + "       e.SUBSYSTEM_CODE, e.ERROR_CODE, e.ERROR_MESSAGE, e.CORRELATION_ID\n"
            + "FROM   ORCH_EXC.ORDER_EXCEPTION e\n"
            + "WHERE  e.STATUS = 'OPEN' AND e.ERROR_CATEGORY = 'BUSINESS'\n"
            + "  AND  NOT EXISTS (SELECT 1 FROM " + CASE_ITEM_TABLE + " ci\n"
            + "                   WHERE ci.ORDER_ID = e.ORDER_ID AND ci.CASE_ITEM_ID = e.CASE_ITEM_ID\n"
            + "                     AND ci.STATUS IN (:resolvedStatuses)\n"
            + "                     AND ci.LAST_MODIFIED_TS > e.LAST_SEEN_TS)\n"
            + "ORDER BY e.COURT_TYPE_CODE, e.FIPS_CODE, e.CODE_SECTION, e.ORDER_ID, e.CASE_ITEM_ID,"
            + " e.SUBSYSTEM_CODE";

    private static final RowMapper<ReportableException> ROW_MAPPER = (rs, rowNum) -> new ReportableException(
            rs.getString("COURT_TYPE_CODE"), rs.getString("FIPS_CODE"), rs.getString("CODE_SECTION"),
            rs.getString("ORDER_ID"), rs.getString("CASE_ITEM_ID"), rs.getString("SUBSYSTEM_CODE"),
            rs.getString("ERROR_CODE"), rs.getString("ERROR_MESSAGE"), rs.getString("CORRELATION_ID"));

    private final NamedParameterJdbcTemplate jdbc;
    private final String resolveChunkSql;
    private final String findReportableSql;

    /** Inlines the case-item table and chunk size, both validated by {@link ExceptionReportProperties}. */
    OrderExceptionRepository(NamedParameterJdbcTemplate jdbc, ExceptionReportProperties properties) {
        this.jdbc = jdbc;
        String caseItemTable = properties.getResolution().getCaseItemTable();
        int chunkSize = properties.getResolution().getChunkSize();
        this.resolveChunkSql = RESOLVE_CHUNK.replace(CASE_ITEM_TABLE, caseItemTable)
                .replace(CHUNK_SIZE, Integer.toString(chunkSize));
        this.findReportableSql = FIND_REPORTABLE.replace(CASE_ITEM_TABLE, caseItemTable);
    }

    /** Resolves up to one chunk of open exceptions whose case item meets the guard; returns the rows resolved. */
    int resolveChunk(List<String> resolvedStatuses, int settleMinutes) {
        var params = new MapSqlParameterSource()
                .addValue("resolvedStatuses", resolvedStatuses)
                .addValue("settleMinutes", settleMinutes);
        return jdbc.update(resolveChunkSql, params);
    }

    /** Returns open BUSINESS exceptions not resolved by the guard, ordered for grouping. */
    List<ReportableException> findReportable(List<String> resolvedStatuses) {
        return jdbc.query(findReportableSql, Map.of("resolvedStatuses", resolvedStatuses), ROW_MAPPER);
    }
}
