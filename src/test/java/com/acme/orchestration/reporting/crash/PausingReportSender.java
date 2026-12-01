package com.acme.orchestration.reporting.crash;

import com.acme.orchestration.reporting.config.ReportingProperties;
import com.acme.orchestration.reporting.delivery.ReportDelivery;
import com.acme.orchestration.reporting.delivery.ReportDeliveryRepository;
import com.acme.orchestration.reporting.delivery.ReportSender;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jms.core.JmsTemplate;

/** Test only: a ReportSender that blocks forever after N successful sends, so the test can kill the pod mid-run. */
public class PausingReportSender extends ReportSender {

    private final int pauseAfterSends;
    private final AtomicInteger sent = new AtomicInteger();
    private final CountDownLatch never = new CountDownLatch(1);

    public PausingReportSender(JmsTemplate jmsTemplate, ReportDeliveryRepository repository,
            ReportingProperties properties, int pauseAfterSends) {
        super(jmsTemplate, repository, properties);
        this.pauseAfterSends = pauseAfterSends;
    }

    @Override
    public Outcome claimAndSend(ReportDelivery delivery, byte[] pdf) {
        Outcome outcome = super.claimAndSend(delivery, pdf);
        if (outcome == Outcome.SENT && sent.incrementAndGet() >= pauseAfterSends) {
            System.out.println("PAUSED after " + sent.get() + " sends");
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return outcome;
    }
}
