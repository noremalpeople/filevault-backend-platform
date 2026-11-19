package com.filevault.ai;

import com.filevault.common.ApiException;
import jakarta.servlet.http.HttpSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.UnaryOperator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiEventStream {
    private static final int MAX_FRAME_BYTES = 256 * 1024;
    private static final Set<String> EVENTS = Set.of("queued", "started", "tool_started", "tool_finished",
            "retrieval_started", "retrieval_finished", "evidence_check", "composing", "answer", "complete", "error");
    private final Semaphore connections = new Semaphore(12);
    private final DocPilotClient client;
    private final JsonMapper json;

    AiEventStream(DocPilotClient client, JsonMapper json) {
        this.client = client;
        this.json = json;
    }

    ResponseEntity<StreamingResponseBody> relay(String route, Map<String,Object> payload, HttpSession session,
                                                UnaryOperator<JsonNode> authorizeAnswer) {
        return ResponseEntity.ok().header("Content-Type", "text/event-stream;charset=UTF-8")
                .header("Cache-Control", "no-store").header("X-Accel-Buffering", "no").body(output -> {
                    if (!connections.tryAcquire()) {
                        output.write(error("AI_BUSY"));
                        return;
                    }
                    try (var input = new java.io.BufferedInputStream(client.openStream(route, payload))) {
                        int previous = 0;
                        while (true) {
                            var bytes = line(input);
                            if (bytes == null) break;
                            session.getCreationTime(); // Detect an invalidated servlet session while connected.
                            var frame = json.readTree(bytes);
                            String event = frame.path("event").asText();
                            if (event.equals("heartbeat")) {
                                output.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                            } else {
                                int id = frame.path("id").asInt();
                                if (!EVENTS.contains(event) || id <= previous || id > 128) {
                                    output.write(error("INVALID_STREAM_FRAME"));
                                    break;
                                }
                                previous = id;
                                JsonNode data = frame.path("data");
                                if (event.equals("answer")) data = authorizeAnswer.apply(data);
                                output.write(("id: " + id + "\nevent: " + event + "\ndata: "
                                        + json.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
                            }
                            output.flush();
                        }
                    } catch (ApiException rejected) {
                        output.write(error(rejected.code()));
                    } catch (org.springframework.dao.DataAccessException unavailable) {
                        output.write(error("AI_UNAVAILABLE"));
                    } catch (IllegalStateException expired) {
                        output.write(error("UNAUTHENTICATED"));
                    } catch (tools.jackson.core.JacksonException invalid) {
                        output.write(error("INVALID_STREAM_FRAME"));
                    } finally {
                        connections.release();
                    }
                });
    }

    private byte[] error(String code) {
        return ("event: error\ndata: " + json.writeValueAsString(Map.of("code", code)) + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] line(InputStream input) throws IOException {
        var output = new ByteArrayOutputStream();
        for (int next; (next = input.read()) != -1;) {
            if (next == '\n') return output.toByteArray();
            if (output.size() >= MAX_FRAME_BYTES) {
                throw new ApiException(org.springframework.http.HttpStatus.BAD_GATEWAY, "INVALID_STREAM_FRAME",
                        "DocPilot returned an oversized event.");
            }
            output.write(next);
        }
        return null;
    }
}
