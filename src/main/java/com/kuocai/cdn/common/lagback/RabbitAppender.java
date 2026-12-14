package com.kuocai.cdn.common.lagback;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.common.rabbitmq.RabbitFastStart;
import com.kuocai.cdn.util.TraceIdUtil;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.MessageProperties;
import lombok.Getter;
import lombok.Setter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeoutException;

public class RabbitAppender extends AppenderBase<ILoggingEvent> {
    @Getter
    @Setter
    private String profile = "dev";

    private Connection connection;
    private Channel channel;

    @Override
    public synchronized void start() {
        if (isStarted()) return;
        try {
            ConnectionFactory factory = RabbitFastStart.getConnectionFactory();
            if (factory != null) connection = factory.newConnection();
        } catch (IOException | TimeoutException | RuntimeException unavailable) {
            addWarn("Optional RabbitMQ logging unavailable. Local appenders remain active.");
        }
        super.start();
    }

    @Override
    public synchronized void stop() {
        super.stop();
        Channel oldChannel = channel;
        Connection oldConnection = connection;
        channel = null;
        connection = null;
        try {
            if (oldChannel != null && oldChannel.isOpen()) oldChannel.close();
        } catch (IOException | TimeoutException | RuntimeException ignored) {
            // Always close the connection, even if the channel already closed.
        } finally {
            try {
                if (oldConnection != null) oldConnection.close(3000);
            } catch (IOException | RuntimeException ignored) {
                // Shutdown remains idempotent even during reconnection.
            }
        }
    }

    private void send(String message) {
        try {
            if (connection == null || !connection.isOpen()) return;
            if (channel == null || !channel.isOpen()) channel = connection.createChannel();
            if (channel != null) channel.basicPublish("boot.direct", "direct.logs",
                    MessageProperties.PERSISTENT_TEXT_PLAIN, message.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException ignored) {
            // Optional transport failures must not disrupt local file logging.
        }
    }

    private JSONArray getCallerData(StackTraceElement[] callerData) {
        JSONArray callerDataArray = new JSONArray();
        if (callerData != null) {
            for (StackTraceElement element : callerData) {
                JSONObject callerDataObj = new JSONObject();
                callerDataObj.put("class", element.getClassName());
                callerDataObj.put("method", element.getMethodName());
                callerDataObj.put("file", element.getFileName());
                callerDataObj.put("line", element.getLineNumber());
                callerDataArray.add(callerDataObj);
            }
        }
        return callerDataArray;
    }

    private JSONObject getThrowableProxy(IThrowableProxy throwableProxy) {
        JSONObject throwableProxyObj = new JSONObject();
        if (throwableProxy != null) {
            throwableProxyObj.put("className", throwableProxy.getClassName());
            throwableProxyObj.put("message", throwableProxy.getMessage());
            IThrowableProxy[] suppressed = throwableProxy.getSuppressed();
            if (suppressed != null) {
                JSONObject[] suppressedObj = new JSONObject[suppressed.length];
                for (int i = 0; i < suppressed.length; i++) {
                    IThrowableProxy suppressedProxy = suppressed[i];
                    JSONObject suppressedProxyObj = new JSONObject();
                    suppressedProxyObj.put("className", suppressedProxy.getClassName());
                    suppressedProxyObj.put("message", suppressedProxy.getMessage());
                    suppressedObj[i] = suppressedProxyObj;
                }
                throwableProxyObj.put("suppressed", suppressedObj);
            }
        }
        return throwableProxyObj;
    }

    @Override
    protected void append(ILoggingEvent iLoggingEvent) {
        if (connection == null || !connection.isOpen()) return;
        Map<String, String> mdcMap = iLoggingEvent.getMDCPropertyMap();
        String requestId = null;
        if (mdcMap != null) {
            requestId = mdcMap.get(TraceIdUtil.KEY);
        }
        JSONObject jsonObject = new JSONObject();
        jsonObject.put("level", iLoggingEvent.getLevel().toString());
        jsonObject.put("logger", iLoggingEvent.getLoggerName());
        jsonObject.put("traceId", requestId);
        jsonObject.put("thread", iLoggingEvent.getThreadName());
        jsonObject.put("message", iLoggingEvent.getFormattedMessage());
        jsonObject.put("timestamp", iLoggingEvent.getTimeStamp());
        jsonObject.put("callerData", getCallerData(iLoggingEvent.getCallerData()));
        jsonObject.put("throwableProxy", getThrowableProxy(iLoggingEvent.getThrowableProxy()));
        send(jsonObject.toJSONString());
    }
}
