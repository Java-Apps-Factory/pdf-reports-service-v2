package com.acme.orchestration.reporting.config;

import com.acme.orchestration.reporting.delivery.ReportDeliveryRepository;
import com.acme.orchestration.reporting.delivery.ReportSender;
import com.acme.orchestration.reporting.exception.ExceptionReportProperties;
import com.ibm.mq.jms.MQConnectionFactory;
import com.ibm.mq.spring.boot.MQConfigurationProperties;
import com.ibm.mq.spring.boot.MQConnectionFactoryCustomizer;
import com.ibm.mq.spring.boot.MQConnectionFactoryFactory;
import java.time.Clock;
import java.util.stream.Collectors;
import javax.annotation.PreDestroy;
import javax.jms.ConnectionFactory;
import javax.jms.Session;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jms.config.DefaultJmsListenerContainerFactory;
import org.springframework.jms.connection.CachingConnectionFactory;
import org.springframework.jms.core.JmsTemplate;

/** Reporting composition root: properties, listener factories, clock and report sender. NFR-6, NFR-9, NFR-10 */
@Configuration
@EnableConfigurationProperties({ReportingProperties.class, ExceptionReportProperties.class})
public class ReportingConfig {

    /** The sender's own connection; not a bean, so Boot's JMS auto-configuration stays as it is (NFR-9). */
    private CachingConnectionFactory senderConnectionFactory;

    /** Clock in the run zone; injected only with {@code @Qualifier("reportingClock")}, never as the app's Clock. */
    @Bean("reportingClock")
    Clock reportingClock(ReportingProperties properties) {
        return Clock.system(properties.getRun().getZone());
    }

    /** Transacted container for report triggers: the trigger is redelivered if the pod dies mid-run (FR-11). */
    @Bean("reportTriggerContainerFactory")
    DefaultJmsListenerContainerFactory reportTriggerContainerFactory(ConnectionFactory connectionFactory) {
        var factory = new DefaultJmsListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setSessionTransacted(true);
        factory.setConcurrency("1");
        return factory;
    }

    /** Auto-acknowledge container for acks and the retry trigger. */
    @Bean("reportingAutoAckContainerFactory")
    DefaultJmsListenerContainerFactory reportingAutoAckContainerFactory(ConnectionFactory connectionFactory) {
        var factory = new DefaultJmsListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setSessionTransacted(false);
        factory.setSessionAcknowledgeMode(Session.AUTO_ACKNOWLEDGE);
        factory.setConcurrency("1");
        return factory;
    }

    /**
     * Builds the sender on a second MQ connection factory from the same {@code ibm.mq} settings, so report sends
     * never join a listener's transaction (NFR-6). Neither the connection factory nor the JmsTemplate is a bean.
     */
    @Bean("reportSender")
    ReportSender reportSender(MQConfigurationProperties mqProperties,
            ObjectProvider<MQConnectionFactoryCustomizer> customizers, ReportDeliveryRepository repository,
            ReportingProperties properties) {
        MQConnectionFactory mqConnectionFactory = new MQConnectionFactoryFactory(mqProperties,
                customizers.orderedStream().collect(Collectors.toList()))
                .createConnectionFactory(MQConnectionFactory.class);
        var caching = new CachingConnectionFactory(mqConnectionFactory);
        caching.setSessionCacheSize(properties.getRun().getParallelism());
        senderConnectionFactory = caching;

        var jmsTemplate = new JmsTemplate(caching);
        jmsTemplate.setExplicitQosEnabled(true);
        jmsTemplate.setDeliveryPersistent(true);
        jmsTemplate.setSessionTransacted(false);
        return new ReportSender(jmsTemplate, repository, properties);
    }

    @PreDestroy
    void closeSenderConnection() {
        if (senderConnectionFactory != null) {
            senderConnectionFactory.destroy();
        }
    }
}
