package com.acme.orchestration.reporting.delivery;

import com.acme.orchestration.reporting.config.ReportingProperties;
import com.acme.orchestration.reporting.support.LogEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Times out unacked sends, then resends or permanently fails retryable deliveries of all report types. FR-9, FR-12 */
@Service
class DeliveryRetryService {

    private static final Logger log = LoggerFactory.getLogger(DeliveryRetryService.class);

    private final ReportDeliveryRepository repository;
    private final ReportSender sender;
    private final int ackTimeoutMinutes;
    private final int maxAttempts;

    DeliveryRetryService(ReportDeliveryRepository repository, ReportSender sender, ReportingProperties properties) {
        this.repository = repository;
        this.sender = sender;
        this.ackTimeoutMinutes = Math.toIntExact(properties.getDelivery().getAckTimeout().toMinutes());
        this.maxAttempts = properties.getDelivery().getMaxAttempts();
    }

    /** One retry pass (design §8.4); a failing row is logged and the pass continues. */
    void run() {
        repository.markTimedOut(ackTimeoutMinutes);
        for (ReportDelivery delivery : repository.findRetryCandidates()) {
            try {
                if (delivery.getAttemptCount() >= maxAttempts) {
                    if (repository.markFailedPermanent(delivery.getDeliveryId(), delivery.getVersion())) {
                        log.error("event={} reportType={} reportId={} runDate={} runSeq={} deliveryId={} attempts={}",
                                LogEvents.RPT_DELIVERY_FAILED_PERMANENT, delivery.getReportType(),
                                delivery.getReportId(), delivery.getRunDate(), delivery.getRunSeq(),
                                delivery.getDeliveryId(), delivery.getAttemptCount());
                    }
                } else {
                    sender.claimAndSend(delivery, repository.loadPdf(delivery.getDeliveryId()));
                }
            } catch (Exception e) {
                log.error("event={} reportType={} reportId={} runDate={} runSeq={} deliveryId={}",
                        LogEvents.RPT_SEND_FAILED, delivery.getReportType(), delivery.getReportId(),
                        delivery.getRunDate(), delivery.getRunSeq(), delivery.getDeliveryId(), e);
            }
        }
    }
}
