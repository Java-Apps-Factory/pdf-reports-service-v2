package com.acme.orchestration.reporting.support;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** Test only: one shared IBM MQ developer container (QM1, DEV.QUEUE.1-3) per test JVM. */
public final class MqTestSupport {

    public static final String IMAGE = "icr.io/ibm-messaging/mq:9.3.5.1-r2";
    public static final String TRIGGER_QUEUE = "DEV.QUEUE.1";
    public static final String REPORT_QUEUE = "DEV.QUEUE.2";
    public static final String ACK_QUEUE = "DEV.QUEUE.3";
    private static final String APP_PASSWORD = "passw0rd";
    private static final int PORT = 1414;

    private static GenericContainer<?> container;

    private MqTestSupport() {
    }

    public static synchronized GenericContainer<?> container() {
        if (container == null) {
            container = new GenericContainer<>(DockerImageName.parse(IMAGE))
                    .withEnv("LICENSE", "accept")
                    .withEnv("MQ_QMGR_NAME", "QM1")
                    .withEnv("MQ_APP_PASSWORD", APP_PASSWORD)
                    .withEnv("MQ_ADMIN_PASSWORD", APP_PASSWORD)
                    .withEnv("MQ_ENABLE_EMBEDDED_WEB_SERVER", "false")
                    .withExposedPorts(PORT)
                    .waitingFor(Wait.forLogMessage(".*AMQ5026I.*", 1))
                    .withStartupTimeout(Duration.ofMinutes(5));
            container.start();
        }
        return container;
    }

    /** Points {@code ibm.mq.*} and the reporting queues at the container. */
    public static void register(DynamicPropertyRegistry registry) {
        springProperties().forEach((key, value) -> registry.add(key, () -> value));
    }

    /** A plain MQ connection factory for tests that run without a Spring context. */
    public static javax.jms.ConnectionFactory connectionFactory() {
        try {
            GenericContainer<?> mq = container();
            var factory = new com.ibm.mq.jms.MQConnectionFactory();
            factory.setQueueManager("QM1");
            factory.setChannel("DEV.APP.SVRCONN");
            factory.setHostName(mq.getHost());
            factory.setPort(mq.getMappedPort(PORT));
            factory.setTransportType(com.ibm.msg.client.wmq.WMQConstants.WMQ_CM_CLIENT);
            factory.setStringProperty(com.ibm.msg.client.wmq.WMQConstants.USERID, "app");
            factory.setStringProperty(com.ibm.msg.client.wmq.WMQConstants.PASSWORD, APP_PASSWORD);
            factory.setBooleanProperty(com.ibm.msg.client.wmq.WMQConstants.USER_AUTHENTICATION_MQCSP, true);
            return factory;
        } catch (javax.jms.JMSException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The same properties as a map, e.g. for a second application context started by a test. */
    public static Map<String, String> springProperties() {
        GenericContainer<?> mq = container();
        var properties = new LinkedHashMap<String, String>();
        properties.put("ibm.mq.queue-manager", "QM1");
        properties.put("ibm.mq.channel", "DEV.APP.SVRCONN");
        properties.put("ibm.mq.conn-name", mq.getHost() + "(" + mq.getMappedPort(PORT) + ")");
        properties.put("ibm.mq.user", "app");
        properties.put("ibm.mq.password", APP_PASSWORD);
        properties.put("reporting.jms.trigger-queue", TRIGGER_QUEUE);
        properties.put("reporting.jms.report-queue", REPORT_QUEUE);
        properties.put("reporting.jms.ack-queue", ACK_QUEUE);
        return properties;
    }
}
