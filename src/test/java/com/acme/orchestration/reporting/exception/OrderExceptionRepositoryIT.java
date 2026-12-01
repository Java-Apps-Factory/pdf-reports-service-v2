package com.acme.orchestration.reporting.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.orchestration.reporting.support.Db2TestSupport;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class OrderExceptionRepositoryIT {

    private static final List<String> RESOLVED = List.of("COMPLETED");
    private static final int SETTLE_MINUTES = 15;

    private final NamedParameterJdbcTemplate jdbc = Db2TestSupport.jdbc();
    private final OrderExceptionRepository repository = repository(500);

    @BeforeEach
    void clean() {
        Db2TestSupport.deleteAll();
    }

    @Test
    void resolveChunkResolvesOnlyWhenAllThreeGuardConditionsHold() {
        // all three hold: COMPLETED, modified after last seen, last seen 60 min ago (> 15 min settle window)
        exception("O1", "CI1", "SUB", "BUSINESS", "OPEN", 60);
        caseItem("O1", "CI1", "COMPLETED", 30);
        // (a) fails: case item status not in the resolved list
        exception("O2", "CI2", "SUB", "BUSINESS", "OPEN", 60);
        caseItem("O2", "CI2", "FAILED", 30);
        // (b) fails: case item modified before the exception was last seen
        exception("O3", "CI3", "SUB", "BUSINESS", "OPEN", 60);
        caseItem("O3", "CI3", "COMPLETED", 90);
        // (c) fails: last seen inside the settle window
        exception("O4", "CI4", "SUB", "BUSINESS", "OPEN", 5);
        caseItem("O4", "CI4", "COMPLETED", 1);
        // no case item at all
        exception("O5", "CI5", "SUB", "BUSINESS", "OPEN", 60);

        assertThat(repository.resolveChunk(RESOLVED, SETTLE_MINUTES)).isEqualTo(1);

        assertThat(status("O1")).containsEntry("STATUS", "RESOLVED").containsEntry("RESOLVED_BY", "SYSTEM:CASE_ITEM")
                .containsEntry("VERSION", 1);
        assertThat(status("O1").get("RESOLVED_TS")).isNotNull();
        for (String order : List.of("O2", "O3", "O4", "O5")) {
            assertThat(status(order)).containsEntry("STATUS", "OPEN").containsEntry("VERSION", 0);
        }
        assertThat(repository.resolveChunk(RESOLVED, SETTLE_MINUTES)).isZero();
    }

    @Test
    void resolveChunkReturnsZeroWhenNothingQualifies() {
        exception("O1", "CI1", "SUB", "BUSINESS", "OPEN", 60);
        assertThat(repository.resolveChunk(RESOLVED, SETTLE_MINUTES)).isZero();
    }

    @Test
    void resolveChunkRespectsChunkSize() {
        for (int i = 1; i <= 5; i++) {
            exception("O" + i, "CI" + i, "SUB", "BUSINESS", "OPEN", 60);
            caseItem("O" + i, "CI" + i, "COMPLETED", 30);
        }
        OrderExceptionRepository chunked = repository(2);

        assertThat(chunked.resolveChunk(RESOLVED, SETTLE_MINUTES)).isEqualTo(2);
        assertThat(chunked.resolveChunk(RESOLVED, SETTLE_MINUTES)).isEqualTo(2);
        assertThat(chunked.resolveChunk(RESOLVED, SETTLE_MINUTES)).isEqualTo(1);
        assertThat(chunked.resolveChunk(RESOLVED, SETTLE_MINUTES)).isZero();
    }

    @Test
    void resolveChunkUsesEveryConfiguredStatus() {
        exception("O1", "CI1", "SUB", "BUSINESS", "OPEN", 60);
        caseItem("O1", "CI1", "CANCELLED", 30);
        assertThat(repository.resolveChunk(RESOLVED, SETTLE_MINUTES)).isZero();
        assertThat(repository.resolveChunk(List.of("COMPLETED", "CANCELLED"), SETTLE_MINUTES)).isEqualTo(1);
    }

    @Test
    void findReportableFiltersAndOrdersAsSpecified() {
        exception("O9", "CI1", "SUB_B", "C", "51059", "S-2", "BUSINESS", "OPEN", 60, "corr-1");
        exception("O9", "CI1", "SUB_A", "C", "51059", "S-2", "BUSINESS", "OPEN", 60, null);
        exception("O1", "CI2", "SUB_A", "C", "51059", "S-2", "BUSINESS", "OPEN", 60, null);
        exception("O5", "CI1", "SUB_A", "C", "51059", "S-1", "BUSINESS", "OPEN", 60, null);
        exception("O2", "CI1", "SUB_A", "C", "51001", "S-9", "BUSINESS", "OPEN", 60, null);
        exception("O3", "CI1", "SUB_A", "G", "51999", "S-1", "BUSINESS", "OPEN", 60, null);
        // left out: TECHNICAL, RESOLVED, and guard-resolved (even inside the settle window)
        exception("T1", "CI1", "SUB_A", "C", "51059", "S-1", "TECHNICAL", "OPEN", 60, null);
        exception("R1", "CI1", "SUB_A", "C", "51059", "S-1", "BUSINESS", "RESOLVED", 60, null);
        exception("G1", "CI1", "SUB_A", "C", "51059", "S-1", "BUSINESS", "OPEN", 5, null);
        caseItem("G1", "CI1", "COMPLETED", 1);
        // still reportable: case item resolved but modified before the exception was last seen
        exception("K1", "CI1", "SUB_A", "J", "51001", "S-1", "BUSINESS", "OPEN", 60, null);
        caseItem("K1", "CI1", "COMPLETED", 90);

        List<ReportableException> rows = repository.findReportable(RESOLVED);

        assertThat(rows).extracting(r -> r.getCourtTypeCode() + "|" + r.getFipsCode() + "|" + r.getCodeSection()
                + "|" + r.getOrderId() + "|" + r.getCaseItemId() + "|" + r.getSubsystemCode())
                .containsExactly(
                        "C|51001|S-9|O2|CI1|SUB_A",
                        "C|51059|S-1|O5|CI1|SUB_A",
                        "C|51059|S-2|O1|CI2|SUB_A",
                        "C|51059|S-2|O9|CI1|SUB_A",
                        "C|51059|S-2|O9|CI1|SUB_B",
                        "G|51999|S-1|O3|CI1|SUB_A",
                        "J|51001|S-1|K1|CI1|SUB_A");
        ReportableException withCorrelation = rows.get(4);
        assertThat(withCorrelation.getErrorCode()).isEqualTo("E-O9");
        assertThat(withCorrelation.getErrorMessage()).isEqualTo("Message for O9");
        assertThat(withCorrelation.getCorrelationId()).isEqualTo("corr-1");
        assertThat(rows.get(3).getCorrelationId()).isNull();
    }

    private OrderExceptionRepository repository(int chunkSize) {
        var resolution = new ExceptionReportProperties.Resolution("ORD.CASE_ITEM", RESOLVED,
                Duration.ofMinutes(SETTLE_MINUTES), chunkSize);
        return new OrderExceptionRepository(jdbc, new ExceptionReportProperties(resolution, List.of(), null));
    }

    private void exception(String orderId, String caseItemId, String subsystem, String category, String status,
            int lastSeenMinutesAgo) {
        exception(orderId, caseItemId, subsystem, "C", "51059", "S-1", category, status, lastSeenMinutesAgo, null);
    }

    private void exception(String orderId, String caseItemId, String subsystem, String court, String fips,
            String section, String category, String status, int lastSeenMinutesAgo, String correlationId) {
        var params = new MapSqlParameterSource()
                .addValue("orderId", orderId).addValue("caseItemId", caseItemId).addValue("subsystem", subsystem)
                .addValue("court", court).addValue("fips", fips).addValue("section", section)
                .addValue("category", category).addValue("errorCode", "E-" + orderId)
                .addValue("message", "Message for " + orderId).addValue("correlationId", correlationId)
                .addValue("status", status).addValue("ago", lastSeenMinutesAgo);
        jdbc.update("INSERT INTO ORCH_EXC.ORDER_EXCEPTION (ORDER_ID, CASE_ITEM_ID, SUBSYSTEM_CODE, COURT_TYPE_CODE,"
                + " FIPS_CODE, CODE_SECTION, ERROR_CATEGORY, ERROR_CODE, ERROR_MESSAGE, CORRELATION_ID, STATUS,"
                + " FIRST_SEEN_TS, LAST_SEEN_TS) VALUES (:orderId, :caseItemId, :subsystem, :court, :fips, :section,"
                + " :category, :errorCode, :message, :correlationId, :status,"
                + " CURRENT TIMESTAMP - CAST(:ago AS INTEGER) MINUTES,"
                + " CURRENT TIMESTAMP - CAST(:ago AS INTEGER) MINUTES)", params);
    }

    private void caseItem(String orderId, String caseItemId, String status, int lastModifiedMinutesAgo) {
        var params = new MapSqlParameterSource().addValue("orderId", orderId).addValue("caseItemId", caseItemId)
                .addValue("status", status).addValue("ago", lastModifiedMinutesAgo);
        jdbc.update("INSERT INTO ORD.CASE_ITEM (ORDER_ID, CASE_ITEM_ID, STATUS, LAST_MODIFIED_TS) VALUES (:orderId,"
                + " :caseItemId, :status, CURRENT TIMESTAMP - CAST(:ago AS INTEGER) MINUTES)", params);
    }

    private Map<String, Object> status(String orderId) {
        return jdbc.queryForMap("SELECT STATUS, RESOLVED_BY, RESOLVED_TS, VERSION FROM ORCH_EXC.ORDER_EXCEPTION"
                + " WHERE ORDER_ID = :orderId", Map.of("orderId", orderId));
    }
}
