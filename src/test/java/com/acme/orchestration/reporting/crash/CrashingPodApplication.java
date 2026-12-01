package com.acme.orchestration.reporting.crash;

import com.acme.orchestration.OrchestrationApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** Test only: the "pod" that CrashRecoveryIT starts in a child JVM and kills mid-run. */
public final class CrashingPodApplication {

    private CrashingPodApplication() {
    }

    public static void main(String[] args) {
        new SpringApplicationBuilder(OrchestrationApplication.class, PausingSenderConfig.class).run(args);
    }
}
