# 03 — Implementation Plan for Claude Code

Read `CLAUDE.md` first. Then work one phase per session, in order. Each phase is sized to be finished, tested and reviewed on its own.

## How to drive Claude Code with this plan

1. Put the files in the repo: `CLAUDE.md` at the root (or merged into the existing one) and the three specs under `docs/reporting/`. Fill the `{{...}}` placeholders listed in `CLAUDE.md`.
2. For each phase, start a fresh session (`/clear`), switch to **plan mode** (Shift+Tab), and paste the phase's **Prompt**.
3. Review Claude's plan against the phase's **Files** and **Done when**. Approve, let it code, and check that it ran the listed commands.
4. Review the diff. Commit with the phase's commit message. Then go to the next phase.
5. If Claude proposes a new class, library, interface or contract change: stop and decide yourself. The specs say no unless you change them.

Global definition of done (every phase):
- `mvn -q test` is green (and `mvn -q verify` once integration tests exist and Docker is available).
- No `jakarta.*` imports, no `@Transactional`, no new bean of type `ConnectionFactory`, `JmsTemplate`, `Executor` or unqualified `Clock`.
- No production class outside the list in design §2. `core` and `delivery` import nothing from `exception`.
- The repo's existing formatter and static-analysis checks (found in Phase 0) pass.
- The code rules in `CLAUDE.md` are followed: value objects, visibility, class Javadoc with requirement IDs, error handling.
- Claude has summarized the changes and the FR/NFR IDs they cover.

---

## Phase 0 — Orientation (no code)

**Goal:** Claude learns the existing repo so later phases fit it.

**Prompt**
```
Read CLAUDE.md and docs/reporting/01-requirements.md, 02-design.md, 03-implementation-plan.md.
Then inspect the existing project and report (no code changes):
1. Java and Spring Boot versions in pom.xml; whether mq-jms-spring-boot-starter, the DB2 JDBC driver
   (com.ibm.db2:jcc), spring-boot-starter-validation, Testcontainers, Awaitility and OpenPDF are present.
2. How the app defines its JMS ConnectionFactory and listener container factories (bean names, qualifiers),
   and whether a bean named jmsListenerContainerFactory, a JmsTemplate, an Executor or a Clock already exists.
3. How DB schema changes are managed (Flyway, Liquibase, or manual DDL), and whether ORD.CASE_ITEM
   has an index starting with (ORDER_ID, CASE_ITEM_ID) (check its DDL or entity mapping).
4. Logging setup (plain SLF4J/Logback, JSON encoder?) and whether Lombok is used. Also which formatter and
   static-analysis tools the build already runs (Checkstyle, Spotless, SpotBugs, Sonar, JaCoCo) and the command
   that runs them. We use these as they are and add none.
5. Whether Docker is available for Testcontainers in this environment.
6. Any {{...}} placeholder still unfilled in CLAUDE.md or the specs.
List anything that conflicts with the specs. Do not propose a design change; just report.
```
**Done when:** you have the report and have resolved every conflict or placeholder it lists.

---

## Phase 1 — Build setup and foundation

**Covers:** NFR-1, NFR-8, NFR-9, NFR-10, FR-14 (labels)

**Files**
- `pom.xml`. Add only what's missing:
  - `com.github.librepdf:openpdf` latest **1.4.x**
  - `com.ibm.mq:mq-jms-spring-boot-starter:2.7.18` (only if absent)
  - `spring-boot-starter-validation`
  - test scope: Testcontainers BOM 1.x with `testcontainers`, `junit-jupiter` and `db2`, plus `org.awaitility:awaitility` (version managed by Boot)
  - `maven-failsafe-plugin` so `*IT` classes run in `mvn verify`
- `config/ReportingProperties.java`: immutable, `@ConstructorBinding`, `@Validated`, nested `Run`, `Delivery`, `Jms` (design §12)
- `exception/ExceptionReportProperties.java`: immutable, nested `Resolution` and `Labels`, plus `labelsFor` and `hasLabels` (design §12)
- `config/ReportingConfig.java`: `@Configuration`, `@EnableConfigurationProperties` for both, and for now only the `reportingClock` bean
- `support/LogEvents.java`: the 12 constants from design §11
- `support/DbText.java`: `truncateUtf8(String value, int maxBytes)`
- `application.yml`: add the `reporting` block (design §12)
- Tests: `DbTextTest`, `ReportingPropertiesTest`, `ExceptionReportPropertiesTest` (use `ApplicationContextRunner`)

**Tests must prove**
- `DbText`:
  - null input returns null;
  - ASCII under and at the limit is unchanged;
  - text over the limit is cut;
  - 2-byte (é), 3-byte (汉) and 4-byte emoji characters are never split;
  - the result's UTF-8 length is always ≤ maxBytes.
- Properties:
  - a valid yml binds every field;
  - startup fails on: an empty `resolved-case-item-statuses`, `parallelism: 0`, a missing queue name, a blank default label, or a `case-item-table` without a schema;
  - `labelsFor("G")`, `labelsFor("J")` and `labelsFor("C")` return their own titles and the default labels elsewhere;
  - `labelsFor("X")` returns the defaults, and `hasLabels("X")` is false.

**Prompt**
```
Implement Phase 1 of docs/reporting/03-implementation-plan.md exactly. Follow CLAUDE.md rules.
Pin exact versions in pom.xml (latest OpenPDF 1.4.x; never 2.x or 3.x). Run mvn -q test and show the result.
```
**Done when:** `mvn -q test` is green and the existing app still starts.
**Commit:** `reporting: build setup, properties, DbText, LogEvents`

---

## Phase 2 — Schema and repositories

**Covers:** FR-3, FR-10, FR-12, NFR-5, NFR-7, NFR-8

**Files**
- DDL from design §5 (Flyway/Liquibase migration if the repo uses one, otherwise `src/main/resources/db/reporting/V1__orch_exc_schema.sql`)
- `src/test/resources/db/test-case-item.sql`: a minimal `ORD.CASE_ITEM (ORDER_ID, CASE_ITEM_ID, STATUS, LAST_MODIFIED_TS)` with its primary key, **test only**
- Value objects:
  - `core/ReportRun`
  - `delivery/ReportFile`
  - `delivery/DeliveryStatus`
  - `delivery/ReportDelivery`
  - `delivery/DeliveryAttempt`
  - `exception/ReportableException`
- Repositories, with the SQL from design §9 verbatim:
  - `core/ReportRunRepository`
  - `delivery/ReportDeliveryRepository`
  - `exception/OrderExceptionRepository`
- `src/test/java/.../support/Db2TestSupport.java`: one shared static DB2 Testcontainer (`icr.io/db2_community/db2`, `acceptLicense()`) that applies both DDL files. Test helper, not production.
- Unit test: `ReportFileTest`. Integration tests: `ReportRunRepositoryIT`, `ReportDeliveryRepositoryIT`, `OrderExceptionRepositoryIT`.

**Tests must prove**
- **`ReportFile`:**
  - rejects a bad groupKey, an attribute key that isn't a Java identifier or collides with a generic JMS property, and a value containing `;` or `=`;
  - keeps attribute order;
  - `render()` calls the supplier only when invoked.
- **Run repository:**
  - `insertInProgress` returns false on a duplicate `(REPORT_TYPE, RUN_DATE, RUN_SEQ)`;
  - the same date and seq for two different report types both succeed;
  - `findLatest` returns the highest runSeq for that report type only.
- **`resolveChunk`:** resolves only when all 3 guard conditions hold, returns 0 when nothing qualifies, and respects the chunk size.
- **`findReportable`:** filters and orders exactly as specified, and leaves out `TECHNICAL`/`RESOLVED` rows.
- **`upsertForRun`:**
  - inserts a new row, and the group attributes round-trip in order;
  - overwrites an older-runSeq row, even an ACKED one;
  - overwrites a same-runSeq PENDING row;
  - returns empty for a same-runSeq SENT row;
  - never touches another report type's row with the same date and group key.
- **`claim`:** two threads, same row and version → exactly one returns true.
- **`markAcked`/`markNacked`:** change nothing on a runSeq mismatch or a final status; `markAcked` clears `PDF_CONTENT`.
- **`markTimedOut`:** only touches SENT rows older than the cutoff.
- **`findRetryCandidates`:** excludes rows of non-COMPLETED runs (joined on report type) and never loads the BLOB.
- **`markNotRequired`:** scoped to the report type, skips final statuses, clears `PDF_CONTENT`.
- **Truncation:** text longer than a column is truncated, not rejected.
- **Query plans:** run `EXPLAIN` on `findReportable`, `resolveChunk` and `markTimedOut` and report whether each uses an index. Report only; don't automate.

**Prompt**
```
Implement Phase 2 of docs/reporting/03-implementation-plan.md. Use the SQL in design §9 verbatim
(only substitute the validated case-item table and chunk size from configuration). No @Transactional.
Write the tests listed, using one shared DB2 Testcontainer. Run mvn -q verify and show results.
If Docker is unavailable, say so and stop.
```
**Done when:** all unit tests and repository ITs pass on DB2.
**Commit:** `reporting: ORCH_EXC schema, value objects and repositories`

---

## Phase 3 — Exception report grouping and PDF

**Covers:** FR-4, FR-5, FR-14

**Files**
- `exception/ReportGroup.java`
- `exception/ExceptionGrouper.java`
- `exception/ExceptionReportPdfBuilder.java` (with its nested private static `PageFooter`)
- Tests: `ExceptionGrouperTest`, `ExceptionReportPdfBuilderTest`

**Tests must prove**
- **Grouper:**
  - groups are sorted by court type, then FIPS;
  - sections follow `code-section-order`, then unlisted sections alphabetically;
  - row order is preserved;
  - the returned collections are unmodifiable.
- **PDF builder** (checked with OpenPDF's `PdfReader` and `PdfTextExtractor`):
  - the output starts with `%PDF`;
  - the page is A4 landscape (842 × 595 points);
  - the G, J and C PDFs show "General District Court Exception Report", "Juvenile and Domestic Relations District Court Exception Report" and "Circuit Court Exception Report", with default labels elsewhere;
  - court type `X` shows the default title and logs `RPT_LAYOUT_DEFAULT`;
  - "Version" appears only when runSeq > 1;
  - section headings and summary counts are present;
  - a label containing an apostrophe prints unchanged;
  - with 2,000 rows: several pages, page 2 repeats the column header, and the footer reads "Page 2 of N";
  - with 10,000 rows in one group: assert < 4,000,000 bytes and report the size.
- **Code review (not tests):** large-table mode (flush every 500 rows), `static final` fonts, `Document` closed in `finally`.

**Prompt**
```
Implement Phase 3 of docs/reporting/03-implementation-plan.md following design §10 exactly
(OpenPDF 1.4.x, com.lowagie packages). The builder must be stateless and thread-safe. Run mvn -q test,
write one G, J and C sample PDF to target/, and report the 10,000-row PDF size.
```
**Done when:** tests are green and you've opened the three sample PDFs.
**Commit:** `reporting: exception report grouping and PDF builder`

---

## Phase 4 — Sender and JMS wiring

**Covers:** FR-6, FR-7, FR-12, NFR-6, NFR-9

**Files**
- `delivery/ReportSender.java`. Its constructor takes `JmsTemplate`, `ReportDeliveryRepository`, `ReportingProperties`. Nested enum `Outcome`.
- `config/ReportingConfig.java`. Add:
  - the `reportTriggerContainerFactory` and `reportingAutoAckContainerFactory` beans;
  - the `reportSender` bean method that builds the private sender `CachingConnectionFactory` and `JmsTemplate`;
  - the `@PreDestroy` close.

  Follow design §13 exactly, including what must NOT become a bean.
- Tests: `ReportSenderTest` (mocks), and `ReportSenderIT` (MQ Testcontainer `icr.io/ibm-messaging/mq`, a 9.3.x tag, `LICENSE=accept`, `MQ_QMGR_NAME=QM1`, `MQ_APP_PASSWORD`; developer default queues), plus a test-only MQ container helper.

**Tests must prove**
- **`ReportSenderTest`:**
  - oversized → `markSizeExceeded`, nothing sent, `SIZE_EXCEEDED`;
  - claim false → `SKIPPED`;
  - success → correlation ID `{reportId}-{runSeq}-{attemptNo}`, `insertAttempt` with the JMS message ID and `DeliveryStatus.SENT`;
  - `JmsException` → `markSendFailed` + attempt `SEND_FAILED`.
- **`ReportSenderIT`:**
  - the received message is a `BytesMessage`;
  - its bytes' SHA-256 equals the `sha256` property;
  - all 10 generic properties (design §7.2) **plus** each group attribute (`courtTypeCode`, `fipsCode`) are present;
  - `JMSReplyTo` = ack queue, and the message is persistent.
- **Transaction isolation (NFR-6):**
  1. a transacted test listener calls `claimAndSend` and then throws;
  2. the trigger is redelivered;
  3. the report message **is still on the report queue**.
- The application context has exactly the `ConnectionFactory`/`JmsTemplate` beans it had before this phase.

**Prompt**
```
Implement Phase 4 of docs/reporting/03-implementation-plan.md. Follow design §7.2, §8.3 and §13
exactly. Before coding the sender connection factory, inspect mq-jms-spring-boot-starter 2.7.18 to confirm
how to build a second MQConnectionFactory from MQConfigurationProperties, and tell me what you found.
Do not register ConnectionFactory, JmsTemplate or Executor beans. Run mvn -q verify and show results.
```
**Done when:** unit tests and ITs are green, including the transaction-isolation test.
**Commit:** `reporting: report sender and JMS wiring`

---

## Phase 5 — Core run lifecycle and the exception report definition

**Covers:** FR-1, FR-2, FR-3, FR-4, FR-10, FR-11, FR-13, FR-15, NFR-3, NFR-4, NFR-12

**Files**
- `core/ReportDefinition.java`: the interface exactly as in design §3
- `core/ReportRunService.java`:
  - takes the clock via `@Qualifier("reportingClock")`;
  - owns a fixed thread pool, with the `@PreDestroy` shutdown;
  - private `decide(...)` with a private enum `Decision { START_NEW, RESUME, IGNORE }`;
  - generic: no exception-report code.
- `core/ReportTriggerListener.java`: the `@JmsListener` from design §13. It builds the `jobType → ReportDefinition` map at construction and fails startup on a duplicate `jobType` or `reportType`.
- `exception/ExceptionReport.java`: implements `ReportDefinition` (design §8.6)
- Tests: `ReportRunServiceTest` (mocks, using a mocked `ReportDefinition`), `ReportTriggerListenerTest`, `ExceptionReportTest`, `ReportRunIT` (DB2 + MQ, full context)

**Tests must prove**
- **Run guard:** every row of the run-guard table (design §8.1), as a parameterized test.
- **Error handling inside a run:**
  - `prepare` throwing → `RPT_PREPARE_FAILED` and the run completes;
  - an empty `upsertForRun` → no send;
  - a file whose `render()` throws → counted failed, others still sent;
  - an exception in a later step → `fail(...)`, and `run()` returns normally.
- **Bookkeeping:** `markNotRequired` and `complete` get the right report type and counts.
- **Propagation:** an exception in `findLatest`/`insertInProgress` propagates out of `run()` and the listener.
- **Listener:**
  - an unknown jobType → `RPT_TRIGGER_IGNORED` and no run;
  - two definitions with the same jobType → startup fails.
- **`ExceptionReport`:**
  - `prepare` loops `resolveChunk` until 0 and returns the total;
  - `produce` returns one `ReportFile` per court type + FIPS, with groupKey `C-51059` and attributes `courtTypeCode` and `fipsCode`;
  - no PDF is rendered during `produce`.
- **`ReportRunIT`:**
  1. Seed G, J and C exceptions in 3 combinations, plus 1 TECHNICAL and 1 guard-resolved row, then send an `EXCEPTION_REPORT` trigger. Assert 3 PDFs arrive with `reportType = EXCEPTION`, a COMPLETED REPORT_RUN for `EXCEPTION`, and the guard-resolved row RESOLVED.
  2. Send a second trigger: nothing new (rerun off).
  3. Turn rerun on and resolve one combination, then trigger again. Assert 2 PDFs with `reportVersion` 2, and the dropped one is `NOT_REQUIRED`.
  4. With DB2 stopped, a trigger is redelivered (not lost).

**Prompt**
```
Implement Phase 5 of docs/reporting/03-implementation-plan.md following design §3, §8.1, §8.2 and §8.6.
core must not import anything from exception. Follow the "Exceptions" rule in design §8.1: propagate until a
run row is secured, then catch Exception. ReportTriggerListener has no try/catch. Use Awaitility in the IT.
Run mvn -q verify and show results.
```
**Done when:** all green, and `grep -r "reporting.exception" src/main/java/**/core src/main/java/**/delivery` finds nothing.
**Commit:** `reporting: core run lifecycle and exception report definition`

---

## Phase 6 — Acks and retries

**Covers:** FR-8, FR-9, FR-12, FR-13

**Files**
- `delivery/AckListener.java`
- `delivery/RetryTriggerListener.java`
- `delivery/DeliveryRetryService.java`
- Tests: `AckListenerTest`, `DeliveryRetryServiceTest`, `AckAndRetryIT`

**Tests must prove**
- **Ack:**
  - SUCCESS → `markAcked`;
  - FAILURE → `markNacked`;
  - an unknown correlation ID that matches a message ID → handled through the fallback;
  - unknown on both lookups → `RPT_ACK_UNKNOWN`;
  - a false return → `RPT_ACK_STALE`.
- **Retry:**
  - `markTimedOut` is called first;
  - at max attempts → `markFailedPermanent` and nothing sent;
  - otherwise `loadPdf` + `claimAndSend`;
  - one row throwing doesn't stop the others.
- **`AckAndRetryIT`:**
  - **Ack path:** a SUCCESS ack makes the row ACKED with `PDF_CONTENT` NULL.
  - **Retry path:**
    1. A NACK, then a retry trigger, resends identical bytes and group attributes with attempt 2.
    2. At 5 attempts, the next retry trigger gives FAILED_PERMANENT.
    3. A SENT row aged past 4h, then a retry trigger, gives TIMED_OUT and then a resend.

**Prompt**
```
Implement Phase 6 of docs/reporting/03-implementation-plan.md following design §8.4 and §8.5.
All sends go through ReportSender.claimAndSend. Run mvn -q verify and show results.
```
**Done when:** all green.
**Commit:** `reporting: ack listener and retry job`

---

## Phase 7 — Hardening, extensibility proof and final review

**Covers:** FR-11, FR-12, FR-15, NFR-2, NFR-3, NFR-12, plus traceability

**Work**
1. **`ExtensibilityIT` (FR-15).**
   1. Under `src/test`, add a **test-only** `ReportDefinition`: `reportType` `TEST`, `jobType` `TEST_REPORT`, two groups, a tiny PDF made with OpenPDF, group attribute `region`.
   2. Add `TEST_REPORT` to the selector in the test config.
   3. Trigger it alongside an exception report run on the same day.
   4. Assert both report types are delivered and acked independently, with `region` sent as a JMS property.
   5. Make **no change** to `core`, `delivery`, the DDL or the JMS contract to get there. If one is needed, stop and report it as a design gap.
2. **`CrashRecoveryIT`.**
   1. Make the sender block after N sends, using a **test-only subclass** of `ReportSender` registered by a test `@Bean` that overrides `reportSender` and pauses on a latch. Add no hook to production code.
   2. Stop that context.
   3. Start a fresh one; the redelivered trigger resumes the run.
   4. Assert every group is delivered **exactly once**.
3. **`ConcurrentClaimIT`:** two threads call `claimAndSend` for the same row. Assert exactly one message.
4. **Performance smoke:** seed 10,000 exceptions over 600 combinations and trigger a run. Report `durationMs`, `maxPdfBytes` and heap before and after, against these targets (reported, not CI gates):
   - run under 5 minutes;
   - largest PDF under 4 MB;
   - heap growth under 200 MB.
5. **Self-review.** Report each item as pass or fail with evidence:
   - every FR/NFR maps to code and at least one test (fill the table below);
   - grep finds no `jakarta.`, no `@Transactional`, no `Executors` outside `ReportRunService`, no `new JmsTemplate` outside `ReportingConfig`, and no import of `reporting.exception` from `core` or `delivery`;
   - all SQL matches design §9;
   - all log events in design §11 are used, and none outside it;
   - every text column write goes through `DbText`.

**Prompt**
```
Implement Phase 7 of docs/reporting/03-implementation-plan.md, then do the self-review and fill the
traceability table with real class and test names. Report failures honestly; don't fix by changing contracts.
```
**Commit:** `reporting: extensibility proof, crash recovery, concurrency and performance tests`

---

## Traceability (Claude fills the Tests column in Phase 7)

| Req | Implemented in | Tests (filled in Phase 7) |
|---|---|---|
| FR-1 | ReportTriggerListener, ReportRunService | ReportTriggerListenerTest (routing, unknown jobType), ReportRunServiceTest.runGuard, ReportRunIT step 1 |
| FR-2 | OrderExceptionRepository.findReportable | OrderExceptionRepositoryIT.findReportableFiltersAndOrdersAsSpecified, ReportRunIT step 1 (TECHNICAL and guard-resolved rows left out) |
| FR-3 | ExceptionReport.prepare, OrderExceptionRepository.resolveChunk | OrderExceptionRepositoryIT (resolveChunk: guard conditions, zero, chunk size, statuses), ExceptionReportTest.prepare*, ReportRunServiceTest.prepareFailureIsLoggedAndTheRunCompletes, ReportRunIT step 1 |
| FR-4 | ExceptionGrouper, ExceptionReport.produce | ExceptionGrouperTest, ExceptionReportTest.produceReturnsOneLazyFilePerCourtTypeAndFips, ReportRunIT step 1 (3 combinations, 3 PDFs) |
| FR-5 | ExceptionReportPdfBuilder | ExceptionReportPdfBuilderTest (layout, version, sections, 2,000-row header repeat and Page 2 of N, 10,000 rows) |
| FR-6 | ReportSender | ReportSenderTest.successSendsBytesMessageAndRecordsSentAttempt, ReportSenderIT.sendsPersistentBytesMessageWithAllProperties |
| FR-7 | ReportSender, ReportDeliveryRepository.markSizeExceeded | ReportSenderTest.oversizedPdfIsMarkedAndNeverSent / pdfAtTheLimitIsSent, ReportDeliveryRepositoryIT.markSizeExceededOnlyFromPendingAndMarkSendFailedOnlyFromSent |
| FR-8 | AckListener, ReportDeliveryRepository | AckListenerTest, ReportDeliveryRepositoryIT (attempts, markAcked, markNacked), AckAndRetryIT (SUCCESS ack, MQ-style ack) |
| FR-9 | RetryTriggerListener, DeliveryRetryService | DeliveryRetryServiceTest, ReportDeliveryRepositoryIT (markTimedOut, findRetryCandidates, markFailedPermanent), AckAndRetryIT (NACK resend, FAILED_PERMANENT at 5, TIMED_OUT resend) |
| FR-10 | ReportRunService, ReportDeliveryRepository.upsertForRun/markNotRequired | ReportRunServiceTest.runGuard, ReportRunRepositoryIT, ReportDeliveryRepositoryIT (upsertForRun cases, markNotRequired), ReportRunIT steps 2 and 3 |
| FR-11 | ReportTriggerListener, ReportRunService, reportTriggerContainerFactory | ReportRunServiceTest (RESUME/REOPEN rows, propagation tests), ReportTriggerListenerTest.runFailurePropagatesSoTheTriggerRollsBack, ReportSenderIT.reportSendSurvivesRollbackOfTheTransactedTrigger, ReportRunIT step 4, CrashRecoveryIT |
| FR-12 | ReportDeliveryRepository.claim, ReportSender | ReportDeliveryRepositoryIT.twoConcurrentClaimsOnSameRowAndVersionGiveExactlyOneWinner, ReportSenderTest.lostClaimIsSkipped, ConcurrentClaimIT, CrashRecoveryIT |
| FR-13 | LogEvents, all services | Log assertions in ReportRunServiceTest, ReportTriggerListenerTest, AckListenerTest, DeliveryRetryServiceTest, ExceptionReportPdfBuilderTest; Phase 7 review: all 12 events used |
| FR-14 | ExceptionReportProperties, ExceptionReportPdfBuilder | ExceptionReportPropertiesTest, ExceptionReportPdfBuilderTest (G/J/C titles, X default + RPT_LAYOUT_DEFAULT, apostrophe) |
| FR-15 | ReportDefinition, ReportFile, ReportRunService | ExtensibilityIT (test-only TestReport), ReportFileTest, ReportTriggerListenerTest.duplicate* |
| NFR-5/7 | all repositories | ReportRunRepositoryIT, ReportDeliveryRepositoryIT, OrderExceptionRepositoryIT; Phase 7 review: SQL identical to design §9, no @Transactional |
| NFR-6/9 | ReportingConfig | ReportSenderIT (rollback isolation, bean inventory), ReportingPropertiesTest.reportingAddsNoConnectionFactoryJmsTemplateOrExecutorBean |
| NFR-8 | DbText | DbTextTest, ReportDeliveryRepositoryIT.longTextIsTruncatedNotRejected, ReportRunRepositoryIT.failTruncatesLongErrorText |
| NFR-2 | ReportRunService (parallel files), ExceptionReportPdfBuilder (large-table mode) | PerformanceSmokeIT: 10,000 exceptions / 600 PDFs in 6.1 s, largest PDF 4,262 bytes, heap growth ~1 MB |
| NFR-3/4 | conditional updates, UK_RUN, UK_DELIVERY, claim | ConcurrentClaimIT, CrashRecoveryIT, ReportRunIT step 2, ReportDeliveryRepositoryIT |
| NFR-12 | package structure | ExtensibilityIT; Phase 7 review: no reporting.exception import in core or delivery |

## Known environment notes
- The DB2 Testcontainer image is large and takes a few minutes to start. Use a single shared container per test run. It's amd64-only: on Apple Silicon, run integration tests in CI or with emulation.
- `mq-jms-spring-boot-starter` 2.7.18 brings MQ client 9.3.4. Override `com.ibm.mq.allclient` only if your platform team requires a newer client.
- Spring Boot 2.7 is past open-source support. That doesn't block this work, but keep it in mind for security patching.
