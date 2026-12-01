package com.acme.orchestration.reporting.exception;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** Test only: exception report properties bound from the real application.yml, plus row factories. */
final class ExceptionTestFixtures {

    private ExceptionTestFixtures() {
    }

    /** Binds {@code reporting.exception} from application.yml, with optional overrides on top. */
    static ExceptionReportProperties properties(Map<String, Object> overrides) {
        try {
            var environment = new StandardEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("overrides", overrides));
            new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                    .forEach(environment.getPropertySources()::addLast);
            return new Binder(ConfigurationPropertySources.get(environment))
                    .bind("reporting.exception", ExceptionReportProperties.class).get();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static ExceptionReportProperties properties() {
        return properties(Map.of());
    }

    static ReportableException row(String court, String fips, String section, String orderId) {
        return new ReportableException(court, fips, section, orderId, "CI-" + orderId, "SUB", "E-400",
                "Business rule failed for " + orderId, "corr-" + orderId);
    }
}
