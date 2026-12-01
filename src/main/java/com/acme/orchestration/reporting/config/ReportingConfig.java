package com.acme.orchestration.reporting.config;

import com.acme.orchestration.reporting.exception.ExceptionReportProperties;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Composition root of the reporting feature: properties and the qualified reporting clock. NFR-9, NFR-10 */
@Configuration
@EnableConfigurationProperties({ReportingProperties.class, ExceptionReportProperties.class})
public class ReportingConfig {

    /** Clock in the run zone; injected only with {@code @Qualifier("reportingClock")}, never as the app's Clock. */
    @Bean("reportingClock")
    Clock reportingClock(ReportingProperties properties) {
        return Clock.system(properties.getRun().getZone());
    }
}
