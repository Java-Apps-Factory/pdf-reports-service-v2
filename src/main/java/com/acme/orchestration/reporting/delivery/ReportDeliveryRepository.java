package com.acme.orchestration.reporting.delivery;

import com.acme.orchestration.reporting.support.DbText;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** REPORT_DELIVERY and REPORT_DELIVERY_ATTEMPT access through conditional updates. FR-7, FR-8, FR-9, FR-10, FR-12, NFR-5, NFR-8 */
@Repository
public class ReportDeliveryRepository {

    static final int REPORT_TYPE_MAX_BYTES = 20;
    static final int GROUP_KEY_MAX_BYTES = 50;
    static final int GROUP_ATTRIBUTES_MAX_BYTES = 500;
    static final int REPORT_ID_MAX_BYTES = 100;
    static final int SHA256_MAX_BYTES = 64;
    static final int CORRELATION_ID_MAX_BYTES = 120;
    static final int JMS_MESSAGE_ID_MAX_BYTES = 100;
    static final int ACK_REASON_MAX_BYTES = 1000;
    static final int LAST_ERROR_MAX_BYTES = 2000;
    static final int ERROR_TEXT_MAX_BYTES = 2000;

    static final String UPSERT_UPDATE = "UPDATE ORCH_EXC.REPORT_DELIVERY\n"
            + "SET    GROUP_ATTRIBUTES = :attrs, REPORT_ID = :reportId, RUN_SEQ = :runSeq, STATUS = 'PENDING',\n"
            + "       ITEM_COUNT = :itemCount, PDF_BYTES = :bytes, PDF_SHA256 = :sha, PDF_CONTENT = :pdf,"
            + " ATTEMPT_COUNT = 0,\n"
            + "       LAST_SENT_TS = NULL, ACK_TS = NULL, ACK_REASON = NULL, LAST_ERROR = NULL,\n"
            + "       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  REPORT_TYPE = :reportType AND RUN_DATE = :runDate AND GROUP_KEY = :groupKey\n"
            + "  AND  (RUN_SEQ < :runSeq OR STATUS IN ('PENDING','FAILED_SIZE_EXCEEDED'))";

    static final String UPSERT_INSERT = "INSERT INTO ORCH_EXC.REPORT_DELIVERY (REPORT_TYPE, RUN_DATE, GROUP_KEY,"
            + " GROUP_ATTRIBUTES, REPORT_ID,\n"
            + "       RUN_SEQ, STATUS, ITEM_COUNT, PDF_BYTES, PDF_SHA256, PDF_CONTENT)\n"
            + "VALUES (:reportType, :runDate, :groupKey, :attrs, :reportId, :runSeq, 'PENDING', :itemCount, :bytes,"
            + " :sha, :pdf)";

    static final String UPSERT_SELECT = "SELECT DELIVERY_ID, REPORT_TYPE, RUN_DATE, GROUP_KEY, GROUP_ATTRIBUTES,"
            + " REPORT_ID, RUN_SEQ,\n"
            + "       STATUS, ITEM_COUNT, PDF_BYTES, PDF_SHA256, ATTEMPT_COUNT, LAST_SENT_TS, ACK_TS, ACK_REASON,\n"
            + "       LAST_ERROR, VERSION, UPDATED_TS\n"
            + "FROM   ORCH_EXC.REPORT_DELIVERY\n"
            + "WHERE  REPORT_TYPE = :reportType AND RUN_DATE = :runDate AND GROUP_KEY = :groupKey";

    static final String CLAIM = "UPDATE ORCH_EXC.REPORT_DELIVERY\n"
            + "SET    STATUS = 'SENT', ATTEMPT_COUNT = ATTEMPT_COUNT + 1, LAST_SENT_TS = CURRENT TIMESTAMP,\n"
            + "       LAST_ERROR = NULL, VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  DELIVERY_ID = :id AND VERSION = :version\n"
            + "  AND  STATUS IN ('PENDING','TIMED_OUT','NACKED','SEND_FAILED')";

    static final String LOAD_PDF = "SELECT PDF_CONTENT FROM ORCH_EXC.REPORT_DELIVERY WHERE DELIVERY_ID = :id";

    static final String MARK_SIZE_EXCEEDED =
            "UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = 'FAILED_SIZE_EXCEEDED', LAST_ERROR = :error,\n"
            + "       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  DELIVERY_ID = :id AND STATUS = 'PENDING'";

    static final String MARK_SEND_FAILED =
            "UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = 'SEND_FAILED', LAST_ERROR = :error,\n"
            + "       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  DELIVERY_ID = :id AND STATUS = 'SENT'";

    static final String INSERT_ATTEMPT = "INSERT INTO ORCH_EXC.REPORT_DELIVERY_ATTEMPT (DELIVERY_ID, RUN_SEQ,"
            + " ATTEMPT_NO, CORRELATION_ID,\n"
            + "       JMS_MESSAGE_ID, SENT_TS, PDF_BYTES, PDF_SHA256, OUTCOME, ERROR_TEXT)\n"
            + "VALUES (:deliveryId, :runSeq, :attemptNo, :correlationId, :jmsMessageId, CURRENT TIMESTAMP,\n"
            + "        :bytes, :sha, :outcome, :errorText)";

    static final String FIND_ATTEMPT_BY_CORRELATION_ID =
            "SELECT ATTEMPT_ID, DELIVERY_ID, RUN_SEQ, ATTEMPT_NO, CORRELATION_ID\n"
            + "FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT WHERE CORRELATION_ID = :id";

    static final String FIND_ATTEMPT_BY_MESSAGE_ID =
            "SELECT ATTEMPT_ID, DELIVERY_ID, RUN_SEQ, ATTEMPT_NO, CORRELATION_ID\n"
            + "FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT WHERE JMS_MESSAGE_ID = :id";

    static final String RECORD_ACK = "UPDATE ORCH_EXC.REPORT_DELIVERY_ATTEMPT\n"
            + "SET OUTCOME = :outcome, ACK_TS = CURRENT TIMESTAMP, ACK_REASON = :reason\n"
            + "WHERE ATTEMPT_ID = :attemptId";

    static final String MARK_ACKED = "UPDATE ORCH_EXC.REPORT_DELIVERY\n"
            + "SET    STATUS = 'ACKED', ACK_TS = CURRENT TIMESTAMP, ACK_REASON = :reason, PDF_CONTENT = NULL,\n"
            + "       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  DELIVERY_ID = :id AND RUN_SEQ = :runSeq\n"
            + "  AND  STATUS IN ('SENT','TIMED_OUT','NACKED','SEND_FAILED')";

    static final String MARK_NACKED = "UPDATE ORCH_EXC.REPORT_DELIVERY\n"
            + "SET    STATUS = 'NACKED', ACK_TS = CURRENT TIMESTAMP, ACK_REASON = :reason,\n"
            + "       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  DELIVERY_ID = :id AND RUN_SEQ = :runSeq AND STATUS IN ('SENT','TIMED_OUT')";

    static final String MARK_TIMED_OUT_DELIVERIES = "UPDATE ORCH_EXC.REPORT_DELIVERY\n"
            + "SET    STATUS = 'TIMED_OUT', VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  STATUS = 'SENT' AND LAST_SENT_TS < CURRENT TIMESTAMP - CAST(:minutes AS INTEGER) MINUTES";

    static final String MARK_TIMED_OUT_ATTEMPTS =
            "UPDATE ORCH_EXC.REPORT_DELIVERY_ATTEMPT SET OUTCOME = 'TIMED_OUT'\n"
            + "WHERE  OUTCOME = 'SENT' AND SENT_TS < CURRENT TIMESTAMP - CAST(:minutes AS INTEGER) MINUTES";

    static final String FIND_RETRY_CANDIDATES = "SELECT d.DELIVERY_ID, d.REPORT_TYPE, d.RUN_DATE, d.GROUP_KEY,"
            + " d.GROUP_ATTRIBUTES, d.REPORT_ID, d.RUN_SEQ,\n"
            + "       d.STATUS, d.ITEM_COUNT, d.PDF_BYTES, d.PDF_SHA256, d.ATTEMPT_COUNT, d.VERSION\n"
            + "FROM   ORCH_EXC.REPORT_DELIVERY d\n"
            + "JOIN   ORCH_EXC.REPORT_RUN r\n"
            + "       ON r.REPORT_TYPE = d.REPORT_TYPE AND r.RUN_DATE = d.RUN_DATE AND r.RUN_SEQ = d.RUN_SEQ\n"
            + "WHERE  d.STATUS IN ('TIMED_OUT','NACKED','SEND_FAILED') AND r.STATUS = 'COMPLETED'\n"
            + "ORDER BY d.DELIVERY_ID";

    static final String MARK_FAILED_PERMANENT =
            "UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = 'FAILED_PERMANENT', VERSION = VERSION + 1,\n"
            + "       UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  DELIVERY_ID = :id AND VERSION = :version";

    static final String MARK_NOT_REQUIRED = "UPDATE ORCH_EXC.REPORT_DELIVERY\n"
            + "SET    STATUS = 'NOT_REQUIRED', PDF_CONTENT = NULL, VERSION = VERSION + 1,"
            + " UPDATED_TS = CURRENT TIMESTAMP\n"
            + "WHERE  REPORT_TYPE = :reportType AND RUN_DATE = :runDate AND RUN_SEQ < :runSeq\n"
            + "  AND  STATUS NOT IN ('ACKED','FAILED_PERMANENT','FAILED_SIZE_EXCEEDED','NOT_REQUIRED')";

    private static final RowMapper<ReportDelivery> DELIVERY_MAPPER = ReportDeliveryRepository::mapDelivery;

    private static final RowMapper<DeliveryAttempt> ATTEMPT_MAPPER = (rs, rowNum) -> new DeliveryAttempt(
            rs.getLong("ATTEMPT_ID"), rs.getLong("DELIVERY_ID"), rs.getInt("RUN_SEQ"), rs.getInt("ATTEMPT_NO"),
            rs.getString("CORRELATION_ID"));

    private final NamedParameterJdbcTemplate jdbc;

    ReportDeliveryRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Writes the file of this run as PENDING (insert, or overwrite of an older-runSeq or still-PENDING row) and returns
     * it; empty when the row already belongs to this run and is past PENDING.
     */
    public Optional<ReportDelivery> upsertForRun(String reportType, LocalDate runDate, int runSeq, String reportId,
            ReportFile file, byte[] pdf, String sha256) {
        var params = new MapSqlParameterSource()
                .addValue("reportType", DbText.truncateUtf8(reportType, REPORT_TYPE_MAX_BYTES))
                .addValue("runDate", Date.valueOf(runDate))
                .addValue("groupKey", DbText.truncateUtf8(file.getGroupKey(), GROUP_KEY_MAX_BYTES))
                .addValue("attrs", DbText.truncateUtf8(encodeAttributes(file.getGroupAttributes()),
                        GROUP_ATTRIBUTES_MAX_BYTES))
                .addValue("reportId", DbText.truncateUtf8(reportId, REPORT_ID_MAX_BYTES))
                .addValue("runSeq", runSeq)
                .addValue("itemCount", file.getItemCount())
                .addValue("bytes", pdf.length)
                .addValue("sha", DbText.truncateUtf8(sha256, SHA256_MAX_BYTES))
                .addValue("pdf", new SqlParameterValue(Types.BLOB, pdf));
        if (jdbc.update(UPSERT_UPDATE, params) == 0) {
            try {
                jdbc.update(UPSERT_INSERT, params);
            } catch (DuplicateKeyException e) {
                return Optional.empty();
            }
        }
        return jdbc.query(UPSERT_SELECT, params, DELIVERY_MAPPER).stream().findFirst();
    }

    /** Moves the row to SENT if nobody changed it since it was read; true for exactly one concurrent caller. */
    boolean claim(long deliveryId, int version) {
        return jdbc.update(CLAIM, Map.of("id", deliveryId, "version", version)) == 1;
    }

    /** Returns the stored PDF, or null once it has been cleared. */
    byte[] loadPdf(long deliveryId) {
        return jdbc.queryForObject(LOAD_PDF, Map.of("id", deliveryId), (rs, rowNum) -> rs.getBytes(1));
    }

    void markSizeExceeded(long deliveryId, String error) {
        jdbc.update(MARK_SIZE_EXCEEDED, errorParams(deliveryId, error));
    }

    void markSendFailed(long deliveryId, String error) {
        jdbc.update(MARK_SEND_FAILED, errorParams(deliveryId, error));
    }

    void insertAttempt(ReportDelivery delivery, int attemptNo, String correlationId, String jmsMessageId,
            DeliveryStatus outcome, String errorText) {
        var params = new MapSqlParameterSource()
                .addValue("deliveryId", delivery.getDeliveryId())
                .addValue("runSeq", delivery.getRunSeq())
                .addValue("attemptNo", attemptNo)
                .addValue("correlationId", DbText.truncateUtf8(correlationId, CORRELATION_ID_MAX_BYTES))
                .addValue("jmsMessageId", DbText.truncateUtf8(jmsMessageId, JMS_MESSAGE_ID_MAX_BYTES))
                .addValue("bytes", delivery.getPdfBytes())
                .addValue("sha", DbText.truncateUtf8(delivery.getPdfSha256(), SHA256_MAX_BYTES))
                .addValue("outcome", outcome.name())
                .addValue("errorText", DbText.truncateUtf8(errorText, ERROR_TEXT_MAX_BYTES));
        jdbc.update(INSERT_ATTEMPT, params);
    }

    Optional<DeliveryAttempt> findAttemptByCorrelationId(String correlationId) {
        return jdbc.query(FIND_ATTEMPT_BY_CORRELATION_ID, Map.of("id", correlationId), ATTEMPT_MAPPER).stream()
                .findFirst();
    }

    Optional<DeliveryAttempt> findAttemptByMessageId(String jmsMessageId) {
        return jdbc.query(FIND_ATTEMPT_BY_MESSAGE_ID, Map.of("id", jmsMessageId), ATTEMPT_MAPPER).stream()
                .findFirst();
    }

    void recordAck(long attemptId, boolean success, String reason) {
        var params = new MapSqlParameterSource()
                .addValue("attemptId", attemptId)
                .addValue("outcome", (success ? DeliveryStatus.ACKED : DeliveryStatus.NACKED).name())
                .addValue("reason", DbText.truncateUtf8(reason, ACK_REASON_MAX_BYTES));
        jdbc.update(RECORD_ACK, params);
    }

    /** Marks the row ACKED and clears its PDF; false for another runSeq or a final row. */
    boolean markAcked(long deliveryId, int runSeq, String reason) {
        return jdbc.update(MARK_ACKED, ackParams(deliveryId, runSeq, reason)) == 1;
    }

    /** Marks the row NACKED; false for another runSeq or a row not SENT or TIMED_OUT. */
    boolean markNacked(long deliveryId, int runSeq, String reason) {
        return jdbc.update(MARK_NACKED, ackParams(deliveryId, runSeq, reason)) == 1;
    }

    /** Marks SENT rows and attempts older than the ack timeout TIMED_OUT; returns the delivery rows changed. */
    int markTimedOut(int ackTimeoutMinutes) {
        var params = Map.of("minutes", ackTimeoutMinutes);
        int deliveries = jdbc.update(MARK_TIMED_OUT_DELIVERIES, params);
        jdbc.update(MARK_TIMED_OUT_ATTEMPTS, params);
        return deliveries;
    }

    /** Returns TIMED_OUT, NACKED and SEND_FAILED rows of COMPLETED runs, without their PDFs. */
    List<ReportDelivery> findRetryCandidates() {
        return jdbc.query(FIND_RETRY_CANDIDATES, DELIVERY_MAPPER);
    }

    boolean markFailedPermanent(long deliveryId, int version) {
        return jdbc.update(MARK_FAILED_PERMANENT, Map.of("id", deliveryId, "version", version)) == 1;
    }

    /** Marks non-final rows of older runs of this report type and date NOT_REQUIRED and clears their PDFs. */
    public int markNotRequired(String reportType, LocalDate runDate, int runSeq) {
        var params = new MapSqlParameterSource()
                .addValue("reportType", reportType)
                .addValue("runDate", Date.valueOf(runDate))
                .addValue("runSeq", runSeq);
        return jdbc.update(MARK_NOT_REQUIRED, params);
    }

    private static MapSqlParameterSource errorParams(long deliveryId, String error) {
        return new MapSqlParameterSource()
                .addValue("id", deliveryId)
                .addValue("error", DbText.truncateUtf8(error, LAST_ERROR_MAX_BYTES));
    }

    private static MapSqlParameterSource ackParams(long deliveryId, int runSeq, String reason) {
        return new MapSqlParameterSource()
                .addValue("id", deliveryId)
                .addValue("runSeq", runSeq)
                .addValue("reason", DbText.truncateUtf8(reason, ACK_REASON_MAX_BYTES));
    }

    private static ReportDelivery mapDelivery(ResultSet rs, int rowNum) throws SQLException {
        return new ReportDelivery(rs.getLong("DELIVERY_ID"), rs.getString("REPORT_TYPE"),
                rs.getDate("RUN_DATE").toLocalDate(), rs.getString("GROUP_KEY"),
                decodeAttributes(rs.getString("GROUP_ATTRIBUTES")), rs.getString("REPORT_ID"), rs.getInt("RUN_SEQ"),
                DeliveryStatus.valueOf(rs.getString("STATUS")), rs.getInt("ITEM_COUNT"), rs.getInt("PDF_BYTES"),
                rs.getString("PDF_SHA256"), rs.getInt("ATTEMPT_COUNT"), rs.getInt("VERSION"));
    }

    /** Encodes attributes as {@code k1=v1;k2=v2}, keeping order; ReportFile has already validated them. */
    private static String encodeAttributes(Map<String, String> attributes) {
        var joiner = new StringJoiner(";");
        attributes.forEach((key, value) -> joiner.add(key + "=" + value));
        return joiner.toString();
    }

    private static Map<String, String> decodeAttributes(String encoded) {
        var attributes = new LinkedHashMap<String, String>();
        if (encoded != null && !encoded.isEmpty()) {
            for (String pair : encoded.split(";")) {
                int eq = pair.indexOf('=');
                attributes.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return Collections.unmodifiableMap(attributes);
    }
}
