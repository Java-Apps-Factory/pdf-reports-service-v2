package com.acme.orchestration.reporting.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.acme.orchestration.reporting.config.ReportingConfig;
import com.acme.orchestration.reporting.exception.ExceptionReportProperties.Labels;
import java.time.Duration;
import com.acme.orchestration.reporting.delivery.ReportDeliveryRepository;
import com.ibm.mq.spring.boot.MQConfigurationProperties;
import javax.jms.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ExceptionReportPropertiesTest {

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
            ExceptionReportProperties p = context.getBean(ExceptionReportProperties.class);
            assertThat(p.getResolution().getCaseItemTable()).isEqualTo("ORD.CASE_ITEM");
            assertThat(p.getResolution().getResolvedCaseItemStatuses()).containsExactly("COMPLETED");
            assertThat(p.getResolution().getSettleWindow()).isEqualTo(Duration.ofMinutes(15));
            assertThat(p.getResolution().getChunkSize()).isEqualTo(500);
            assertThat(p.getCodeSectionOrder()).isEmpty();
            assertThat(p.getLabels().getCourtTypes()).containsOnlyKeys("G", "J", "C");

            Labels d = p.getLabels().getDefaultLabels();
            assertThat(d.getTitle()).isEqualTo("Exception Report");
            assertThat(d.getCourtType()).isEqualTo("Court Type");
            assertThat(d.getFips()).isEqualTo("FIPS");
            assertThat(d.getReportDate()).isEqualTo("Report date");
            assertThat(d.getVersion()).isEqualTo("Version");
            assertThat(d.getTotal()).isEqualTo("Open exceptions");
            assertThat(d.getSummarySection()).isEqualTo("Code section");
            assertThat(d.getSummaryCount()).isEqualTo("Exceptions");
            assertThat(d.getSectionHeading()).isEqualTo("Code section: {code} ({count})");
            assertThat(d.getOrderId()).isEqualTo("Order ID");
            assertThat(d.getCaseItemId()).isEqualTo("Case Item ID");
            assertThat(d.getSubsystem()).isEqualTo("Subsystem");
            assertThat(d.getErrorCode()).isEqualTo("Error Code");
            assertThat(d.getMessage()).isEqualTo("Message");
            assertThat(d.getCorrelationId()).isEqualTo("Correlation ID");
            assertThat(d.getPage()).isEqualTo("Page {page} of {pages}");
            assertThat(d.getGenerated()).isEqualTo("Generated");
        });
    }

    @Test
    void codeSectionOrderBinds() {
        runner.withPropertyValues("reporting.exception.code-section-order=B-2,A-1").run(context -> assertThat(
                context.getBean(ExceptionReportProperties.class).getCodeSectionOrder()).containsExactly("B-2", "A-1"));
    }

    @Test
    void courtTypesGetOwnTitleAndDefaultsElsewhere() {
        runner.run(context -> {
            ExceptionReportProperties p = context.getBean(ExceptionReportProperties.class);
            assertThat(p.labelsFor("G").getTitle()).isEqualTo("General District Court Exception Report");
            assertThat(p.labelsFor("J").getTitle())
                    .isEqualTo("Juvenile and Domestic Relations District Court Exception Report");
            assertThat(p.labelsFor("C").getTitle()).isEqualTo("Circuit Court Exception Report");
            for (String code : new String[] {"G", "J", "C"}) {
                Labels l = p.labelsFor(code);
                assertThat(p.hasLabels(code)).isTrue();
                assertThat(l.getOrderId()).isEqualTo("Order ID");
                assertThat(l.getFips()).isEqualTo("FIPS");
                assertThat(l.getSectionHeading()).isEqualTo("Code section: {code} ({count})");
                assertThat(l.getPage()).isEqualTo("Page {page} of {pages}");
                assertThat(l.getGenerated()).isEqualTo("Generated");
            }
        });
    }

    @Test
    void unknownCourtTypeGetsDefaults() {
        runner.run(context -> {
            ExceptionReportProperties p = context.getBean(ExceptionReportProperties.class);
            assertThat(p.labelsFor("X")).isSameAs(p.getLabels().getDefaultLabels());
            assertThat(p.labelsFor("X").getTitle()).isEqualTo("Exception Report");
            assertThat(p.hasLabels("X")).isFalse();
        });
    }

    @Test
    void courtTypeKeysKeepCase() {
        runner.withPropertyValues("reporting.exception.labels.court-types.[g].title=Lower g")
                .run(context -> {
                    ExceptionReportProperties p = context.getBean(ExceptionReportProperties.class);
                    assertThat(p.labelsFor("g").getTitle()).isEqualTo("Lower g");
                    assertThat(p.labelsFor("G").getTitle()).isEqualTo("General District Court Exception Report");
                });
    }

    @Test
    void courtTypeCanOverrideAnyLabel() {
        runner.withPropertyValues("reporting.exception.labels.court-types.[C].fips=Locality")
                .run(context -> {
                    Labels c = context.getBean(ExceptionReportProperties.class).labelsFor("C");
                    assertThat(c.getFips()).isEqualTo("Locality");
                    assertThat(c.getTitle()).isEqualTo("Circuit Court Exception Report");
                });
    }

    @Test
    void emptyResolvedStatusesFailsStartup() {
        assertStartupFails("reporting.exception.resolution.resolved-case-item-statuses=", "resolvedCaseItemStatuses");
    }

    @Test
    void blankDefaultLabelFailsStartup() {
        assertStartupFails("reporting.exception.labels.default-labels.title=", "defaultLabelsComplete");
    }

    @Test
    void blankLabelsAreListed() {
        runner.withPropertyValues("reporting.exception.labels.default-labels.title= ",
                "reporting.exception.labels.default-labels.order-id=").run(context -> {
                    assertThat(context).hasFailed();
                });
        var labels = new Labels("t", "", "f", "r", "v", "tot", "s", "c", "h", "o", "ci", "sub", "e", "m", "corr",
                "p", null);
        assertThat(labels.blankLabels()).containsExactly("court-type", "generated");
    }

    @Test
    void caseItemTableWithoutSchemaFailsStartup() {
        assertStartupFails("reporting.exception.resolution.case-item-table=CASE_ITEM", "caseItemTable");
    }

    @Test
    void chunkSizeZeroFailsStartup() {
        assertStartupFails("reporting.exception.resolution.chunk-size=0", "chunkSize");
    }

    private void assertStartupFails(String property, String field) {
        runner.withPropertyValues(property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(BindValidationException.class);
            Throwable root = context.getStartupFailure();
            while (root.getCause() != null) {
                root = root.getCause();
            }
            assertThat(root.getMessage()).contains(field);
        });
    }
}
