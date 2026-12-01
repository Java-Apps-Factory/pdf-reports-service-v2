package com.acme.orchestration.reporting.core;

import com.acme.orchestration.reporting.config.ReportingProperties;
import com.acme.orchestration.reporting.delivery.ReportDelivery;
import com.acme.orchestration.reporting.delivery.ReportDeliveryRepository;
import com.acme.orchestration.reporting.delivery.ReportFile;
import com.acme.orchestration.reporting.delivery.ReportSender;
import com.acme.orchestration.reporting.support.LogEvents;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** Run guard and run lifecycle: one run per report type and day, files sent in parallel. FR-1, FR-10, FR-11, FR-13, FR-15 */
@Service
class ReportRunService {

    private static final Logger log = LoggerFactory.getLogger(ReportRunService.class);

    private enum Decision {
        START_NEW, RESUME, IGNORE
    }

    private final ReportRunRepository runs;
    private final ReportDeliveryRepository deliveries;
    private final ReportSender sender;
    private final Clock clock;
    private final boolean allowSameDayRerun;
    private final ExecutorService pool;

    ReportRunService(ReportRunRepository runs, ReportDeliveryRepository deliveries, ReportSender sender,
            ReportingProperties properties, @Qualifier("reportingClock") Clock clock) {
        this.runs = runs;
        this.deliveries = deliveries;
        this.sender = sender;
        this.clock = clock;
        this.allowSameDayRerun = properties.getRun().isAllowSameDayRerun();
        var threadNumber = new AtomicInteger();
        this.pool = Executors.newFixedThreadPool(properties.getRun().getParallelism(), runnable -> {
            var thread = new Thread(runnable, "rpt-run-" + threadNumber.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Runs the report for today unless the run guard says otherwise. Exceptions propagate until a run row is
     * secured, so the trigger rolls back and is redelivered; after that they are caught and the run is FAILED.
     */
    void run(ReportDefinition definition, boolean redelivered) {
        String reportType = definition.reportType();
        LocalDate today = LocalDate.now(clock);
        Optional<ReportRun> latest = runs.findLatest(reportType, today);
        Decision decision = decide(latest, redelivered);
        if (decision == Decision.IGNORE) {
            logIgnored(reportType, today, latest.map(ReportRun::getRunSeq).orElse(0), ignoreReason(latest.get()));
            return;
        }
        ReportRun run;
        if (decision == Decision.START_NEW) {
            int runSeq = latest.map(r -> r.getRunSeq() + 1).orElse(1);
            if (!runs.insertInProgress(reportType, today, runSeq)) {
                logIgnored(reportType, today, runSeq, "lostInsertRace");
                return;
            }
            run = runs.findLatest(reportType, today).orElseThrow();
        } else {
            run = latest.get();
            if (run.getStatus() == ReportRun.Status.FAILED) {
                runs.reopen(run.getRunId());
            }
        }
        execute(definition, run);
    }

    private Decision decide(Optional<ReportRun> latest, boolean redelivered) {
        if (latest.isEmpty()) {
            return Decision.START_NEW;
        }
        switch (latest.get().getStatus()) {
            case IN_PROGRESS:
                return redelivered ? Decision.RESUME : Decision.IGNORE;
            case COMPLETED:
                return allowSameDayRerun ? Decision.START_NEW : Decision.IGNORE;
            case FAILED:
                return Decision.RESUME;
            default:
                throw new IllegalStateException("Unknown run status " + latest.get().getStatus());
        }
    }

    private static String ignoreReason(ReportRun latest) {
        return latest.getStatus() == ReportRun.Status.IN_PROGRESS ? "runInProgress" : "dayComplete";
    }

    private static void logIgnored(String reportType, LocalDate runDate, int runSeq, String reason) {
        log.info("event={} reportType={} runDate={} runSeq={} reason={}", LogEvents.RPT_TRIGGER_IGNORED, reportType,
                runDate, runSeq, reason);
    }

    /** Steps 1-7 of the run lifecycle (design §8.2); never throws. */
    private void execute(ReportDefinition definition, ReportRun run) {
        String reportType = run.getReportType();
        LocalDate runDate = run.getRunDate();
        int runSeq = run.getRunSeq();
        long start = System.nanoTime();
        try {
            int prepared;
            try {
                prepared = definition.prepare(runDate);
            } catch (Exception e) {
                log.error("event={} reportType={} runDate={} runSeq={}", LogEvents.RPT_PREPARE_FAILED, reportType,
                        runDate, runSeq, e);
                prepared = 0;
            }
            long prepareEnd = System.nanoTime();
            List<ReportFile> files = definition.produce(runDate, runSeq);
            long produceEnd = System.nanoTime();

            var stats = new FileStats();
            CompletableFuture<?>[] tasks = files.stream()
                    .map(file -> CompletableFuture.runAsync(() -> process(run, file, stats), pool))
                    .toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(tasks).join();

            deliveries.markNotRequired(reportType, runDate, runSeq);
            runs.complete(run.getRunId(), prepared, files.size(), stats.sent.get(), stats.failed.get());
            log.info("event={} reportType={} runDate={} runSeq={} runId={} durationMs={} prepareMs={} produceMs={}"
                    + " prepared={} files={} sent={} failed={} maxPdfBytes={} totalPdfBytes={}",
                    LogEvents.RPT_RUN_COMPLETED, reportType, runDate, runSeq, run.getRunId(), millis(start),
                    millis(start, prepareEnd), millis(prepareEnd, produceEnd), prepared, files.size(),
                    stats.sent.get(), stats.failed.get(), stats.maxPdfBytes.get(), stats.totalPdfBytes.get());
        } catch (Exception e) {
            try {
                runs.fail(run.getRunId(), e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception failError) {
                e.addSuppressed(failError);
            }
            log.error("event={} reportType={} runDate={} runSeq={} runId={}", LogEvents.RPT_RUN_FAILED, reportType,
                    runDate, runSeq, run.getRunId(), e);
        }
    }

    /** Renders, stores and sends one file; any failure counts the file as failed. */
    private void process(ReportRun run, ReportFile file, FileStats stats) {
        String reportId = run.getReportType() + "-" + run.getRunDate() + "-" + file.getGroupKey();
        try {
            byte[] pdf = file.render();
            stats.recordPdf(pdf.length);
            Optional<ReportDelivery> delivery = deliveries.upsertForRun(run.getReportType(), run.getRunDate(),
                    run.getRunSeq(), reportId, file, pdf, sha256Hex(pdf));
            if (delivery.isEmpty()) {
                return; // already sent in this run
            }
            switch (sender.claimAndSend(delivery.get(), pdf)) {
                case SENT:
                    stats.sent.incrementAndGet();
                    break;
                case SIZE_EXCEEDED:
                case SEND_FAILED:
                    stats.failed.incrementAndGet();
                    break;
                default:
                    break;
            }
        } catch (Exception e) {
            stats.failed.incrementAndGet();
            log.error("event={} reportType={} reportId={} runDate={} runSeq={}", LogEvents.RPT_PDF_FAILED,
                    run.getReportType(), reportId, run.getRunDate(), run.getRunSeq(), e);
        }
    }

    static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            var hex = new StringBuilder(64);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static long millis(long startNanos) {
        return millis(startNanos, System.nanoTime());
    }

    private static long millis(long startNanos, long endNanos) {
        return TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos);
    }

    @PreDestroy
    void shutdown() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** Counters shared by the file tasks of one run. */
    private static final class FileStats {
        private final AtomicInteger sent = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();
        private final AtomicInteger maxPdfBytes = new AtomicInteger();
        private final AtomicLong totalPdfBytes = new AtomicLong();

        void recordPdf(int bytes) {
            maxPdfBytes.accumulateAndGet(bytes, Math::max);
            totalPdfBytes.addAndGet(bytes);
        }
    }
}
