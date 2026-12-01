package com.acme.orchestration.reporting.testreport;

import com.acme.orchestration.reporting.core.ReportDefinition;
import org.springframework.context.annotation.Bean;

/**
 * Test only: registers {@link TestReport}. Deliberately not annotated, so component scanning never picks it up;
 * a test adds it to its context explicitly.
 */
public class TestReportConfig {

    @Bean
    ReportDefinition testReport() {
        return new TestReport();
    }
}
