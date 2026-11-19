package com.filevault.ai;

import com.filevault.common.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpSession;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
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
            "retrieval_started", "retrieval_finished", "evidence_check", "composing", "answer", "error");
    private static final Set<String> TOOLS = Set.of("list_authorized_documents","search_documents",
            "read_document_chunk","summarize_document","compare_documents","screen_question_evidence","external_model");
    private final Semaphore connections = new Semaphore(12);
    private final Set<AiStreamJournal.Key> collectors = new HashSet<>();
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.concurrent.ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
    private final DocPilotClient client;
    private final AiStreamJournal journal;
    private final JsonMapper json;
    private final MeterRegistry metrics;

    AiEventStream(DocPilotClient client, AiStreamJournal journal, JsonMapper json, MeterRegistry metrics) {
        this.client = client;
        this.journal = journal;
        this.json = json;
        this.metrics = metrics;
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
        timers.shutdownNow();
    }

    synchronized void start(AiStreamJournal.Key key, Map<String,Object> payload) {
        if (collectors.size() >= 8 && !collectors.contains(key)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"AI_BUSY","Stream capacity is full.");
        }
        if (journal.create(key,payload.get("requestId").toString())) {
            collect(key, "/internal/stream/start", payload);
        } else {
            recover(key, payload);
        }
    }

    synchronized void recover(AiStreamJournal.Key key, Map<String,Object> payload) {
        var run = journal.get(key);
        if (run.active() && collectors.size() < 8 && !collectors.contains(key)) {
            var previous = new HashMap<String,Object>();
            for (String field : Set.of("owner","threadId","refs")) previous.put(field,payload.get(field));
            previous.put("requestId",run.requestId());
            previous.put("after",run.sequence());
            collect(key,"/internal/stream/events",previous);
        }
    }

    AiStreamJournal.Run status(AiStreamJournal.Key key) { return journal.get(key); }

    void cancel(AiStreamJournal.Key key, Map<String,Object> payload) {
        var run = journal.get(key);
        if (!journal.finish(key,"CANCELLED","TURN_CANCELLED")) return;
        sendCancellation(payload,run.requestId());
    }

    private void sendCancellation(Map<String,Object> payload, String requestId) {
        var request = new HashMap<String,Object>();
        for (String field : Set.of("owner","threadId","refs")) request.put(field,payload.get(field));
        request.put("requestId",requestId);
        try {
            client.post("/internal/stream/cancel",request);
        } catch (ApiException unavailable) {
            metrics.counter("filevault.ai.stream.cancel_delivery_failed").increment();
        }
    }

    private void collect(AiStreamJournal.Key key, String route, Map<String,Object> payload) {
        collectors.add(key);
        var trace = MDC.get("requestId");
        workers.submit(() -> {
            if (trace != null) MDC.put("requestId",trace);
            try {
                if (!journal.get(key).active()) return;
                try (var input = new BufferedInputStream(client.openStream(route,payload))) {
                var deadline = timers.schedule(() -> {
                    try { input.close(); } catch (IOException ignored) { }
                }, 90, TimeUnit.SECONDS);
                try {
                    for (byte[] bytes; (bytes = line(input)) != null;) {
                        var frame = json.readTree(bytes);
                        var event = frame.path("event").asText();
                        if (event.equals("queued") || event.equals("heartbeat")) {
                            var current = journal.get(key);
                            if (!current.active()) {
                                if (current.status().equals("CANCELLED")) sendCancellation(payload,current.requestId());
                                return;
                            }
                            if (event.equals("heartbeat")) continue;
                        }
                        int sequence = frame.path("id").asInt();
                        if (!EVENTS.contains(event) || sequence <= 0 || sequence >= 128) {
                            journal.finish(key,"FAILED","INVALID_STREAM_FRAME");
                            return;
                        }
                        journal.append(key,sequence,event,json.writeValueAsString(metadata(event,frame.path("data"))));
                        if (event.equals("answer") || event.equals("error")) {
                            metrics.counter("filevault.ai.stream.terminal","event",event).increment();
                            return;
                        }
                    }
                    journal.finish(key,"FAILED","RUN_INTERRUPTED");
                } finally {
                    deadline.cancel(false);
                }
                }
            } catch (ApiException failure) {
                // On a Python restart the event buffer may be gone after SQLite saved the result.
                if (route.endsWith("/events") && failure.code().equals("STREAM_NOT_FOUND") && restoreAnswer(key,payload)) {
                    return;
                }
                journal.finish(key,"FAILED",failure.code().equals("STREAM_NOT_FOUND") ? "RUN_INTERRUPTED" : failure.code());
            } catch (DataAccessException temporarilyUnavailable) {
                // Keep the existing cursor. A later subscription can reattach to the upstream feed.
            } catch (IOException | tools.jackson.core.JacksonException failure) {
                journal.finish(key,"FAILED","RUN_INTERRUPTED");
            } finally {
                synchronized (this) { collectors.remove(key); }
                MDC.remove("requestId");
            }
        });
    }

    private boolean restoreAnswer(AiStreamJournal.Key key, Map<String,Object> payload) {
        try {
            result(payload);
            journal.append(key,journal.get(key).sequence() + 1,"answer","{}");
            return true;
        } catch (ApiException unavailable) {
            return false;
        }
    }

    private JsonNode result(Map<String,Object> payload) {
        var request = new HashMap<String,Object>();
        for (String field : Set.of("owner","threadId","refs","requestId")) request.put(field,payload.get(field));
        return client.post("/internal/stream/result",request);
    }

    private Map<String,Object> metadata(String event, JsonNode data) {
        if (event.startsWith("tool_") && TOOLS.contains(data.path("tool").asText())) {
            if (event.equals("tool_finished")) return Map.of(
                    "tool",data.path("tool").asText(),"durationMs",Math.max(0,Math.min(90000,data.path("durationMs").asDouble())));
            return Map.of("tool", data.path("tool").asText());
        }
        if (event.equals("retrieval_finished")) return Map.of("candidates",Math.min(30,Math.max(0,data.path("candidates").asInt())));
        if (event.equals("error")) {
            String code = data.path("code").asText();
            return Map.of("code",code.matches("[A-Z_]{3,48}") ? code : "AI_UNAVAILABLE");
        }
        // No question, answer, reference or file name is persisted in MySQL.
        return Map.of();
    }

    ResponseEntity<StreamingResponseBody> relay(AiStreamJournal.Key key, int after, Map<String,Object> payload,
                            HttpSession session, Runnable authorize, UnaryOperator<JsonNode> authorizeAnswer) {
        var run = journal.get(key);
        if (after > run.sequence()) {
            throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_STREAM_CURSOR","Cursor is ahead of the stored stream.");
        }
        var resultScope = new HashMap<>(payload);
        resultScope.put("requestId",run.requestId());
        return ResponseEntity.ok().header("Content-Type", "text/event-stream;charset=UTF-8")
                .header("Cache-Control", "no-store").header("X-Accel-Buffering", "no").body(output -> {
                    if (!connections.tryAcquire()) {
                        output.write(error("AI_BUSY"));
                        return;
                    }
                    try {
                        int cursor = after;
                        long lastCheck = System.nanoTime();
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(105);
                        while (System.nanoTime() < deadline) {
                            long now = System.nanoTime();
                            if (now - lastCheck >= TimeUnit.SECONDS.toNanos(1)) {
                                session.getCreationTime();
                                authorize.run();
                                output.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                                output.flush();
                                lastCheck = now;
                            }
                            var current = journal.get(key);
                            var frames = journal.after(key,cursor);
                            if (!frames.isEmpty()) authorize.run();
                            for (var frame : frames) {
                                String data = frame.data();
                                if (frame.type().equals("answer")) {
                                    authorize.run();
                                    var value = result(resultScope);
                                    session.getCreationTime();
                                    var answer = authorizeAnswer.apply(value);
                                    String evidenceStatus = answer.path("evidenceStatus").asText();
                                    if (!Set.of("SUPPORTED","INSUFFICIENT","CONFLICTING","EXCERPTS").contains(evidenceStatus)) {
                                        evidenceStatus = "other";
                                    }
                                    metrics.counter("filevault.ai.stream.answer_delivery","status",evidenceStatus).increment();
                                    data = json.writeValueAsString(answer);
                                } else {
                                    session.getCreationTime();
                                }
                                output.write(("id: " + frame.sequence() + "\nevent: " + frame.type()
                                        + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
                                output.flush();
                                cursor = frame.sequence();
                                if (Set.of("error","complete").contains(frame.type())) return;
                            }
                            if (!current.active() && cursor >= current.sequence()) {
                                output.write("event: complete\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8));
                                output.flush();
                                return;
                            }
                            Thread.sleep(120);
                        }
                    } catch (ApiException rejected) {
                        output.write(error(rejected.code()));
                    } catch (DataAccessException unavailable) {
                        output.write(error("AI_UNAVAILABLE"));
                    } catch (IllegalStateException expired) {
                        output.write(error("UNAUTHENTICATED"));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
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
                throw new ApiException(HttpStatus.BAD_GATEWAY, "INVALID_STREAM_FRAME", "DocPilot returned an oversized event.");
            }
            output.write(next);
        }
        return null;
    }
}
