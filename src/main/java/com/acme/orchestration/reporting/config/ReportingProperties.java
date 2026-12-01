package com.acme.orchestration.reporting.config;

import java.time.Duration;
import java.time.ZoneId;
import javax.validation.Valid;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotEmpty;
import javax.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Core reporting settings bound from {@code reporting.run}, {@code reporting.delivery} and {@code reporting.jms}. NFR-10 */
@Validated
@ConstructorBinding
@ConfigurationProperties("reporting")
public class ReportingProperties {

    @NotNull
    @Valid
    private final Run run;

    @NotNull
    @Valid
    private final Delivery delivery;

    @NotNull
    @Valid
    private final Jms jms;

    public ReportingProperties(Run run, Delivery delivery, Jms jms) {
        this.run = run;
        this.delivery = delivery;
        this.jms = jms;
    }

    public Run getRun() {
        return run;
    }

    public Delivery getDelivery() {
        return delivery;
    }

    public Jms getJms() {
        return jms;
    }

    /** Run guard and run execution settings. FR-10, NFR-10 */
    public static class Run {

        private final boolean allowSameDayRerun;

        @NotNull
        private final ZoneId zone;

        @Min(1)
        private final int parallelism;

        public Run(@DefaultValue("false") boolean allowSameDayRerun, ZoneId zone,
                @DefaultValue("4") int parallelism) {
            this.allowSameDayRerun = allowSameDayRerun;
            this.zone = zone;
            this.parallelism = parallelism;
        }

        public boolean isAllowSameDayRerun() {
            return allowSameDayRerun;
        }

        public ZoneId getZone() {
            return zone;
        }

        public int getParallelism() {
            return parallelism;
        }
    }

    /** Delivery limits, ack timeout and retry settings. FR-7, FR-9, NFR-10 */
    public static class Delivery {

        @Min(1)
        private final int maxMessageBytes;

        @NotNull
        private final Duration ackTimeout;

        @Min(1)
        private final int maxAttempts;

        public Delivery(@DefaultValue("4000000") int maxMessageBytes, @DefaultValue("4h") Duration ackTimeout,
                @DefaultValue("5") int maxAttempts) {
            this.maxMessageBytes = maxMessageBytes;
            this.ackTimeout = ackTimeout;
            this.maxAttempts = maxAttempts;
        }

        public int getMaxMessageBytes() {
            return maxMessageBytes;
        }

        public Duration getAckTimeout() {
            return ackTimeout;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }
    }

    /** Queue names and message selectors. FR-1, FR-6, FR-8, FR-9, NFR-10 */
    public static class Jms {

        @NotEmpty
        private final String triggerQueue;

        private final String generateSelector;

        private final String retrySelector;

        @NotEmpty
        private final String reportQueue;

        @NotEmpty
        private final String ackQueue;

        public Jms(String triggerQueue, String generateSelector,
                @DefaultValue("jobType = 'REPORT_RETRY'") String retrySelector, String reportQueue,
                String ackQueue) {
            this.triggerQueue = triggerQueue;
            this.generateSelector = generateSelector;
            this.retrySelector = retrySelector;
            this.reportQueue = reportQueue;
            this.ackQueue = ackQueue;
        }

        public String getTriggerQueue() {
            return triggerQueue;
        }

        public String getGenerateSelector() {
            return generateSelector;
        }

        public String getRetrySelector() {
            return retrySelector;
        }

        public String getReportQueue() {
            return reportQueue;
        }

        public String getAckQueue() {
            return ackQueue;
        }
    }
}
