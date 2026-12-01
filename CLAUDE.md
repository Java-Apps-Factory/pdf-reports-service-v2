# Reporting feature — Claude Code guide

> If this repo already has a `CLAUDE.md`, append this file's content as a section instead of replacing it.

## What we are building
A small, reusable **reporting core** inside the existing orchestration service, plus its first report: the daily **exception report**.
- **Core:** runs a report per trigger message, sends each PDF to the Report App over IBM MQ (JMS), tracks acks, and resends what fails.
- **Exception report:** reads `ORCH_EXC.ORDER_EXCEPTION` (written by other code) and builds one PDF per Court Type Code (G, J, C) + FIPS Code, with wording per court type.
- **Future reports:** each plugs in through one interface, `ReportDefinition`. We prepare for them; we don't build them, and we don't build a framework for them.

Full specs (read on demand, in this order):
1. `docs/reporting/01-requirements.md`: what and why, with requirement IDs (FR-x, NFR-x)
2. `docs/reporting/02-design.md`: contracts, DDL, statuses, SQL, JMS message format, extension point
3. `docs/reporting/03-implementation-plan.md`: phases, files, tests and "done when" checks

The specs are the source of truth. If code and spec disagree, stop and ask; never silently change a contract (table, column, status, property key, JMS property, log event code, `ReportDefinition`).

## Fill these placeholders before the first session
| Placeholder | Meaning | Value (filled 2026-12-01) |
|---|---|---|
| `{{BASE_PACKAGE}}` | Root package of the orchestration service | `com.acme.orchestration` |
| `{{ORDER_SCHEMA}}` | DB2 schema that owns `CASE_ITEM` | `ORD` |
| `{{RUN_ZONE}}` | Time zone that decides the run date | `America/New_York` |
| `{{QUEUE_TRIGGER}}` | Trigger queue (all report job types and the retry job, told apart by selector) | `ORCH.RPT.TRIGGER` |
| `{{QUEUE_REPORT_OUT}}` | Queue the PDFs are sent to | `ORCH.RPT.REPORT.OUT` |
| `{{QUEUE_ACK}}` | Queue the Report App acks on | `ORCH.RPT.REPORT.ACK` |

All placeholders above are filled with these values in the specs. Search for `{{` to find any left. If one is still unfilled when you need it, ask; don't invent a value.

## Decisions made during setup and implementation (2026-12-01)
- There was no existing orchestration service, so a minimal Spring Boot 2.7.18 host app was scaffolded: `pom.xml` plus `com.acme.orchestration.OrchestrationApplication` (outside `reporting`, not one of the 25 classes). JMS `ConnectionFactory` comes from the MQ starter's auto-configuration. No formatter or static-analysis tools exist; none are added.
- `ExceptionReportProperties` has a third nested holder class, `LabelSettings` (`default-labels` + `court-types`), so the `reporting.exception.labels.*` keys in design §12 bind unchanged.
- No Flyway/Liquibase: the DDL goes to `src/main/resources/db/reporting/V1__orch_exc_schema.sql`.
- Build with JDK 11 (`JAVA_HOME=$(/usr/libexec/java_home -v 11)`).
- `GROUP_ATTRIBUTES` (`VARCHAR(500)`) goes through `DbText.truncateUtf8` like every other text column; `ReportFile` does not reject attributes whose encoded `k1=v1;k2=v2` form exceeds 500 bytes. Today the exception report writes about 30 bytes. Revisit if a report needs long group attributes.
- `AckListener` treats any `ackStatus` other than `SUCCESS` (including a missing one) as a failure: the delivery becomes `NACKED` and the retry job resends it. The worst case is one extra resend, which the Report App replaces by `reportId`/version.

## Stack (fixed: do not upgrade or add frameworks)
- Java **11** (language level 11: `var`, `List.of`, `List.copyOf`; no records, no text blocks, no `switch` expressions)
- Spring Boot **2.7.18**: `javax.*` packages, **never** `jakarta.*`
- Spring JMS + IBM MQ (`mq-jms-spring-boot-starter` **2.7.18**, the last Boot 2 release)
- DB2 LUW via `NamedParameterJdbcTemplate` (`JdbcClient` doesn't exist in Spring 5)
- OpenPDF **1.4.x** (`com.github.librepdf:openpdf`, package `com.lowagie.text`). 2.x needs Java 17 and 3.x renames packages: never use either.
- Maven, JUnit 5, Mockito, AssertJ; Testcontainers 1.x for integration tests

## Commands
- Unit tests: `mvn -q test`
- Unit + integration tests (needs Docker): `mvn -q verify`
- One test class: `mvn -q test -Dtest=ExceptionGrouperTest`

## Code rules
- New code lives only in `com.acme.orchestration.reporting`, in the subpackages `config`, `support`, `core`, `delivery`, `exception`. Don't modify existing orchestration code unless a phase says so.
- **Dependency rule:**
  - `exception` → `core`, `delivery`, `support`
  - `core` → `delivery`, `support`
  - `delivery` → `support`
  - `config` may reference all packages.

  `core` and `delivery` must **never** import anything report-specific (no court type, FIPS or exception code).
- Production code uses exactly the 25 classes in design §2. Don't add production classes, interfaces, layers or abstractions without asking. `ReportDefinition` is the only interface. Test-only helpers under `src/test` are fine.
- **No** Spring Batch, Spring Integration, ShedLock, XA/JTA, state-machine libraries, MapStruct/ModelMapper, Lombok (unless the repo already uses it), metrics, plug-in registries or template engines.
- **No `@Transactional`.** Repository methods run short auto-committed statements, exactly as listed in design §9; correctness comes from conditional `UPDATE ... WHERE` clauses and unique keys.
- `ReportRunService.run` lets exceptions **propagate** until a REPORT_RUN row is secured, so the trigger rolls back and is redelivered. After that it catches `Exception` and returns (design §8.1).
- SQL only in `*Repository` classes, as named-parameter constants. Every timestamp we write is `CURRENT TIMESTAMP` in SQL, never the Java clock.
- Every text value written to a DB2 column goes through `DbText.truncateUtf8(value, maxBytes)`.
- Value objects:
  - final fields, constructor, getters;
  - `Objects.requireNonNull` on required fields;
  - `equals`/`hashCode`/`toString` (never `byte[]` or a `Supplier` in them);
  - collections copied with `List.copyOf`/`Map.copyOf`. Use an unmodifiable `LinkedHashMap` copy where order matters.
- `Optional` only as a return type, never as a field or parameter. Status values are `DeliveryStatus`, never plain strings.
- Visibility: package-private unless another package uses the class or method.
- Every production class gets a one-sentence Javadoc ending with its requirement IDs, e.g. `/** Builds one PDF per court type + FIPS. FR-5 */`. No other Javadoc boilerplate.
- Constructor injection only. No field injection.
- Error handling:
  - catch `Exception`, never `Throwable`;
  - on `InterruptedException`, restore the interrupt flag and stop;
  - log an exception once, where it is handled, with the exception as the last argument;
  - close the OpenPDF `Document` in `finally`.
- Logging: SLF4J, `key=value` style, first key `event=<LogEvents constant>`, always include `reportType`. Never log PDF bytes.
- Use the formatter and static-analysis tools the repo already has (found in Phase 0); don't add new ones. Their checks must pass in every phase.

## Spring Boot auto-configuration traps (must follow)
Adding beans of these types to the shared application context switches off or breaks the orchestrator's existing auto-configuration:
- **Don't** register a `ConnectionFactory` or `JmsTemplate` bean for the sender. `ReportSender` owns its own `CachingConnectionFactory` and `JmsTemplate`, built inside the `@Bean reportSender` method and closed on shutdown.
- **Don't** register an `Executor`/`ThreadPoolTaskExecutor` bean. `ReportRunService` owns a fixed thread pool and shuts it down in `@PreDestroy`.
- **Don't** register an unqualified `Clock` bean. Use the bean name `reportingClock` and inject it with `@Qualifier`.
- Listener container factories are named `reportTriggerContainerFactory` and `reportingAutoAckContainerFactory`. **Never** name one `jmsListenerContainerFactory`.

## Working style
- Work one phase of the implementation plan at a time. Start with a short plan, then code, then run the phase's checks.
- After each phase: all tests green, then stop and summarize what changed and which FR/NFR IDs it covers. Don't start the next phase unasked.
- If a test can't run (for example, no Docker), say so explicitly; never mark it done.
