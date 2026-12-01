package com.acme.orchestration.reporting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.acme.orchestration.reporting.delivery.ReportSender;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.concurrent.Executor;
import com.acme.orchestration.reporting.delivery.ReportDeliveryRepository;
import com.ibm.mq.spring.boot.MQConfigurationProperties;
import javax.jms.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jms.config.DefaultJmsListenerContainerFactory;
import org.springframework.jms.core.JmsTemplate;

class ReportingPropertiesTest {

    /** Loads the real application.yml, then applies test overrides on top. */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(ReportingConfig.class)
            .withBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class))
            .withBean(MQConfigurationProperties.class, MQConfigurationProperties::new)
            .withBean(ReportDeliveryRepository.class, () -> mock(ReportDeliveryRepository.class));

    @Test
    void validYmlBindsEveryField() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            ReportingProperties p = context.getBean(ReportingProperties.class);
            assertThat(p.getRun().isAllowSameDayRerun()).isFalse();
            assertThat(p.getRun().getZone()).isEqualTo(ZoneId.of("America/New_York"));
            assertThat(p.getRun().getParallelism()).isEqualTo(4);
            assertThat(p.getDelivery().getMaxMessageBytes()).isEqualTo(4_000_000);
            assertThat(p.getDelivery().getAckTimeout()).isEqualTo(Duration.ofHours(4));
            assertThat(p.getDelivery().getMaxAttempts()).isEqualTo(5);
            assertThat(p.getJms().getTriggerQueue()).isEqualTo("ORCH.RPT.TRIGGER");
            assertThat(p.getJms().getGenerateSelector()).isEqualTo("jobType IN ('EXCEPTION_REPORT')");
            assertThat(p.getJms().getRetrySelector()).isEqualTo("jobType = 'REPORT_RETRY'");
            assertThat(p.getJms().getReportQueue()).isEqualTo("ORCH.RPT.REPORT.OUT");
            assertThat(p.getJms().getAckQueue()).isEqualTo("ORCH.RPT.REPORT.ACK");
        });
    }

    @Test
    void reportingClockUsesRunZoneAndIsTheOnlyClock() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(Clock.class);
            assertThat(context.getBeanNamesForType(Clock.class)).containsExactly("reportingClock");
            assertThat(context.getBean("reportingClock", Clock.class).getZone())
                    .isEqualTo(ZoneId.of("America/New_York"));
        });
    }

    @Test
    void reportingAddsNoConnectionFactoryJmsTemplateOrExecutorBean() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeanNamesForType(ConnectionFactory.class)).hasSize(1);
            assertThat(context).doesNotHaveBean(JmsTemplate.class);
            assertThat(context).doesNotHaveBean(Executor.class);
            assertThat(context).hasSingleBean(ReportSender.class);
            assertThat(context.getBeanNamesForType(DefaultJmsListenerContainerFactory.class))
                    .containsExactlyInAnyOrder("reportTriggerContainerFactory", "reportingAutoAckContainerFactory");
        });
    }

    @Test
    void overridesBind() {
        runner.withPropertyValues("reporting.run.allow-same-day-rerun=true", "reporting.run.parallelism=8",
                "reporting.delivery.ack-timeout=30m").run(context -> {
                    ReportingProperties p = context.getBean(ReportingProperties.class);
                    assertThat(p.getRun().isAllowSameDayRerun()).isTrue();
                    assertThat(p.getRun().getParallelism()).isEqualTo(8);
                    assertThat(p.getDelivery().getAckTimeout()).isEqualTo(Duration.ofMinutes(30));
                });
    }

    @Test
    void parallelismZeroFailsStartup() {
        assertStartupFails("reporting.run.parallelism=0", "parallelism");
    }

    @Test
    void maxAttemptsZeroFailsStartup() {
        assertStartupFails("reporting.delivery.max-attempts=0", "maxAttempts");
    }

    @Test
    void maxMessageBytesZeroFailsStartup() {
        assertStartupFails("reporting.delivery.max-message-bytes=0", "maxMessageBytes");
    }

    @Test
    void missingTriggerQueueFailsStartup() {
        assertStartupFails("reporting.jms.trigger-queue=", "triggerQueue");
    }

    @Test
    void missingReportQueueFailsStartup() {
        assertStartupFails("reporting.jms.report-queue=", "reportQueue");
    }

    @Test
    void missingAckQueueFailsStartup() {
        assertStartupFails("reporting.jms.ack-queue=", "ackQueue");
    }

    @Test
    void missingZoneFailsStartup() {
        new ApplicationContextRunner().withUserConfiguration(ReportingConfig.class)
                .withBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class))
                .withBean(MQConfigurationProperties.class, MQConfigurationProperties::new)
                .withBean(ReportDeliveryRepository.class, () -> mock(ReportDeliveryRepository.class))
                .withPropertyValues("reporting.run.parallelism=4", "reporting.jms.trigger-queue=T",
                        "reporting.jms.report-queue=R", "reporting.jms.ack-queue=A")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(BindValidationException.class);
                });
    }

    private void assertStartupFails(String property, String field) {
        runner.withPropertyValues(property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(BindValidationException.class);
            assertThat(rootMessage(context.getStartupFailure())).contains(field);
        });
    }

    static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root.getMessage();
    }
}
