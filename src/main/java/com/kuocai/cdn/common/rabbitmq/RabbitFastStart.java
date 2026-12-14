package com.kuocai.cdn.common.rabbitmq;

import com.rabbitmq.client.ConnectionFactory;

/** Optional log transport only. Business messaging is managed by Spring. */
public final class RabbitFastStart {
    private RabbitFastStart() {}

    public static ConnectionFactory getConnectionFactory() {
        if (!"true".equalsIgnoreCase(System.getenv("RABBITMQ_LOG_ENABLED"))) return null;
        String host = required("RABBITMQ_HOST");
        String user = required("RABBITMQ_USERNAME");
        String secret = required("RABBITMQ_PASSWORD");
        String port = System.getenv("RABBITMQ_PORT");
        String vhost = System.getenv("RABBITMQ_VHOST");
        int number = port == null ? 5672 : Integer.parseInt(port);
        if (number < 1 || number > 65535) throw new IllegalArgumentException("Invalid port");
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(host);
        factory.setPort(number);
        factory.setUsername(user);
        factory.setPassword(secret);
        factory.setVirtualHost(vhost == null || vhost.isEmpty() ? "/" : vhost);
        factory.setConnectionTimeout(3000);
        factory.setHandshakeTimeout(3000);
        factory.setShutdownTimeout(3000);
        factory.setAutomaticRecoveryEnabled(true);
        return factory;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }
}
