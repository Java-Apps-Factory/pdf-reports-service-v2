# 02 — Design: Reporting core + Daily Exception Report

Status: **final, approved for coding**. Requirement IDs refer to `01-requirements.md`.

## 1. Architecture

```
 Other code (out of scope) ──writes──► ORCH_EXC.ORDER_EXCEPTION ◄──reads── ORD.CASE_ITEM
                                                  ▲
                                   exception package (first ReportDefinition)
                                                  ▲ prepare() / produce()
 Trigger queue ──jobType=EXCEPTION_REPORT──► core.ReportTriggerListener ─► core.ReportRunService ─► delivery.ReportSender ─► Report queue ─► Report App
 (transacted)  ──jobType=REPORT_RETRY─────► delivery.RetryTriggerListener ─► DeliveryRetryService ─┘                                           │
 Ack queue ◄──────────────────────────────────────────────────────────────────────────────────────────── ack (JMSReplyTo) ◄──────────────────┘
     └──► delivery.AckListener ─► ReportDeliveryRepository
```

- **Core** (`core`, `delivery`): knows nothing about exceptions, court types or FIPS. It handles report types, runs, groups, files, delivery, acks and retries.
- **Exception report** (`exception`): the first implementation of `ReportDefinition`. It owns its query, sync, grouping, PDF and labels.
- **Adding report #2:** a new package next to `exception`, plus its configuration and job type. Nothing in `core`, `delivery`, the tables or the JMS contract changes (FR-15).
- Nothing here sits in the order-processing path.

## 2. Packages and classes (25 production classes, nothing else)

Base package: `com.acme.orchestration.reporting`.

**Dependency rules (NFR-12):**
- `exception` → `core`, `delivery`, `support`
- `core` → `delivery`, `support`
- `delivery` → `support`
- `config` is the composition root and may reference any package.
- `core` and `delivery` **never** import `exception`.

**Spring annotations:**
- `@Component` on listeners, `ExceptionReport`, `ExceptionGrouper` and `ExceptionReportPdfBuilder`
- `@Service` on `ReportRunService` and `DeliveryRetryService`
- `@Repository` on repositories
- `ReportSender` has no annotation: it's created by `@Bean reportSender` (§13)

Test code may add test-only helpers (container setup, test subclasses, a test `ReportDefinition`).

```
config/
  ReportingProperties         @ConfigurationProperties("reporting"): run, delivery, jms (core settings)
  ReportingConfig             composition root: properties, listener factories, reportingClock, ReportSender bean
support/
  LogEvents                   String constants for log event codes (§11)
  DbText                      static String truncateUtf8(String value, int maxBytes)
core/
  ReportDefinition            THE extension point (interface, §3)
  ReportTriggerListener       @JmsListener generate selector; routes jobType → ReportDefinition
  ReportRunService            run guard (§8.1) + run lifecycle (§8.2); owns a fixed thread pool
  ReportRunRepository         REPORT_RUN
  ReportRun                   value: runId, reportType, runDate, runSeq, status (nested enum IN_PROGRESS|COMPLETED|FAILED)
delivery/
  ReportFile                  value: groupKey, groupAttributes, itemCount, Supplier<byte[]> renderer (lazy PDF)
  DeliveryStatus              enum (§6), boolean isFinal()
  ReportDelivery              value: one REPORT_DELIVERY row, without the BLOB
  DeliveryAttempt             value: attemptId, deliveryId, runSeq, attemptNo, correlationId
  ReportDeliveryRepository    REPORT_DELIVERY + REPORT_DELIVERY_ATTEMPT
  ReportSender                size check → claim → send → record attempt (the ONLY send path)
  AckListener                 @JmsListener ack queue
  RetryTriggerListener        @JmsListener retry selector
  DeliveryRetryService        time-outs, candidates, resend or FAILED_PERMANENT (all report types)
exception/
  ExceptionReport             implements ReportDefinition: reportType EXCEPTION, jobType EXCEPTION_REPORT
  ExceptionReportProperties   @ConfigurationProperties("reporting.exception"): resolution, section order, labels
  OrderExceptionRepository    ORDER_EXCEPTION: resolveChunk, findReportable
  ReportableException         value: one PDF row (9 fields)
  ExceptionGrouper            List<ReportableException> → List<ReportGroup>
  ReportGroup                 value: courtTypeCode, fipsCode, ordered Map<codeSection, List<ReportableException>>
  ExceptionReportPdfBuilder   ReportGroup → byte[] (OpenPDF); nested private static class PageFooter
```

## 3. The extension point

```java
/** A report the reporting core can run and deliver. FR-1, FR-15 */
public interface ReportDefinition {
    /** Stored on runs and deliveries and sent as JMS reportType. Pattern [A-Z0-9_]{1,20}, e.g. "EXCEPTION". */
    String reportType();
    /** Value of the trigger message's jobType property that starts this report, e.g. "EXCEPTION_REPORT". */
    String jobType();
    /** Optional pre-step before producing files (exception report: resolution sync). Returns rows affected, 0 if none. */
    int prepare(LocalDate runDate);
    /** Loads and groups the data; returns one ReportFile per group. PDFs are NOT rendered here (ReportFile is lazy). */
    List<ReportFile> produce(LocalDate runDate, int runSeq);
}
```

`ReportFile` (in `delivery`, since it is "a file to deliver"):
- **`groupKey`:** pattern `[A-Za-z0-9_.-]{1,50}`.
- **`groupAttributes`:** an ordered `Map<String,String>`.
  - Keys must be valid JMS property names (Java identifiers) and must not collide with the generic properties in §7.2.
  - Values must not contain `;` or `=`.
- **`itemCount`:** an `int`.
- **`renderer`:** a `Supplier<byte[]>`.
- **`byte[] render()`:** calls the renderer.
- **Validation:** the constructor validates all of the above and throws `IllegalArgumentException`.
- **`equals`/`hashCode`/`toString`:** use groupKey, groupAttributes and itemCount; never the renderer.

`ReportTriggerListener` collects all `ReportDefinition` beans at startup into `Map<jobType, ReportDefinition>`. A duplicate `jobType` or `reportType` fails startup with `IllegalStateException`.

## 4. ORDER_EXCEPTION contract (written by other code; the exception report only reads it and resolves rows)

| Column / rule | Writer must | Exception report relies on it for |
|---|---|---|
| One row per `ORDER_ID + CASE_ITEM_ID + SUBSYSTEM_CODE` | update the same row on repeat failure; set a resolved row back to `OPEN` | no duplicates in the PDF |
| Final failures only | write after its own retries are exhausted | users see no transient blips |
| `ERROR_CATEGORY` | `BUSINESS` for 4xx business errors (400/409/422), errors inside 200 bodies, MQ reply rejects; else `TECHNICAL` | FR-2 filter |
| `ERROR_MESSAGE` | user-readable text | printed as is |
| `COURT_TYPE_CODE` (`G`, `J`, `C`), `FIPS_CODE`, `CODE_SECTION` | copy from the order | grouping |
| `LAST_SEEN_TS` | DB2 `CURRENT TIMESTAMP` on every occurrence | resolution guard (FR-3) |
| `STATUS` | `OPEN` on insert and reopen | FR-2 |
| `CORRELATION_ID` | trace ID of the failed call, if any | printed for support |

`CASE_ITEM.LAST_MODIFIED_TS` is written by the application in DB2 server local time. That's why the settle window exists.

## 5. DDL (DB2 LUW)

If the repo uses Flyway or Liquibase, add this as a migration following its convention. Otherwise save it as `src/main/resources/db/reporting/V1__orch_exc_schema.sql` for the DBA. Column lengths are placeholders; align `ORDER_ID`, `CASE_ITEM_ID`, court type and FIPS with the order schema.

```sql
-- ===== Exception report data (written by other code) =====
CREATE TABLE ORCH_EXC.ORDER_EXCEPTION (
  EXCEPTION_ID      BIGINT GENERATED ALWAYS AS IDENTITY,
  ORDER_ID          VARCHAR(50)   NOT NULL,
  CASE_ITEM_ID      VARCHAR(50)   NOT NULL,
  SUBSYSTEM_CODE    VARCHAR(30)   NOT NULL,
  COURT_TYPE_CODE   VARCHAR(10)   NOT NULL,
  FIPS_CODE         VARCHAR(10)   NOT NULL,
  CODE_SECTION      VARCHAR(50)   NOT NULL,
  ERROR_CATEGORY    VARCHAR(10)   NOT NULL,
  ERROR_CODE        VARCHAR(50)   NOT NULL,
  ERROR_MESSAGE     VARCHAR(1000) NOT NULL,
  TECH_DETAIL       VARCHAR(4000),
  CORRELATION_ID    VARCHAR(100),
  STATUS            VARCHAR(10)   NOT NULL,
  FIRST_SEEN_TS     TIMESTAMP     NOT NULL,
  LAST_SEEN_TS      TIMESTAMP     NOT NULL,
  OCCURRENCE_COUNT  INTEGER       NOT NULL DEFAULT 1,
  REOPEN_COUNT      INTEGER       NOT NULL DEFAULT 0,
  RESOLVED_TS       TIMESTAMP,
  RESOLVED_BY       VARCHAR(100),
  VERSION           INTEGER       NOT NULL DEFAULT 0,
  CREATED_TS        TIMESTAMP     NOT NULL DEFAULT CURRENT TIMESTAMP,
  UPDATED_TS        TIMESTAMP     NOT NULL DEFAULT CURRENT TIMESTAMP,
  PRIMARY KEY (EXCEPTION_ID),
  CONSTRAINT UK_ORDER_EXC UNIQUE (ORDER_ID, CASE_ITEM_ID, SUBSYSTEM_CODE),
  CONSTRAINT CK_EXC_CAT CHECK (ERROR_CATEGORY IN ('BUSINESS','TECHNICAL')),
  CONSTRAINT CK_EXC_STATUS CHECK (STATUS IN ('OPEN','RESOLVED'))
);
CREATE INDEX ORCH_EXC.IX_EXC_REPORT
  ON ORCH_EXC.ORDER_EXCEPTION (STATUS, ERROR_CATEGORY, COURT_TYPE_CODE, FIPS_CODE, CODE_SECTION);

-- ===== Reporting core (report-type agnostic) =====
CREATE TABLE ORCH_EXC.REPORT_RUN (
  RUN_ID            BIGINT GENERATED ALWAYS AS IDENTITY,
  REPORT_TYPE       VARCHAR(20)   NOT NULL,
  RUN_DATE          DATE          NOT NULL,
  RUN_SEQ           SMALLINT      NOT NULL,
  STATUS            VARCHAR(15)   NOT NULL,     -- IN_PROGRESS | COMPLETED | FAILED
  STARTED_TS        TIMESTAMP     NOT NULL,
  ENDED_TS          TIMESTAMP,
  PREPARED_COUNT    INTEGER,
  FILES_FOUND       INTEGER,
  PDFS_SENT         INTEGER,
  PDFS_FAILED       INTEGER,
  ERROR_TEXT        VARCHAR(2000),
  PRIMARY KEY (RUN_ID),
  CONSTRAINT UK_RUN UNIQUE (REPORT_TYPE, RUN_DATE, RUN_SEQ)  -- the only run concurrency guard
);

CREATE TABLE ORCH_EXC.REPORT_DELIVERY (
  DELIVERY_ID       BIGINT GENERATED ALWAYS AS IDENTITY,
  REPORT_TYPE       VARCHAR(20)   NOT NULL,
  RUN_DATE          DATE          NOT NULL,
  GROUP_KEY         VARCHAR(50)   NOT NULL,
  GROUP_ATTRIBUTES  VARCHAR(500)  NOT NULL,     -- "k1=v1;k2=v2", sent as JMS string properties
  REPORT_ID         VARCHAR(100)  NOT NULL,
  RUN_SEQ           SMALLINT      NOT NULL,
  STATUS            VARCHAR(25)   NOT NULL,
  ITEM_COUNT        INTEGER       NOT NULL,
  PDF_BYTES         INTEGER       NOT NULL,
  PDF_SHA256        CHAR(64)      NOT NULL,
  PDF_CONTENT       BLOB(10M),                  -- NULL once ACKED or NOT_REQUIRED
  ATTEMPT_COUNT     SMALLINT      NOT NULL DEFAULT 0,
  LAST_SENT_TS      TIMESTAMP,
  ACK_TS            TIMESTAMP,
  ACK_REASON        VARCHAR(1000),
  LAST_ERROR        VARCHAR(2000),
  VERSION           INTEGER       NOT NULL DEFAULT 0,
  UPDATED_TS        TIMESTAMP     NOT NULL DEFAULT CURRENT TIMESTAMP,
  PRIMARY KEY (DELIVERY_ID),
  CONSTRAINT UK_DELIVERY UNIQUE (REPORT_TYPE, RUN_DATE, GROUP_KEY)
);
CREATE INDEX ORCH_EXC.IX_DELIVERY_RETRY ON ORCH_EXC.REPORT_DELIVERY (STATUS, LAST_SENT_TS);

CREATE TABLE ORCH_EXC.REPORT_DELIVERY_ATTEMPT (
  ATTEMPT_ID        BIGINT GENERATED ALWAYS AS IDENTITY,
  DELIVERY_ID       BIGINT        NOT NULL REFERENCES ORCH_EXC.REPORT_DELIVERY,
  RUN_SEQ           SMALLINT      NOT NULL,
  ATTEMPT_NO        SMALLINT      NOT NULL,
  CORRELATION_ID    VARCHAR(120)  NOT NULL,
  JMS_MESSAGE_ID    VARCHAR(100),
  SENT_TS           TIMESTAMP     NOT NULL,
  PDF_BYTES         INTEGER       NOT NULL,
  PDF_SHA256        CHAR(64)      NOT NULL,
  OUTCOME           VARCHAR(25)   NOT NULL,     -- SENT | SEND_FAILED | ACKED | NACKED | TIMED_OUT
  ACK_TS            TIMESTAMP,
  ACK_REASON        VARCHAR(1000),
  ERROR_TEXT        VARCHAR(2000),
  PRIMARY KEY (ATTEMPT_ID),
  CONSTRAINT UK_ATTEMPT_CORR UNIQUE (CORRELATION_ID)
);
CREATE INDEX ORCH_EXC.IX_ATTEMPT_MSGID   ON ORCH_EXC.REPORT_DELIVERY_ATTEMPT (JMS_MESSAGE_ID);
CREATE INDEX ORCH_EXC.IX_ATTEMPT_OUTCOME ON ORCH_EXC.REPORT_DELIVERY_ATTEMPT (OUTCOME, SENT_TS);
```

The core tables live in `ORCH_EXC` for now. If report #2 comes from another domain, moving them is a DBA rename; no code change, because table names are SQL constants.

Byte limits used with `DbText.truncateUtf8` (constants in the repository that writes the column):
- 2000: `ERROR_TEXT` (both tables), `LAST_ERROR`
- 1000: `ACK_REASON` (both tables)
- 100: `JMS_MESSAGE_ID`

Performance prerequisites (for the DBA; not code):
- `ORD.CASE_ITEM` must have an index starting with `(ORDER_ID, CASE_ITEM_ID)`.
- Schedule `RUNSTATS` on the `ORCH_EXC` tables.
- BLOBs are logged by default (about 600 × the average PDF size per day); run an occasional `REORG ... LONGLOBDATA`.

## 6. Delivery statuses

| Status | Final? | Entered from | Set by |
|---|---|---|---|
| PENDING | no | new row, or a rerun/resume overwrite | `upsertForRun` |
| SENT | no | PENDING, TIMED_OUT, NACKED, SEND_FAILED | `claim` |
| ACKED | **yes** | SENT, TIMED_OUT, NACKED, SEND_FAILED (success ack, current runSeq) | `markAcked` (clears PDF) |
| NACKED | no | SENT, TIMED_OUT (failure ack, current runSeq) | `markNacked` |
| TIMED_OUT | no | SENT older than ack-timeout | `markTimedOut` |
| SEND_FAILED | no | SENT when the JMS send threw | `markSendFailed` |
| FAILED_SIZE_EXCEEDED | **yes** | PENDING when the PDF is too large | `markSizeExceeded` |
| FAILED_PERMANENT | **yes** | TIMED_OUT, NACKED, SEND_FAILED at max-attempts | `markFailedPermanent` |
| NOT_REQUIRED | **yes** | any non-final status from an older runSeq not produced by a rerun | `markNotRequired` (clears PDF) |

A rerun producing the group again resets even a final row to PENDING (`RUN_SEQ < :runSeq` in `upsertForRun`). That's the only way out of a final status. Attempt outcomes use `DeliveryStatus` values, stored with `.name()`.

## 7. JMS contract

### 7.1 Trigger messages (produced by others)
- Queue `ORCH.RPT.TRIGGER`; property `jobType` = a report's job type (today only `EXCEPTION_REPORT`) or `REPORT_RETRY`; body ignored.
- The generate selector lists the report job types: `jobType IN ('EXCEPTION_REPORT')`. Adding a report adds its job type here.
- MQ admin sets a backout threshold (BOTHRESH) and backout queue (BOQNAME) on the trigger queue.

### 7.2 Report message (core → Report App)
- Queue `ORCH.RPT.REPORT.OUT`. `BytesMessage` with the raw PDF bytes, `DeliveryMode.PERSISTENT`.
- `JMSCorrelationID = {reportId}-{runSeq}-{attemptNo}`; `JMSReplyTo` = `ORCH.RPT.REPORT.ACK`.
- The queue must be JMS-enabled (MQRFH2): **not** `TARGCLIENT(MQ)`.

Generic properties (every report type):

| Property | Type | Example |
|---|---|---|
| `reportType` | String | `EXCEPTION` |
| `reportId` | String | `EXCEPTION-2026-11-21-C-51059` |
| `reportVersion` | int | `1` (= runSeq; higher replaces lower for the same reportId) |
| `reportDate` | String | `2026-11-21` |
| `groupKey` | String | `C-51059` |
| `itemCount` | int | `42` |
| `attemptNo` | int | `1` |
| `sha256` | String | 64 lowercase hex characters |
| `contentType` | String | `application/pdf` |
| `schemaVersion` | String | `1.0` |

Plus one String property per group attribute. The exception report sends `courtTypeCode` (`G`, `J` or `C`) and `fipsCode`.

### 7.3 Ack message (Report App → core)
- Queue `ORCH.RPT.REPORT.ACK`. `JMSCorrelationID` is copied from the report message; an MQ-style reply (`CorrelId = our MsgId`) is also accepted.
- Properties: `ackStatus` = `SUCCESS` | `FAILURE`; `reason` (optional String). Body ignored.

## 8. Flows

### 8.1 Trigger routing and run guard
`ReportTriggerListener.onTrigger(msg)`:
1. Read `jobType` and look up its `ReportDefinition`.
2. If none matches, log `RPT_TRIGGER_IGNORED reason=unknownJobType` and return.
3. Otherwise call `ReportRunService.run(definition, msg.getJMSRedelivered())`.

The listener has no try/catch.

`run(def, redelivered)`: `today = LocalDate.now(reportingClock)`; `latest = findLatest(def.reportType(), today)`.

| latest | redelivered | allow-same-day-rerun | Action |
|---|---|---|---|
| none | any | any | `insertInProgress(type, today, 1)`; false → log TRIGGER_IGNORED, return |
| IN_PROGRESS | true | any | resume latest |
| IN_PROGRESS | false | any | log TRIGGER_IGNORED, return |
| COMPLETED | any | false | log TRIGGER_IGNORED, return |
| COMPLETED | any | true | `insertInProgress(type, today, seq+1)`; false → log TRIGGER_IGNORED, return |
| FAILED | any | any | `reopen(runId)`, resume latest |

**Exceptions.**
- **Before a run row is secured** (`findLatest`, `insertInProgress`, `reopen`), exceptions **propagate**: the transacted trigger rolls back and MQ redelivers it, up to the backout threshold.
- **Once a run row is IN_PROGRESS,** `run()` catches `Exception` (§8.2 step 7) and returns normally, so the trigger commits.

### 8.2 Run lifecycle (`ReportRunService`, generic)
1. **Prepare:** `prepared = def.prepare(today)`. On exception: log `RPT_PREPARE_FAILED`, set `prepared = 0`, continue.
2. **Produce:** `files = def.produce(today, runSeq)`. This step loads and groups the data; no PDF is rendered yet.
3. For each file, submit a task to the service's pool (`run.parallelism` threads):
   1. `pdf = file.render()`; `sha = sha256Hex(pdf)`; `reportId = type + "-" + today + "-" + file.groupKey()`.
   2. `delivery = upsertForRun(type, today, runSeq, reportId, file, pdf, sha)`. If empty, skip (already sent in this run).
   3. `outcome = reportSender.claimAndSend(delivery, pdf)`. Count `SENT` as sent; `SIZE_EXCEEDED` and `SEND_FAILED` as failed.
   4. On any exception in the task: log `RPT_PDF_FAILED` with the reportId, count as failed.
4. Wait for all tasks (`CompletableFuture.allOf(...).join()`).
5. `markNotRequired(type, today, runSeq)`.
6. `complete(runId, prepared, files.size(), sent, failed)`; log `RPT_RUN_COMPLETED` with counts and timings (§11).
7. Any unexpected exception in steps 2–6: `fail(runId, text)`, log `RPT_RUN_FAILED`, return normally.

### 8.3 Send (`ReportSender.claimAndSend(delivery, pdf)`)
1. `pdf.length > max-message-bytes` → `markSizeExceeded`, log `RPT_SIZE_EXCEEDED`, return `SIZE_EXCEEDED`.
2. `claim(id, version)` false → log `RPT_SEND_SKIPPED`, return `SKIPPED`.
3. `attemptNo = attemptCount + 1`; `correlationId = reportId + "-" + runSeq + "-" + attemptNo`.
4. Send the `BytesMessage` (§7.2): the generic properties plus each entry of `delivery.groupAttributes()`. Read `getJMSMessageID()` after `send` returns.
5. `insertAttempt(delivery, attemptNo, correlationId, jmsMessageId, DeliveryStatus.SENT, null)`; return `SENT`.
6. `JmsException` → `markSendFailed`, then `insertAttempt(delivery, attemptNo, correlationId, null, DeliveryStatus.SEND_FAILED, error)`, log `RPT_SEND_FAILED`, return `SEND_FAILED`.

### 8.4 Retry (`DeliveryRetryService.run`, all report types)
1. `markTimedOut(ackTimeoutMinutes)`.
2. For each `findRetryCandidates()` row:
   - `attemptCount >= max-attempts` → `markFailedPermanent(id, version)`, log `RPT_DELIVERY_FAILED_PERMANENT`.
   - Otherwise `claimAndSend(row, loadPdf(id))`.
3. An exception on one row: log `RPT_SEND_FAILED` with the deliveryId and continue.

### 8.5 Ack (`AckListener.onAck`)
1. Read `JMSCorrelationID`, `ackStatus`, `reason`.
2. `findAttemptByCorrelationId(corr)`, else `findAttemptByMessageId(corr)`. None → log `RPT_ACK_UNKNOWN`, return.
3. `recordAck(attemptId, success, reason)`.
4. `SUCCESS` → `markAcked(deliveryId, attempt.runSeq, reason)`; `FAILURE` → `markNacked(...)`. A false return → log `RPT_ACK_STALE`.

### 8.6 Exception report (`ExceptionReport implements ReportDefinition`)
- **Identity:** `reportType()` = `"EXCEPTION"`, `jobType()` = `"EXCEPTION_REPORT"`, both constants.
- **`prepare(runDate)`:** loop `OrderExceptionRepository.resolveChunk(...)` until it returns 0, and return the total.
- **`produce(runDate, runSeq)`:**
  1. `rows = findReportable(...)`; `groups = ExceptionGrouper.group(rows)`.
  2. Map each group to a `ReportFile`:
     - `groupKey = courtTypeCode + "-" + fipsCode`;
     - attributes `courtTypeCode`, `fipsCode`;
     - `itemCount = group.exceptionCount()`;
     - renderer `() -> pdfBuilder.build(group, runDate, runSeq)`.

## 9. SQL (exact; named parameters)

```sql
-- ===== core: ReportRunRepository =====
-- findLatest
SELECT RUN_ID, REPORT_TYPE, RUN_DATE, RUN_SEQ, STATUS FROM ORCH_EXC.REPORT_RUN
WHERE REPORT_TYPE = :reportType AND RUN_DATE = :runDate ORDER BY RUN_SEQ DESC FETCH FIRST 1 ROW ONLY
-- insertInProgress  (false on DuplicateKeyException)
INSERT INTO ORCH_EXC.REPORT_RUN (REPORT_TYPE, RUN_DATE, RUN_SEQ, STATUS, STARTED_TS)
VALUES (:reportType, :runDate, :runSeq, 'IN_PROGRESS', CURRENT TIMESTAMP)
-- reopen
UPDATE ORCH_EXC.REPORT_RUN SET STATUS = 'IN_PROGRESS', ENDED_TS = NULL, ERROR_TEXT = NULL
WHERE RUN_ID = :runId AND STATUS = 'FAILED'
-- complete
UPDATE ORCH_EXC.REPORT_RUN SET STATUS = 'COMPLETED', ENDED_TS = CURRENT TIMESTAMP,
       PREPARED_COUNT = :prepared, FILES_FOUND = :files, PDFS_SENT = :sent, PDFS_FAILED = :failed
WHERE RUN_ID = :runId
-- fail
UPDATE ORCH_EXC.REPORT_RUN SET STATUS = 'FAILED', ENDED_TS = CURRENT TIMESTAMP, ERROR_TEXT = :errorText
WHERE RUN_ID = :runId

-- ===== exception: OrderExceptionRepository =====
-- resolveChunk  (case-item table and chunk size come from validated properties, inlined once at construction)
UPDATE ORCH_EXC.ORDER_EXCEPTION
SET    STATUS = 'RESOLVED', RESOLVED_TS = CURRENT TIMESTAMP, RESOLVED_BY = 'SYSTEM:CASE_ITEM',
       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  STATUS = 'OPEN'
  AND  EXCEPTION_ID IN (
         SELECT e.EXCEPTION_ID FROM ORCH_EXC.ORDER_EXCEPTION e
         WHERE  e.STATUS = 'OPEN'
           AND  e.LAST_SEEN_TS < CURRENT TIMESTAMP - CAST(:settleMinutes AS INTEGER) MINUTES
           AND  EXISTS (SELECT 1 FROM <caseItemTable> ci
                        WHERE ci.ORDER_ID = e.ORDER_ID AND ci.CASE_ITEM_ID = e.CASE_ITEM_ID
                          AND ci.STATUS IN (:resolvedStatuses)
                          AND ci.LAST_MODIFIED_TS > e.LAST_SEEN_TS)
         FETCH FIRST <chunkSize> ROWS ONLY)
-- findReportable
SELECT e.COURT_TYPE_CODE, e.FIPS_CODE, e.CODE_SECTION, e.ORDER_ID, e.CASE_ITEM_ID,
       e.SUBSYSTEM_CODE, e.ERROR_CODE, e.ERROR_MESSAGE, e.CORRELATION_ID
FROM   ORCH_EXC.ORDER_EXCEPTION e
WHERE  e.STATUS = 'OPEN' AND e.ERROR_CATEGORY = 'BUSINESS'
  AND  NOT EXISTS (SELECT 1 FROM <caseItemTable> ci
                   WHERE ci.ORDER_ID = e.ORDER_ID AND ci.CASE_ITEM_ID = e.CASE_ITEM_ID
                     AND ci.STATUS IN (:resolvedStatuses)
                     AND ci.LAST_MODIFIED_TS > e.LAST_SEEN_TS)
ORDER BY e.COURT_TYPE_CODE, e.FIPS_CODE, e.CODE_SECTION, e.ORDER_ID, e.CASE_ITEM_ID, e.SUBSYSTEM_CODE

-- ===== delivery: ReportDeliveryRepository =====
-- upsertForRun step 1 (0 rows → step 2)
UPDATE ORCH_EXC.REPORT_DELIVERY
SET    GROUP_ATTRIBUTES = :attrs, REPORT_ID = :reportId, RUN_SEQ = :runSeq, STATUS = 'PENDING',
       ITEM_COUNT = :itemCount, PDF_BYTES = :bytes, PDF_SHA256 = :sha, PDF_CONTENT = :pdf, ATTEMPT_COUNT = 0,
       LAST_SENT_TS = NULL, ACK_TS = NULL, ACK_REASON = NULL, LAST_ERROR = NULL,
       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  REPORT_TYPE = :reportType AND RUN_DATE = :runDate AND GROUP_KEY = :groupKey
  AND  (RUN_SEQ < :runSeq OR STATUS IN ('PENDING','FAILED_SIZE_EXCEEDED'))
-- step 2: INSERT the row as PENDING; DuplicateKeyException → Optional.empty()
-- step 3: SELECT all columns except PDF_CONTENT by (REPORT_TYPE, RUN_DATE, GROUP_KEY) → Optional.of(row)

-- claim
UPDATE ORCH_EXC.REPORT_DELIVERY
SET    STATUS = 'SENT', ATTEMPT_COUNT = ATTEMPT_COUNT + 1, LAST_SENT_TS = CURRENT TIMESTAMP,
       LAST_ERROR = NULL, VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  DELIVERY_ID = :id AND VERSION = :version
  AND  STATUS IN ('PENDING','TIMED_OUT','NACKED','SEND_FAILED')
-- loadPdf
SELECT PDF_CONTENT FROM ORCH_EXC.REPORT_DELIVERY WHERE DELIVERY_ID = :id
-- markSizeExceeded
UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = 'FAILED_SIZE_EXCEEDED', LAST_ERROR = :error,
       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  DELIVERY_ID = :id AND STATUS = 'PENDING'
-- markSendFailed
UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = 'SEND_FAILED', LAST_ERROR = :error,
       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  DELIVERY_ID = :id AND STATUS = 'SENT'
-- insertAttempt
INSERT INTO ORCH_EXC.REPORT_DELIVERY_ATTEMPT (DELIVERY_ID, RUN_SEQ, ATTEMPT_NO, CORRELATION_ID,
       JMS_MESSAGE_ID, SENT_TS, PDF_BYTES, PDF_SHA256, OUTCOME, ERROR_TEXT)
VALUES (:deliveryId, :runSeq, :attemptNo, :correlationId, :jmsMessageId, CURRENT TIMESTAMP,
        :bytes, :sha, :outcome, :errorText)
-- findAttemptByCorrelationId / findAttemptByMessageId
SELECT ATTEMPT_ID, DELIVERY_ID, RUN_SEQ, ATTEMPT_NO, CORRELATION_ID
FROM ORCH_EXC.REPORT_DELIVERY_ATTEMPT WHERE CORRELATION_ID = :id        -- or: WHERE JMS_MESSAGE_ID = :id
-- recordAck
UPDATE ORCH_EXC.REPORT_DELIVERY_ATTEMPT
SET OUTCOME = :outcome, ACK_TS = CURRENT TIMESTAMP, ACK_REASON = :reason   -- outcome ACKED | NACKED
WHERE ATTEMPT_ID = :attemptId
-- markAcked  (final statuses stay final)
UPDATE ORCH_EXC.REPORT_DELIVERY
SET    STATUS = 'ACKED', ACK_TS = CURRENT TIMESTAMP, ACK_REASON = :reason, PDF_CONTENT = NULL,
       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  DELIVERY_ID = :id AND RUN_SEQ = :runSeq
  AND  STATUS IN ('SENT','TIMED_OUT','NACKED','SEND_FAILED')
-- markNacked
UPDATE ORCH_EXC.REPORT_DELIVERY
SET    STATUS = 'NACKED', ACK_TS = CURRENT TIMESTAMP, ACK_REASON = :reason,
       VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  DELIVERY_ID = :id AND RUN_SEQ = :runSeq AND STATUS IN ('SENT','TIMED_OUT')
-- markTimedOut  (two statements, same cutoff)
UPDATE ORCH_EXC.REPORT_DELIVERY
SET    STATUS = 'TIMED_OUT', VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  STATUS = 'SENT' AND LAST_SENT_TS < CURRENT TIMESTAMP - CAST(:minutes AS INTEGER) MINUTES;
UPDATE ORCH_EXC.REPORT_DELIVERY_ATTEMPT SET OUTCOME = 'TIMED_OUT'
WHERE  OUTCOME = 'SENT' AND SENT_TS < CURRENT TIMESTAMP - CAST(:minutes AS INTEGER) MINUTES
-- findRetryCandidates  (never select PDF_CONTENT here)
SELECT d.DELIVERY_ID, d.REPORT_TYPE, d.RUN_DATE, d.GROUP_KEY, d.GROUP_ATTRIBUTES, d.REPORT_ID, d.RUN_SEQ,
       d.STATUS, d.ITEM_COUNT, d.PDF_BYTES, d.PDF_SHA256, d.ATTEMPT_COUNT, d.VERSION
FROM   ORCH_EXC.REPORT_DELIVERY d
JOIN   ORCH_EXC.REPORT_RUN r
       ON r.REPORT_TYPE = d.REPORT_TYPE AND r.RUN_DATE = d.RUN_DATE AND r.RUN_SEQ = d.RUN_SEQ
WHERE  d.STATUS IN ('TIMED_OUT','NACKED','SEND_FAILED') AND r.STATUS = 'COMPLETED'
ORDER BY d.DELIVERY_ID
-- markFailedPermanent
UPDATE ORCH_EXC.REPORT_DELIVERY SET STATUS = 'FAILED_PERMANENT', VERSION = VERSION + 1,
       UPDATED_TS = CURRENT TIMESTAMP
WHERE  DELIVERY_ID = :id AND VERSION = :version
-- markNotRequired
UPDATE ORCH_EXC.REPORT_DELIVERY
SET    STATUS = 'NOT_REQUIRED', PDF_CONTENT = NULL, VERSION = VERSION + 1, UPDATED_TS = CURRENT TIMESTAMP
WHERE  REPORT_TYPE = :reportType AND RUN_DATE = :runDate AND RUN_SEQ < :runSeq
  AND  STATUS NOT IN ('ACKED','FAILED_PERMANENT','FAILED_SIZE_EXCEEDED','NOT_REQUIRED')
```

### 9.1 Signatures
```java
// core
Optional<ReportRun> ReportRunRepository.findLatest(String reportType, LocalDate runDate)
boolean ReportRunRepository.insertInProgress(String reportType, LocalDate runDate, int runSeq)
void    ReportRunRepository.reopen(long runId)
void    ReportRunRepository.complete(long runId, int prepared, int files, int sent, int failed)
void    ReportRunRepository.fail(long runId, String errorText)
void    ReportRunService.run(ReportDefinition definition, boolean redelivered)

// delivery
Optional<ReportDelivery> ReportDeliveryRepository.upsertForRun(String reportType, LocalDate runDate, int runSeq,
        String reportId, ReportFile file, byte[] pdf, String sha256)
boolean ReportDeliveryRepository.claim(long deliveryId, int version)
byte[]  ReportDeliveryRepository.loadPdf(long deliveryId)
void    ReportDeliveryRepository.markSizeExceeded(long deliveryId, String error)
void    ReportDeliveryRepository.markSendFailed(long deliveryId, String error)
void    ReportDeliveryRepository.insertAttempt(ReportDelivery delivery, int attemptNo, String correlationId,
        String jmsMessageId, DeliveryStatus outcome, String errorText)
Optional<DeliveryAttempt> ReportDeliveryRepository.findAttemptByCorrelationId(String correlationId)
Optional<DeliveryAttempt> ReportDeliveryRepository.findAttemptByMessageId(String jmsMessageId)
void    ReportDeliveryRepository.recordAck(long attemptId, boolean success, String reason)
boolean ReportDeliveryRepository.markAcked(long deliveryId, int runSeq, String reason)
boolean ReportDeliveryRepository.markNacked(long deliveryId, int runSeq, String reason)
int     ReportDeliveryRepository.markTimedOut(int ackTimeoutMinutes)
List<ReportDelivery> ReportDeliveryRepository.findRetryCandidates()
boolean ReportDeliveryRepository.markFailedPermanent(long deliveryId, int version)
int     ReportDeliveryRepository.markNotRequired(String reportType, LocalDate runDate, int runSeq)
ReportSender.Outcome ReportSender.claimAndSend(ReportDelivery delivery, byte[] pdf) // SENT|SKIPPED|SIZE_EXCEEDED|SEND_FAILED

// exception
int  OrderExceptionRepository.resolveChunk(List<String> resolvedStatuses, int settleMinutes)
List<ReportableException> OrderExceptionRepository.findReportable(List<String> resolvedStatuses)
List<ReportGroup> ExceptionGrouper.group(List<ReportableException> rows)
byte[] ExceptionReportPdfBuilder.build(ReportGroup group, LocalDate reportDate, int runSeq)
```

**JDBC notes:**
- Bind the BLOB as `new SqlParameterValue(Types.BLOB, bytes)`; read it with `rs.getBytes`.
- Bind `LocalDate` with `java.sql.Date.valueOf(...)`.
- `:resolvedStatuses` is a `List<String>`.
- `GROUP_ATTRIBUTES` is encoded and decoded as `k1=v1;k2=v2` by two private static methods in `ReportDeliveryRepository`, keeping order. `ReportFile` has already validated keys and values.
- `resolveChunk` relies on DB2 LUW accepting `FETCH FIRST n ROWS ONLY` inside the `IN (...)` subquery. Phase 2 proves it. If it fails, stop and report.
- `upsertForRun` (UPDATE/INSERT/SELECT) and `markTimedOut` (2 UPDATEs) are the only multi-statement methods. Each statement auto-commits; the conditional `WHERE` clauses keep them correct.

## 10. Exception report PDF (OpenPDF 1.4.x)

All court types share structure, data, column order and page setup; only the **wording** differs. Every printed text comes from `ExceptionReportProperties.labelsFor(courtTypeCode)` (§12). Text in quotes below is the default label.

- **Labels lookup:**
  - A court type listed under `court-types` (G, J, C) uses its own labels, and falls back to `default-labels` for any label it leaves out.
  - A court type that isn't listed uses the defaults, and the builder logs `RPT_LAYOUT_DEFAULT` (WARN, `courtTypeCode`).
- `new Document(PageSize.A4.rotate(), 36, 36, 54, 54)`; a `PdfWriter` writing to a `ByteArrayOutputStream`. Fonts are `private static final` constants (`FontFactory.HELVETICA`): 12 bold (title), 9 (body), 8 (table cells), 7 (correlation ID column).
- **Header block:** `title`; "`court-type`: X   `fips`: Y   `report-date`: yyyy-MM-dd"; "`version`: N" only when runSeq > 1; "`total`: n".
- **Summary table:** 2 columns (`summary-section`, `summary-count`), one row per section in section order.
- **Per section:** heading from `section-heading` ("Code section: {code} ({count})"), then a `PdfPTable` with 6 columns, relative widths `14,14,12,12,34,14`:
  - headers `order-id` | `case-item-id` | `subsystem` | `error-code` | `message` | `correlation-id` (the order is fixed, only the wording changes);
  - `setHeaderRows(1)`, `setSplitLate(false)`, `setWidthPercentage(100)`;
  - **large-table mode:** `table.setComplete(false)` before adding rows, `document.add(table)` every 500 rows, then `setComplete(true)` and a last `document.add(table)`.
- **Footer:** `page` ("Page {page} of {pages}") plus "`generated` <yyyy-MM-dd HH:mm z>", via the nested `PageFooter extends PdfPageEventHelper` with a `PdfTemplate` filled in `onCloseDocument`.
- **Placeholders** `{code}`, `{count}`, `{page}`, `{pages}` are filled with plain `String.replace`, not `MessageFormat`.
- **Metadata:** title and subject = reportId. Close the `Document` in `finally`.
- **Thread safety:** the builder is stateless (new `Document` per call). It takes `ExceptionReportProperties` and `reportingClock` (qualified, only for the "Generated" time).

## 11. Log events (`support.LogEvents`)

| Constant | Level | When |
|---|---|---|
| `RPT_TRIGGER_IGNORED` | INFO | unknown jobType, run in progress, lost the insert race, or day complete |
| `RPT_PREPARE_FAILED` | ERROR | a report's prepare step failed; run continued |
| `RPT_RUN_COMPLETED` | INFO | run finished (counts and timings) |
| `RPT_RUN_FAILED` | ERROR | run failed before finishing |
| `RPT_PDF_FAILED` | ERROR | rendering or processing one file failed |
| `RPT_SEND_SKIPPED` | INFO | claim lost to another pod or an ack |
| `RPT_SEND_FAILED` | ERROR | JMS send threw, or a retry row failed |
| `RPT_SIZE_EXCEEDED` | ERROR | PDF over max-message-bytes (size and limit included) |
| `RPT_ACK_UNKNOWN` | WARN | ack matched no attempt |
| `RPT_ACK_STALE` | INFO | ack for an older runSeq or a final row |
| `RPT_DELIVERY_FAILED_PERMANENT` | ERROR | max attempts reached |
| `RPT_LAYOUT_DEFAULT` | WARN | exception report: a court type has no labels configured |

Format: `log.info("event={} reportType={} reportId={} runDate={} runSeq={} ...", LogEvents.X, ...)`. Include `correlationId` and `deliveryId` where known.

`RPT_RUN_COMPLETED` adds these timing fields, measured with `System.nanoTime()` and logged in milliseconds:
- `durationMs`, `prepareMs`, `produceMs`
- `prepared`, `files`, `sent`, `failed`
- `maxPdfBytes`, `totalPdfBytes`

There are no per-file timing lines.

## 12. Configuration

```yaml
reporting:
  run:
    allow-same-day-rerun: false
    zone: America/New_York
    parallelism: 4
  delivery:
    max-message-bytes: 4000000
    ack-timeout: 4h
    max-attempts: 5
  jms:
    trigger-queue: ORCH.RPT.TRIGGER
    generate-selector: "jobType IN ('EXCEPTION_REPORT')"   # add each new report's jobType here
    retry-selector: "jobType = 'REPORT_RETRY'"
    report-queue: ORCH.RPT.REPORT.OUT
    ack-queue: ORCH.RPT.REPORT.ACK
  exception:
    resolution:
      case-item-table: ORD.CASE_ITEM
      resolved-case-item-statuses: [COMPLETED]
      settle-window: 15m
      chunk-size: 500
    code-section-order: []                 # unlisted sections go last, alphabetically
    labels:
      default-labels:                       # every key required
        title: "Exception Report"
        court-type: "Court Type"
        fips: "FIPS"
        report-date: "Report date"
        version: "Version"
        total: "Open exceptions"
        summary-section: "Code section"
        summary-count: "Exceptions"
        section-heading: "Code section: {code} ({count})"
        order-id: "Order ID"
        case-item-id: "Case Item ID"
        subsystem: "Subsystem"
        error-code: "Error Code"
        message: "Message"
        correlation-id: "Correlation ID"
        page: "Page {page} of {pages}"
        generated: "Generated"
      court-types:                          # key = COURT_TYPE_CODE exactly; only labels that differ
        "[G]":
          title: "General District Court Exception Report"
        "[J]":
          title: "Juvenile and Domestic Relations District Court Exception Report"
        "[C]":
          title: "Circuit Court Exception Report"
```

**Properties classes.** Both are immutable (`@ConstructorBinding`, final fields, `@Validated`), and `ReportingConfig` enables both with `@EnableConfigurationProperties`.
- **`ReportingProperties`** (core) has nested `Run`, `Delivery`, `Jms`.
- **`ExceptionReportProperties`** has nested `Resolution` and `Labels`, plus the `code-section-order` list and the court-type label map.
  - The merged labels per listed court type are built **once**, in the constructor: null fields are taken from the defaults.
  - `Labels labelsFor(String courtTypeCode)` returns those, or the defaults for an unlisted court type.
  - `boolean hasLabels(String courtTypeCode)` tells the builder whether to log `RPT_LAYOUT_DEFAULT`.

**Validation:**
- `@NotEmpty` on resolved statuses and queue names.
- `@Min(1)` on chunk-size, parallelism, max-attempts, max-message-bytes.
- `@NotNull` on durations and zone.
- `@Pattern("[A-Z0-9_]+\\.[A-Z0-9_]+")` on `case-item-table`.
- `@NotBlank` on every default label (`@Valid` on the nested objects).

Map keys are written `"[G]"` so Spring Boot keeps court type codes exactly as written. Adding a court type is a configuration change in a release.

## 13. Spring wiring (`ReportingConfig`)

| Bean name | Type | Settings |
|---|---|---|
| `reportTriggerContainerFactory` | `DefaultJmsListenerContainerFactory` | existing app `ConnectionFactory`; `setSessionTransacted(true)`; concurrency `"1"` |
| `reportingAutoAckContainerFactory` | `DefaultJmsListenerContainerFactory` | existing `ConnectionFactory`; `setSessionTransacted(false)`; `Session.AUTO_ACKNOWLEDGE`; concurrency `"1"` |
| `reportingClock` | `Clock` | `Clock.system(ZoneId.of(run.zone))`; inject with `@Qualifier("reportingClock")` |
| `reportSender` | `ReportSender` | built in the `@Bean` method with its own sender `JmsTemplate` (below) |

**Sender connection (NFR-6, NFR-9).** Inside the `reportSender` bean method:
1. Create a **second** MQ connection factory from the same MQ settings. Prefer the starter's `MQConnectionFactoryFactory` with the injected `MQConfigurationProperties`; verify that API in the 2.7.18 jar first.
2. Wrap it in `CachingConnectionFactory` with `sessionCacheSize = run.parallelism`.
3. Create `new JmsTemplate(cachingCf)` with explicit QoS, persistent delivery, not transacted.
4. Keep the `CachingConnectionFactory` in a private field and call `destroy()` from a `@PreDestroy` method.

Never expose it, or the `JmsTemplate`, as beans:
- A second `ConnectionFactory` bean switches off Boot's JMS auto-configuration or causes `NoUniqueBeanDefinitionException`.
- A `JmsTemplate` bean replaces Boot's auto-configured one.
- Using the listener's factory would make sends join the trigger listener's transaction.

**Thread pool.** `ReportRunService` creates `Executors.newFixedThreadPool(parallelism, named "rpt-run-N")` in its constructor. Its `@PreDestroy` calls `shutdown()`, then `awaitTermination(30s)`, then `shutdownNow()`. Don't register an `Executor` bean.

**Existing ConnectionFactory.** If the app has more than one `ConnectionFactory` bean, use the one the orchestrator's listeners already use (by qualifier); ask if unclear.

**Listener annotations:**
```java
@JmsListener(destination = "${reporting.jms.trigger-queue}", selector = "${reporting.jms.generate-selector}",
             containerFactory = "reportTriggerContainerFactory")              // ReportTriggerListener
@JmsListener(destination = "${reporting.jms.trigger-queue}", selector = "${reporting.jms.retry-selector}",
             containerFactory = "reportingAutoAckContainerFactory")           // RetryTriggerListener
@JmsListener(destination = "${reporting.jms.ack-queue}",
             containerFactory = "reportingAutoAckContainerFactory")           // AckListener
```

## 14. Adding report #2 (what FR-15 means in practice)
1. Create a package `com.acme.orchestration.reporting.<name>` with:
   - a class implementing `ReportDefinition` (unique `reportType` and `jobType`);
   - its own repository, grouping and PDF builder;
   - optionally its own properties class under `reporting.<name>`, enabled in `ReportingConfig`.
2. Add its `jobType` to `reporting.jms.generate-selector`.
3. Agree its group attributes (JMS properties) with the Report App team.
4. **Nothing else changes:** no core or delivery code, no tables, no generic JMS properties.

Only when report #2 exists, and only if it duplicates code, extract the shared part (for example a PDF table helper) into `core`. Not before.

## 15. Edge cases

| # | Case | Handling |
|---|---|---|
| L1 | Sends inside the transacted trigger listener would join its transaction | Sender uses its own connection factory (§13) |
| L2 | Trigger redelivered while the first pod is still alive | Every send goes through `claim`; a row is sent once |
| L3 | Resume could overwrite a row already sent in this run | `upsertForRun` touches only older-runSeq or PENDING/FAILED_SIZE_EXCEEDED rows |
| L4 | Multi-byte text overflows a `VARCHAR(n)` (bytes) | `DbText.truncateUtf8` |
| L5 | Bulk UPDATE escalates to a table lock and blocks the exception writer | Sync in chunks of 500, each auto-committed |
| L11 | Clock drift between app and DB | Our timestamps are all DB2 `CURRENT TIMESTAMP` |
| L12 | Report App replies MQ style (CorrelId = MsgId) | Fallback lookup by `JMS_MESSAGE_ID` |
| — | Exception written before the case item's failed status commits | `LAST_MODIFIED_TS > LAST_SEEN_TS` guard plus settle window |
| — | Two trigger messages at once | `UK_RUN` unique key: one insert wins, the other is ignored |
| — | Pod dies mid-run | MQ redelivers the trigger; `JMSRedelivered = true` → resume |
| — | DB2 down when the trigger arrives | The exception propagates, the trigger rolls back and is redelivered, up to the backout threshold |
| — | Trigger with an unknown jobType that still matches the selector | Logged `RPT_TRIGGER_IGNORED`, consumed |
| — | Two report types run the same day | Separate REPORT_RUN rows (report type is in the key); separate delivery rows |
| — | Group dropped by a same-day rerun | `NOT_REQUIRED`, PDF cleared |
| — | Exception inside an auto-ack listener | The message is lost: an ack is covered by the 4h timeout, a retry trigger by the next trigger |
