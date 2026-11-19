package com.filevault.ai;

import com.filevault.common.ApiException;
import java.io.InputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class DocPilotClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final JsonMapper json;
    private final URI base;
    private final String key;
    private final Duration timeout;

    DocPilotClient(JsonMapper json, @Value("${filevault.ai.url}") URI base,
                   @Value("${filevault.ai.key}") String key,
                   @Value("${filevault.ai.timeout}") Duration timeout) {
        if (!"http".equals(base.getScheme()) || !"127.0.0.1".equals(base.getHost()) || base.getPort() < 1
                || base.getUserInfo() != null || base.getFragment() != null || base.getQuery() != null
                || !base.getPath().matches("/?") || key.length() < 32 || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Invalid FileVault AI loopback configuration or internal key.");
        }
        this.json = json;
        this.base = base;
        this.key = key;
        this.timeout = timeout;
    }

    JsonNode ping() {
        return send("/internal/ping", "GET", HttpRequest.BodyPublishers.noBody(), Map.of());
    }

    JsonNode post(String route, Object payload) {
        return send(route, "POST", HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)),
                Map.of("Content-Type", "application/json"));
    }

    InputStream openStream(String route, Object payload) {
        var request = HttpRequest.newBuilder(base.resolve(route)).timeout(timeout)
                .header("X-DocPilot-Key", key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)));
        if (MDC.get("requestId") != null) request.header("X-Request-Id", MDC.get("requestId"));
        try {
            var result = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (result.statusCode() == 200 && result.headers().firstValue("Content-Type")
                    .orElse("").startsWith("application/x-ndjson")) {
                return result.body();
            }
            try (var body = result.body()) {
                if (result.statusCode() == 404 || result.statusCode() == 409 || result.statusCode() == 429) {
                    var failure = json.readTree(body.readNBytes(4096)).path("code").asText();
                    if (failure.matches("[A-Z_]{3,48}")) {
                        throw new ApiException(HttpStatus.valueOf(result.statusCode()), failure,
                                "DocPilot rejected the stream request.");
                    }
                }
            }
            throw unavailable();
        } catch (java.net.http.HttpTimeoutException expired) {
            throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "DocPilot took too long to respond.");
        } catch (IOException | tools.jackson.core.JacksonException invalidResponse) {
            throw unavailable();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    JsonNode send(String route, String method, HttpRequest.BodyPublisher body, Map<String,String> headers) {
        var request = HttpRequest.newBuilder(base.resolve(route)).timeout(timeout)
                .header("X-DocPilot-Key", key).method(method, body);
        if (MDC.get("requestId") != null) request.header("X-Request-Id", MDC.get("requestId"));
        headers.forEach(request::header);
        var exchange = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        try {
            var response = exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.body().length > 2 * 1024 * 1024) throw unavailable();
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if ((response.statusCode() >= 400 && response.statusCode() < 500 && response.statusCode() != 401)
                        || response.statusCode() == 502 || response.statusCode() == 503 || response.statusCode() == 504) {
                    JsonNode bodyJson = json.readTree(response.body());
                    String code = bodyJson.path("code").asText();
                    if (code.matches("[A-Z_]{3,48}")) {
                        throw new ApiException(HttpStatus.valueOf(response.statusCode()), code, "DocPilot could not process this request.");
                    }
                }
                throw unavailable();
            }
            return json.readTree(response.body());
        } catch (TimeoutException timedOut) {
            exchange.cancel(true);
            throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "DocPilot took too long to respond.");
        } catch (InterruptedException interrupted) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof java.net.http.HttpTimeoutException) {
                throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "DocPilot took too long to respond.");
            }
            throw unavailable();
        } catch (tools.jackson.core.JacksonException invalidResponse) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", "DocPilot is unavailable.");
    }
}
