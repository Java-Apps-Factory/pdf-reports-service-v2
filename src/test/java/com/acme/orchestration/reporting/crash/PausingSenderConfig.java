package com.acme.orchestration.reporting.crash;

import com.acme.orchestration.reporting.config.ReportingProperties;
import com.acme.orchestration.reporting.delivery.ReportDeliveryRepository;
import com.acme.orchestration.reporting.delivery.ReportSender;
import com.ibm.mq.jms.MQConnectionFactory;
import com.ibm.mq.spring.boot.MQConfigurationProperties;
import com.ibm.mq.spring.boot.MQConnectionFactoryFactory;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.jms.connection.CachingConnectionFactory;
import org.springframework.jms.core.JmsTemplate;

/**
 * Test only: overrides the {@code reportSender} bean with a {@link PausingReportSender} on its own connection, built
 * like the production one. Needs {@code spring.main.allow-bean-definition-overriding=true}. Not annotated, so
 * component scanning never picks it up.
 */
public class PausingSenderConfig {

    @Bean("reportSender")
    ReportSender reportSender(MQConfigurationProperties mqProperties, ReportDeliveryRepository repository,
            ReportingProperties properties, @Value("${test.pause-after-sends}") int pauseAfterSends) {
        MQConnectionFactory mq = new MQConnectionFactoryFactory(mqProperties, List.of())
                .createConnectionFactory(MQConnectionFactory.class);
        var jmsTemplate = new JmsTemplate(new CachingConnectionFactory(mq));
        jmsTemplate.setExplicitQosEnabled(true);
        jmsTemplate.setDeliveryPersistent(true);
        return new PausingReportSender(jmsTemplate, repository, properties, pauseAfterSends);
    }
}
