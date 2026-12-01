package com.acme.orchestration.reporting.support;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.Db2Container;
import org.testcontainers.utility.DockerImageName;

/** Test only: one shared DB2 container per test JVM with the ORCH_EXC DDL and a test CASE_ITEM table applied. */
public final class Db2TestSupport {

    public static final String IMAGE = "icr.io/db2_community/db2:11.5.9.0";

    private static Db2Container container;
    private static HikariDataSource dataSource;

    private Db2TestSupport() {
    }

    /** Starts the container and applies both DDL files on first use. */
    public static synchronized DataSource dataSource() {
        if (dataSource == null) {
            container = new Db2Container(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("ibmcom/db2"))
                    .acceptLicense()
                    .withStartupTimeout(Duration.ofMinutes(15));
            container.start();
            var config = new HikariConfig();
            config.setJdbcUrl(container.getJdbcUrl());
            config.setUsername(container.getUsername());
            config.setPassword(container.getPassword());
            config.setMaximumPoolSize(8);
            dataSource = new HikariDataSource(config);
            try (Connection connection = dataSource.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/test-case-item.sql"));
                ScriptUtils.executeSqlScript(connection,
                        new ClassPathResource("db/reporting/V1__orch_exc_schema.sql"));
            } catch (SQLException e) {
                throw new IllegalStateException("DDL failed", e);
            }
        }
        return dataSource;
    }

    public static Db2Container container() {
        dataSource();
        return container;
    }

    public static NamedParameterJdbcTemplate jdbc() {
        return new NamedParameterJdbcTemplate(dataSource());
    }

    /** Spring Boot datasource properties pointing at the container. */
    public static Map<String, String> springProperties() {
        Db2Container db2 = container();
        return Map.of("spring.datasource.url", db2.getJdbcUrl(),
                "spring.datasource.username", db2.getUsername(),
                "spring.datasource.password", db2.getPassword());
    }

    /** Inserts one ORDER_EXCEPTION row last seen the given minutes ago. */
    public static void insertException(String orderId, String subsystem, String court, String fips, String section,
            String category, String status, int lastSeenMinutesAgo) {
        var params = new MapSqlParameterSource()
                .addValue("orderId", orderId).addValue("caseItemId", "CI-" + orderId)
                .addValue("subsystem", subsystem).addValue("court", court).addValue("fips", fips)
                .addValue("section", section).addValue("category", category)
                .addValue("errorCode", "E-" + orderId).addValue("message", "Message for " + orderId)
                .addValue("status", status).addValue("ago", lastSeenMinutesAgo);
        jdbc().update("INSERT INTO ORCH_EXC.ORDER_EXCEPTION (ORDER_ID, CASE_ITEM_ID, SUBSYSTEM_CODE,"
                + " COURT_TYPE_CODE, FIPS_CODE, CODE_SECTION, ERROR_CATEGORY, ERROR_CODE, ERROR_MESSAGE, STATUS,"
                + " FIRST_SEEN_TS, LAST_SEEN_TS) VALUES (:orderId, :caseItemId, :subsystem, :court, :fips,"
                + " :section, :category, :errorCode, :message, :status,"
                + " CURRENT TIMESTAMP - CAST(:ago AS INTEGER) MINUTES,"
                + " CURRENT TIMESTAMP - CAST(:ago AS INTEGER) MINUTES)", params);
    }

    /** Inserts the test CASE_ITEM row of an exception inserted with {@link #insertException}. */
    public static void insertCaseItem(String orderId, String status, int lastModifiedMinutesAgo) {
        var params = new MapSqlParameterSource().addValue("orderId", orderId)
                .addValue("caseItemId", "CI-" + orderId).addValue("status", status)
                .addValue("ago", lastModifiedMinutesAgo);
        jdbc().update("INSERT INTO ORD.CASE_ITEM (ORDER_ID, CASE_ITEM_ID, STATUS, LAST_MODIFIED_TS) VALUES"
                + " (:orderId, :caseItemId, :status, CURRENT TIMESTAMP - CAST(:ago AS INTEGER) MINUTES)", params);
    }

    /** Deletes every row of the reporting tables and the test CASE_ITEM table. */
    public static void deleteAll() {
        var jdbc = jdbc().getJdbcTemplate();
        jdbc.update("DELETE FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT");
        jdbc.update("DELETE FROM ORCH_EXC.REPORT_DELIVERY");
        jdbc.update("DELETE FROM ORCH_EXC.REPORT_RUN");
        jdbc.update("DELETE FROM ORCH_EXC.ORDER_EXCEPTION");
        jdbc.update("DELETE FROM ORD.CASE_ITEM");
    }
}
