package com.filevault.ai;

import com.filevault.common.ApiException;
import com.filevault.ai.AiRepository.Ref;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiConversationController {
    private final AiAccess access;
    private final AiRepository database;
    private final DocPilotClient client;
    private final JsonMapper json;
    private final AiEventStream streams;

    AiConversationController(AiAccess access, AiRepository database, DocPilotClient client, JsonMapper json,
                             AiEventStream streams) {
        this.access = access;
        this.database = database;
        this.client = client;
        this.json = json;
        this.streams = streams;
    }

    record Open(@NotNull @Size(max=10) List<@NotNull UUID> fileIds, @Size(max=100) String title) { }
    record Turn(@NotNull UUID threadId, @NotNull UUID requestId, @NotBlank @Size(max=2000) String query,
                boolean externalConsent, boolean resume) { }
    record Verify(long owner, @NotNull @Size(max=30) List<@Valid @NotNull Ref> refs) { }

    @PostMapping("/api/v1/ai/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, String> create(Principal principal, @Valid @RequestBody Open body) {
        long owner = access.owner(principal.getName());
        var refs = access.scope(owner,body.fileIds());
        String id = UUID.randomUUID().toString();
        String title = body.title() == null ? "" : body.title().strip();
        database.createConversation(id,owner,json.writeValueAsString(refs),title.isEmpty() ? "文档会话" : title);
        return Map.of("id",id);
    }

    @GetMapping("/api/v1/ai/conversations")
    List<AiRepository.Conversation> list(Principal principal, @RequestParam(defaultValue="0") int page) {
        if (page < 0 || page > 10000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "Invalid conversation page.");
        }
        return database.conversations(access.owner(principal.getName()),page);
    }

    @GetMapping("/api/v1/ai/conversations/{id}")
    JsonNode history(Principal principal,@PathVariable UUID id) {
        long owner = access.owner(principal.getName());
        var refs = scope(owner,id);
        access.verify(owner,refs);
        var value = client.post("/internal/history", payload(owner,id,refs));
        scope(owner,id);
        access.verify(owner,refs);
        return access.withSources(owner,refs,value);
    }

    @DeleteMapping("/api/v1/ai/conversations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Principal principal,@PathVariable UUID id) {
        long owner = access.owner(principal.getName());
        var refs = scope(owner,id);
        database.deleteConversation(owner,id.toString());
        try {
            client.post("/internal/delete-thread",payload(owner,id,refs));
        } catch (ApiException unavailable) {
            // The Java ownership record was invalidated first, including when DocPilot is offline.
        }
    }

    @PostMapping("/api/v1/ai/chat")
    JsonNode chat(Principal principal,@Valid @RequestBody Turn turn) {
        return run(principal,turn,"question",0);
    }

    @PostMapping("/api/v1/ai/summarize")
    JsonNode summary(Principal principal,@Valid @RequestBody Turn turn) {
        return run(principal,turn,"summary",1);
    }

    @PostMapping("/api/v1/ai/compare")
    JsonNode compare(Principal principal,@Valid @RequestBody Turn turn) {
        return run(principal,turn,"compare",2);
    }

    @PostMapping("/api/v1/ai/stream/{action:chat|summarize|compare}")
    ResponseEntity<StreamingResponseBody> stream(Principal principal, HttpServletRequest servlet,
                                               @PathVariable String action, @Valid @RequestBody Turn turn) {
        long owner = access.owner(principal.getName());
        var refs = scope(owner,turn.threadId());
        int required = action.equals("compare") ? 2 : action.equals("summarize") ? 1 : 0;
        var request = prepare(owner,turn,action.equals("chat") ? "question" :
                action.equals("summarize") ? "summary" : "compare",required,refs);
        return relay("/internal/stream/start",servlet,owner,turn.threadId(),refs,request);
    }

    @GetMapping("/api/v1/ai/stream/{threadId}/{requestId}")
    ResponseEntity<StreamingResponseBody> replay(Principal principal, HttpServletRequest servlet,
                                               @PathVariable UUID threadId, @PathVariable UUID requestId,
                                               @RequestParam(defaultValue="0") int after) {
        if (after < 0 || after > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STREAM_CURSOR", "Invalid stream cursor.");
        }
        long owner = access.owner(principal.getName());
        var refs = scope(owner,threadId);
        access.verify(owner,refs);
        var request = payload(owner,threadId,refs);
        request.put("requestId",requestId);
        request.put("after",after);
        return relay("/internal/stream/events",servlet,owner,threadId,refs,request);
    }

    @DeleteMapping("/api/v1/ai/stream/{threadId}/{requestId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(Principal principal, @PathVariable UUID threadId, @PathVariable UUID requestId) {
        long owner = access.owner(principal.getName());
        var request = payload(owner,threadId,scope(owner,threadId));
        request.put("requestId",requestId);
        client.post("/internal/stream/cancel",request);
    }

    private ResponseEntity<StreamingResponseBody> relay(String route, HttpServletRequest servlet, long owner,
                                               UUID threadId, List<Ref> refs, Map<String,Object> request) {
        var session = servlet.getSession(false);
        if (session == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in first.");
        }
        return streams.relay(route,request,session,result -> {
            scope(owner,threadId);
            access.verify(owner,refs);
            return access.withSources(owner,refs,result);
        });
    }

    @PostMapping("/internal/docpilot/verify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verify(@Valid @RequestBody Verify body) {
        if (body.owner() < 1 || body.refs().stream().anyMatch(ref -> ref.fileId()==null || ref.version()==null)) {
            throw AiAccess.missing();
        }
        access.verify(body.owner(),body.refs());
    }

    private JsonNode run(Principal principal,Turn turn,String kind,int required) {
        long owner = access.owner(principal.getName());
        var refs = scope(owner,turn.threadId());
        var result = client.post("/internal/chat",prepare(owner,turn,kind,required,refs));
        scope(owner,turn.threadId());
        access.verify(owner,refs);
        return access.withSources(owner,refs,result);
    }

    private Map<String,Object> prepare(long owner,Turn turn,String kind,int required,List<Ref> refs) {
        if (!turn.resume() && required > 0 && refs.size() != required) {
            throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_DOCUMENT_COUNT","Select the required number of documents.");
        }
        access.verify(owner,refs);
        var request = payload(owner,turn.threadId(),refs);
        request.put("kind",kind);
        request.put("requestId",turn.requestId());
        request.put("query",turn.query());
        request.put("resume",turn.resume());
        request.put("externalConsent",turn.externalConsent());
        return request;
    }

    private List<AiRepository.Ref> scope(long owner,UUID id) {
        var conversation = database.conversation(owner,id.toString());
        if (conversation == null) throw AiAccess.missing();
        var result = new ArrayList<AiRepository.Ref>();
        json.readTree(conversation.scope()).forEach(ref -> result.add(
                new AiRepository.Ref(ref.path("fileId").asText(),ref.path("version").asText())));
        return result;
    }

    private static Map<String,Object> payload(long owner,UUID id,List<AiRepository.Ref> refs) {
        return new HashMap<>(Map.of("owner",owner,"threadId",id,"refs",refs));
    }
}
