package com.acme.orchestration.reporting.delivery;

import com.acme.orchestration.reporting.config.ReportingProperties;
import com.acme.orchestration.reporting.support.LogEvents;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.jms.BytesMessage;
import javax.jms.JMSException;
import javax.jms.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jms.JmsException;
import org.springframework.jms.core.JmsTemplate;

/** The only send path: size check, claim, send the PDF, record the attempt. FR-6, FR-7, FR-12, NFR-6 */
public class ReportSender {

    private static final Logger log = LoggerFactory.getLogger(ReportSender.class);

    static final String CONTENT_TYPE = "application/pdf";
    static final String SCHEMA_VERSION = "1.0";

    /** Result of one {@link #claimAndSend} call. FR-6, FR-7, FR-12 */
    public enum Outcome {
        SENT, SKIPPED, SIZE_EXCEEDED, SEND_FAILED
    }

    private final JmsTemplate jmsTemplate;
    private final ReportDeliveryRepository repository;
    private final int maxMessageBytes;
    private final String reportQueue;
    private final String ackQueue;

    /** Takes a JmsTemplate on the sender's own connection factory, never the listeners' one (NFR-6). */
    public ReportSender(JmsTemplate jmsTemplate, ReportDeliveryRepository repository,
            ReportingProperties properties) {
        this.jmsTemplate = jmsTemplate;
        this.repository = repository;
        this.maxMessageBytes = properties.getDelivery().getMaxMessageBytes();
        this.reportQueue = properties.getJms().getReportQueue();
        this.ackQueue = properties.getJms().getAckQueue();
    }

    /** Sends the delivery's PDF once, unless it is too large or another sender already claimed the row. */
    public Outcome claimAndSend(ReportDelivery delivery, byte[] pdf) {
        if (pdf.length > maxMessageBytes) {
            repository.markSizeExceeded(delivery.getDeliveryId(),
                    "PDF of " + pdf.length + " bytes exceeds max-message-bytes " + maxMessageBytes);
            log.error("event={} reportType={} reportId={} runDate={} runSeq={} deliveryId={} pdfBytes={} maxBytes={}",
                    LogEvents.RPT_SIZE_EXCEEDED, delivery.getReportType(), delivery.getReportId(),
                    delivery.getRunDate(), delivery.getRunSeq(), delivery.getDeliveryId(), pdf.length,
                    maxMessageBytes);
            return Outcome.SIZE_EXCEEDED;
        }
        if (!repository.claim(delivery.getDeliveryId(), delivery.getVersion())) {
            log.info("event={} reportType={} reportId={} runDate={} runSeq={} deliveryId={}",
                    LogEvents.RPT_SEND_SKIPPED, delivery.getReportType(), delivery.getReportId(),
                    delivery.getRunDate(), delivery.getRunSeq(), delivery.getDeliveryId());
            return Outcome.SKIPPED;
        }
        int attemptNo = delivery.getAttemptCount() + 1;
        String correlationId = delivery.getReportId() + "-" + delivery.getRunSeq() + "-" + attemptNo;
        try {
            String jmsMessageId = send(delivery, pdf, attemptNo, correlationId);
            repository.insertAttempt(delivery, attemptNo, correlationId, jmsMessageId, DeliveryStatus.SENT, null);
            return Outcome.SENT;
        } catch (JmsException e) {
            String error = e.getClass().getSimpleName() + ": " + e.getMessage();
            repository.markSendFailed(delivery.getDeliveryId(), error);
            repository.insertAttempt(delivery, attemptNo, correlationId, null, DeliveryStatus.SEND_FAILED, error);
            log.error("event={} reportType={} reportId={} runDate={} runSeq={} deliveryId={} correlationId={}",
                    LogEvents.RPT_SEND_FAILED, delivery.getReportType(), delivery.getReportId(),
                    delivery.getRunDate(), delivery.getRunSeq(), delivery.getDeliveryId(), correlationId, e);
            return Outcome.SEND_FAILED;
        }
    }

    /** Sends the message and returns its JMS message ID, read after send returns. */
    private String send(ReportDelivery delivery, byte[] pdf, int attemptNo, String correlationId) {
        var sent = new AtomicReference<Message>();
        jmsTemplate.send(reportQueue, session -> {
            BytesMessage message = session.createBytesMessage();
            message.writeBytes(pdf);
            message.setJMSCorrelationID(correlationId);
            message.setJMSReplyTo(session.createQueue(ackQueue));
            message.setStringProperty("reportType", delivery.getReportType());
            message.setStringProperty("reportId", delivery.getReportId());
            message.setIntProperty("reportVersion", delivery.getRunSeq());
            message.setStringProperty("reportDate", delivery.getRunDate().toString());
            message.setStringProperty("groupKey", delivery.getGroupKey());
            message.setIntProperty("itemCount", delivery.getItemCount());
            message.setIntProperty("attemptNo", attemptNo);
            message.setStringProperty("sha256", delivery.getPdfSha256());
            message.setStringProperty("contentType", CONTENT_TYPE);
            message.setStringProperty("schemaVersion", SCHEMA_VERSION);
            for (Map.Entry<String, String> attribute : delivery.getGroupAttributes().entrySet()) {
                message.setStringProperty(attribute.getKey(), attribute.getValue());
            }
            sent.set(message);
            return message;
        });
        try {
            return sent.get().getJMSMessageID();
        } catch (JMSException e) {
            // The message is already on the queue; without its ID, acks still match by correlation ID.
            return null;
        }
    }
}
