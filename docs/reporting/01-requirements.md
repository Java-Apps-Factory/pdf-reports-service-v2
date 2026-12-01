# 01 — Requirements: Reporting core + Daily Exception Report

Status: **final, approved for coding** · Owner: Vadivel Murugesan · Date: 2026-11-21

## 1. Purpose
Users need a daily list of orders that failed in downstream subsystems for business reasons and aren't resolved yet. Other code writes those failures into `ORCH_EXC.ORDER_EXCEPTION`. The **exception report** turns that table into one PDF per **Court Type Code + FIPS Code** and delivers each PDF to the **Report App** over IBM MQ. An exception keeps appearing every day until it is resolved.

More report types will follow; their grouping isn't known yet. They will also be PDFs delivered to the Report App over JMS. So everything that isn't specific to exceptions forms a small reusable **reporting core**:
- the run lifecycle;
- delivery, acks and retries;
- the tables and the JMS contract.

The exception report is the core's first and only report. We prepare for more reports, but don't build a framework for them yet.

## 2. Scope

### In scope
- **Reporting core:**
  - run guard and lifecycle per report type;
  - PDF delivery over JMS, acks, retries;
  - same-day reruns and crash recovery;
  - one extension point (`ReportDefinition`).
- **Exception report:**
  - the contract for `ORDER_EXCEPTION` rows (design §4);
  - resolution sync;
  - grouping by Court Type + FIPS;
  - the PDF, with wording per court type.
- DDL for the `ORCH_EXC` schema.

### Out of scope (do not build)
- Any report other than the exception report
- A plug-in registry, generic grouping engine, templates or non-PDF formats
- Writing rows into `ORDER_EXCEPTION`, classifying errors, retrying subsystem calls (other code)
- The orchestration flow, how case item statuses are finalized
- The UI or reprocessors that resolve exceptions
- Producing trigger messages
- The Report App's storage and display

## 3. Functional requirements

### Reporting core

| ID | Requirement | Acceptance criteria |
|---|---|---|
| FR-1 | A message on the trigger queue whose JMS property `jobType` matches a report's job type (the exception report's is `EXCEPTION_REPORT`) starts a run of that report. The body is ignored and may be blank. A `jobType` that matches no report is logged and ignored. | A trigger creates a REPORT_RUN row for that report type and, if it has content, files on the report queue. |
| FR-6 | Each file is sent as a persistent JMS `BytesMessage` (raw PDF bytes) with the properties in design §7: the generic ones plus the report's group attributes. Also `JMSCorrelationID = {reportId}-{runSeq}-{attemptNo}` and `JMSReplyTo` = ack queue. | The Report App receives identical bytes (SHA-256 matches) and every property. |
| FR-7 | A PDF larger than `max-message-bytes` (default 4,000,000) is never sent. It becomes `FAILED_SIZE_EXCEEDED` and is never retried automatically. | Oversized → status `FAILED_SIZE_EXCEEDED`, event `RPT_SIZE_EXCEEDED`, nothing on the queue. |
| FR-8 | Acks on the ack queue carry `ackStatus` (`SUCCESS`/`FAILURE`) and optionally `reason`. They are matched by correlation ID, or failing that by the sent message ID. <br>• `SUCCESS` → `ACKED`, and the stored PDF is cleared. <br>• `FAILURE` → `NACKED`. <br>• Acks for an older run sequence or a final row are recorded on the attempt only. | Each ack path updates exactly the rows described. |
| FR-9 | `jobType = 'REPORT_RETRY'` starts the retry job, which covers all report types: <br>1. `SENT` rows older than `ack-timeout` (default 4h) become `TIMED_OUT`. <br>2. It finds `TIMED_OUT`, `NACKED` and `SEND_FAILED` rows of `COMPLETED` runs. <br>3. It resends each with its stored bytes. <br>4. After `max-attempts` (default 5) a row becomes `FAILED_PERMANENT`. | Resent bytes are identical. Attempt 6 never happens. |
| FR-10 | One run per report type per run date (today in `America/New_York`) unless `allow-same-day-rerun = true`. <br>• A rerun gets `RUN_SEQ + 1`. <br>• It overwrites delivery rows for groups it produces: new bytes, `reportVersion = RUN_SEQ`, attempts 0. <br>• Earlier groups it didn't produce, if not final, become `NOT_REQUIRED` and their PDF is cleared. | Rerun off: a second trigger after completion does nothing. Rerun on: version 2 files are sent and dropped groups become `NOT_REQUIRED`. |
| FR-11 | A run survives a pod crash. The trigger is held in a transacted session until the run ends. <br>• A redelivered trigger (`JMSRedelivered = true`) finding an `IN_PROGRESS` run resumes it. <br>• Any trigger finding a `FAILED` run resumes it. <br>• A resumed run never resends a row already `SENT` or `ACKED` in that run. <br>• Errors before a run row exists (for example DB2 down) roll the trigger back so MQ redelivers it. | Kill a pod mid-run: after redelivery every group is delivered exactly once. |
| FR-12 | The same delivery row is never sent twice at the same time, even when two pods work the same run or retry. | Two concurrent claims → one send. |
| FR-13 | Log the events in design §11 in `key=value` form, always including `reportType`. | Each event appears in its situation. |
| FR-15 | **Extensibility.** A new report type is added by: <br>1. a new package with one `ReportDefinition` implementation and its own query, grouping and PDF builder; <br>2. its configuration; <br>3. its job type in the trigger selector. <br>No change to core classes, delivery classes, tables or the JMS contract. | A test-only second `ReportDefinition` runs end to end, with core and delivery code unchanged. |

### Exception report

| ID | Requirement | Acceptance criteria |
|---|---|---|
| FR-2 | A row is **reportable** when `STATUS = 'OPEN'` and `ERROR_CATEGORY = 'BUSINESS'`, and its case item isn't resolved under the guard in FR-3. | `TECHNICAL`, `RESOLVED` and guard-resolved rows never appear. |
| FR-3 | Before building PDFs (the report's *prepare* step), set `STATUS = 'RESOLVED'` (`RESOLVED_BY = 'SYSTEM:CASE_ITEM'`) on every open exception whose case item meets all three conditions: (a) `CASE_ITEM.STATUS` is in `resolved-case-item-statuses` (default `[COMPLETED]`); (b) `CASE_ITEM.LAST_MODIFIED_TS > LAST_SEEN_TS`; (c) `LAST_SEEN_TS` is older than `settle-window` (15 min). Chunks of `chunk-size` (500), each committed on its own. | Only rows meeting all three are resolved. A failure is logged and the run continues. |
| FR-4 | One PDF per Court Type Code + FIPS Code with at least one reportable row. The group key is `{courtTypeCode}-{fipsCode}`, and the group attributes are `courtTypeCode` and `fipsCode`. | 7 combinations with reportable rows → exactly 7 PDFs. |
| FR-5 | **PDF layout**, A4 landscape, Helvetica. The wording below is the default; FR-14 changes it per court type. <br>• **Header:** title, court type, FIPS, report date, version (only when > 1), total. <br>• **Summary table:** count per code section. <br>• **Code section subsections:** one per section, ordered by `code-section-order`, then the rest alphabetically. Each has a table with Order ID, Case Item ID, Subsystem, Error Code, Message, Correlation ID. <br>• **Table behavior:** the header row repeats on every page; rows are sorted by Order ID, Case Item ID, Subsystem. <br>• **Footer:** "Page X of Y" and generation time. | A generated PDF shows these elements in this order. |
| FR-14 | **Wording per court type.** Structure, data, columns and page setup are identical; only titles and labels differ. Each court type configures only what differs from the defaults: <br>• `G` = "General District Court Exception Report" <br>• `J` = "Juvenile and Domestic Relations District Court Exception Report" <br>• `C` = "Circuit Court Exception Report" <br>An unconfigured court type uses the defaults and logs `RPT_LAYOUT_DEFAULT`. Adding a court type is a configuration change in a release. | G, J and C PDFs show their own titles; an unknown court type shows the default title plus a warning. |

## 4. Non-functional requirements

| ID | Requirement |
|---|---|
| NFR-1 | Java 11, Spring Boot 2.7.18 (`javax.*`), Spring JMS, IBM MQ, DB2 LUW, OpenPDF 1.4.x, Maven. No new frameworks (see `CLAUDE.md`). |
| NFR-2 | Volume (exception report): up to 3 court types × 200 FIPS (600 PDFs) from up to 10,000 open exceptions per run; finishes in minutes. |
| NFR-3 | Runs on several pods at once; correctness comes from unique keys and conditional updates, not locks. |
| NFR-4 | Idempotent: duplicate triggers, acks and redeliveries are harmless. |
| NFR-5 | No database transaction spans a JMS send or a PDF build; every repository call auto-commits. |
| NFR-6 | Report sends never join a listener's JMS transaction. |
| NFR-7 | All timestamps written by this feature come from DB2 `CURRENT TIMESTAMP`. |
| NFR-8 | Text written to DB2 is cut to the column's byte length (UTF-8) without splitting a character. |
| NFR-9 | Don't change the orchestrator's existing Spring auto-configuration. No new beans of type `ConnectionFactory`, `JmsTemplate`, `Executor` or an unqualified `Clock`. |
| NFR-10 | Every tunable value is in `application.yml` under `reporting`, validated at startup. |
| NFR-11 | Unit tests for logic; integration tests (DB2 and MQ containers) for SQL and JMS. |
| NFR-12 | Core and delivery code never depend on a specific report. Dependencies point only from a report package to `core` and `delivery`. |

## 5. Decisions already made (don't revisit)
- Only `BUSINESS` exceptions are reported; `RESOLVED` exceptions drop off the next report.
- Delivery: JMS `BytesMessage`; the Report App stores BLOBs and keeps every day's files.
- Oversized PDFs fail fast; admins raise MAXMSGL (no splitting).
- No purge job for now; PDF bytes are cleared once a delivery is final.
- Alerting is logs only.
- Reusability: prepare, don't build. One interface now; extract anything else only when report #2 needs it.
- Not added on purpose: payload masking, metrics, non-PDF formats.

## 6. Glossary
| Term | Meaning |
|---|---|
| Report type | Identifies a report, e.g. `EXCEPTION`; stored on runs and deliveries, sent as `reportType` |
| Group | One file of a run; identified by `groupKey` (exception report: `{courtTypeCode}-{fipsCode}`, e.g. `C-51059`) |
| Group attributes | Report-specific name/value pairs sent as JMS properties (exception report: `courtTypeCode`, `fipsCode`) |
| reportId | `{reportType}-{runDate}-{groupKey}`, e.g. `EXCEPTION-2026-11-21-C-51059`; the same across reruns and resends |
| runSeq / reportVersion | 1 for the day's first run of a report type, +1 per same-day rerun |
| Attempt | One send of one delivery row |
| Final status | `ACKED`, `FAILED_PERMANENT`, `FAILED_SIZE_EXCEEDED`, `NOT_REQUIRED` |
