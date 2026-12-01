package com.acme.orchestration.reporting.delivery;

import com.acme.orchestration.reporting.support.LogEvents;
import java.util.Optional;
import javax.jms.JMSException;
import javax.jms.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

/** Matches Report App acks to delivery attempts and moves the delivery to ACKED or NACKED. FR-8, FR-13, NFR-4 */
@Component
class AckListener {

    private static final Logger log = LoggerFactory.getLogger(AckListener.class);

    static final String ACK_STATUS_PROPERTY = "ackStatus";
    static final String REASON_PROPERTY = "reason";
    static final String SUCCESS = "SUCCESS";

    private final ReportDeliveryRepository repository;

    AckListener(ReportDeliveryRepository repository) {
        this.repository = repository;
    }

    /** Finds the attempt by correlation ID, else by sent message ID (MQ-style reply); non-SUCCESS means failure. */
    @JmsListener(destination = "${reporting.jms.ack-queue}", containerFactory = "reportingAutoAckContainerFactory")
    void onAck(Message message) throws JMSException {
        String correlationId = message.getJMSCorrelationID();
        boolean success = SUCCESS.equals(message.getStringProperty(ACK_STATUS_PROPERTY));
        String reason = message.getStringProperty(REASON_PROPERTY);

        Optional<DeliveryAttempt> found = correlationId == null ? Optional.empty()
                : repository.findAttemptByCorrelationId(correlationId)
                        .or(() -> repository.findAttemptByMessageId(correlationId));
        if (found.isEmpty()) {
            log.warn("event={} reportType={} correlationId={} ackStatus={}", LogEvents.RPT_ACK_UNKNOWN, "unknown",
                    correlationId, message.getStringProperty(ACK_STATUS_PROPERTY));
            return;
        }
        DeliveryAttempt attempt = found.get();
        repository.recordAck(attempt.getAttemptId(), success, reason);
        boolean updated = success
                ? repository.markAcked(attempt.getDeliveryId(), attempt.getRunSeq(), reason)
                : repository.markNacked(attempt.getDeliveryId(), attempt.getRunSeq(), reason);
        if (!updated) {
            log.info("event={} reportType={} correlationId={} deliveryId={} runSeq={} ackStatus={}",
                    LogEvents.RPT_ACK_STALE, reportType(attempt), attempt.getCorrelationId(), attempt.getDeliveryId(),
                    attempt.getRunSeq(), success ? SUCCESS : "FAILURE");
        }
    }

    /** The correlation ID starts with the reportId, which starts with the report type ({@code [A-Z0-9_]}, no '-'). */
    private static String reportType(DeliveryAttempt attempt) {
        String correlationId = attempt.getCorrelationId();
        int dash = correlationId.indexOf('-');
        return dash > 0 ? correlationId.substring(0, dash) : "unknown";
    }
}
