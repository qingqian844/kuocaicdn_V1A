package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.net.ssl.HttpsURLConnection;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

@Service
public class CaddyProvisioningService {

    private final String adminUrl;
    private final String upstream;
    private final String minioEndpoint;
    private final String minioBucket;
    @Value("${installation.id:}") private String installationId = "";

    public CaddyProvisioningService(@Value("${caddy.admin-url:http://caddy:2019}") String adminUrl,
                                    @Value("${caddy.upstream:app:8000}") String upstream,
                                    @Value("${minio.endpoint}") String minioEndpoint,
                                    @Value("${minio.bucketName:uploads}") String minioBucket) {
        this.adminUrl = trimSlash(adminUrl);
        this.upstream = upstream;
        this.minioEndpoint = trimSlash(minioEndpoint);
        this.minioBucket = minioBucket;
    }

    public void provision(String domain) throws BusinessException {
        String caddyfile = buildCaddyfile(domain);
        String adapted = post(adminUrl + "/adapt?adapter=caddyfile", "text/caddyfile", caddyfile);
        JSONObject payload = JSON.parseObject(adapted);
        if (payload.containsKey("result") && payload.get("result") instanceof JSONObject) {
            payload = payload.getJSONObject("result");
        }
        post(adminUrl + "/load", "application/json", payload.toJSONString());
    }

    // Correlate a managed proxy check to this process without exposing an instance identifier on every health request.
    private static final java.util.concurrent.ConcurrentMap<String,String> pending =
            new java.util.concurrent.ConcurrentHashMap<>();
    public static final String CHALLENGE = "X-Kuocai-Setup-Check";
    public static final String ANSWER = "X-Kuocai-Setup-Reply";
    private static final java.util.regex.Pattern UP = java.util.regex.Pattern.compile(
            "[ \\r\\n\\t]*\\{[ \\r\\n\\t]*\"status\"[ \\r\\n\\t]*:[ \\r\\n\\t]*\"UP\"[ \\r\\n\\t]*\\}[ \\r\\n\\t]*");

    /** Only the first request for an active local check receives a correlated answer. */
    public static String respondToHealthCheck(String challenge) {
        if (challenge == null || challenge.length() != 36) return null;
        return pending.remove(challenge);
    }

    public boolean waitForHttps(String domain, int timeoutSeconds) {
        if (timeoutSeconds <= 0) return false;
        long started = System.nanoTime(), limit = java.util.concurrent.TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (!Thread.currentThread().isInterrupted()) {
            long remaining = limit - (System.nanoTime() - started);
            if (remaining <= 0) return false;
            try {
                HttpsURLConnection connection = (HttpsURLConnection) new URL("https://" + domain + "/health").openConnection();
                int timeout = (int) Math.min(4000L, Math.max(1L, remaining / 1000000L));
                if (probe(connection, timeout) && System.nanoTime() - started < limit
                        && !Thread.currentThread().isInterrupted()) return true;
            } catch (Exception ignored) {
                // Issuance and DNS propagation may take several attempts. Never log proxy response bodies.
            }
            try {
                remaining = limit - (System.nanoTime() - started);
                if (remaining <= 0) return false;
                Thread.sleep(Math.min(2000L, Math.max(1L, remaining / 1000000L)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    boolean probe(HttpsURLConnection connection, int timeout) throws java.io.IOException {
        String challenge = java.util.UUID.randomUUID().toString();
        String expected = java.util.UUID.randomUUID().toString();
        try {
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Cache-Control", "no-store");
            // A configured installation ID can represent several app instances behind one proxy.
            if (installationId.isEmpty()) {
                if (pending.putIfAbsent(challenge, expected) != null) return false;
                connection.setRequestProperty(CHALLENGE, challenge);
            }
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return false;
            String mime = connection.getContentType();
            if (mime == null || !"application/json".equalsIgnoreCase(mime.split(";", 2)[0].trim())) return false;
            if (installationId.isEmpty() && (!expected.equals(connection.getHeaderField(ANSWER))
                    || pending.containsKey(challenge))) return false;
            if (connection.getContentLengthLong() > 4096) return false;
            return healthResponseMatches(connection.getHeaderField("X-Kuocai-Installation"), readHealth(connection.getInputStream()));
        } finally {
            pending.remove(challenge, expected);
            connection.disconnect();
        }
    }

    boolean healthResponseMatches(String remoteInstallationId, String body) {
        return (installationId.isEmpty() || installationId.equals(remoteInstallationId))
                && body != null && body.length() <= 4096 && UP.matcher(body).matches();
    }

    private String readHealth(InputStream input) throws java.io.IOException {
        try (InputStream stream = input; ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] bytes = new byte[1024];
            int count;
            while ((count = stream.read(bytes)) != -1) {
                if (buffer.size() + count > 4096) return "";
                buffer.write(bytes, 0, count);
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }


    String buildCaddyfile(String domain) {
        return "{\n"
                + "  admin 0.0.0.0:2019\n"
                + "}\n\n"
                + domain + " {\n"
                + "  encode gzip zstd\n"
                + "  handle /" + minioBucket + "/* {\n"
                + "    reverse_proxy " + minioEndpoint + "\n"
                + "  }\n"
                + "  handle {\n"
                + "    reverse_proxy " + upstream + "\n"
                + "  }\n"
                + "}\n\n"
                + ":80 {\n"
                + "  handle /" + minioBucket + "/* {\n"
                + "    reverse_proxy " + minioEndpoint + "\n"
                + "  }\n"
                + "  handle {\n"
                + "    reverse_proxy " + upstream + "\n"
                + "  }\n"
                + "}\n";
    }

    private String post(String target, String contentType, String body) throws BusinessException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(target).openConnection();
            connection.setRequestMethod("POST");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", contentType);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(bytes);
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new BusinessException("Caddy 配置未通过，HTTP " + status);
            }
            return read(connection.getInputStream());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("无法确认 Caddy 配置，请核对代理服务状态");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private String read(InputStream stream) throws Exception {
        if (stream == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line);
            }
        }
        return text.toString();
    }

    private static String trimSlash(String value) {
        String result = value == null ? "" : value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
