package com.acme.orchestration.reporting.delivery;

import javax.jms.Message;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

/** Starts one retry pass for every report type on a REPORT_RETRY trigger message. FR-9 */
@Component
class RetryTriggerListener {

    private final DeliveryRetryService retryService;

    RetryTriggerListener(DeliveryRetryService retryService) {
        this.retryService = retryService;
    }

    /** The body is ignored; a lost retry trigger is covered by the next one. */
    @JmsListener(destination = "${reporting.jms.trigger-queue}", selector = "${reporting.jms.retry-selector}",
            containerFactory = "reportingAutoAckContainerFactory")
    void onRetryTrigger(Message message) {
        retryService.run();
    }
}
