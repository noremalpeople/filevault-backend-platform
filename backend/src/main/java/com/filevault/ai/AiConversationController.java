package com.filevault.ai;

import com.filevault.common.ApiException;
import com.filevault.ai.AiRepository.Ref;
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
import org.springframework.web.bind.annotation.*;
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

    AiConversationController(AiAccess access, AiRepository database, DocPilotClient client, JsonMapper json) {
        this.access = access;
        this.database = database;
        this.client = client;
        this.json = json;
    }

    record Open(@NotNull @Size(max=10) List<@NotNull UUID> fileIds) { }
    record Turn(@NotNull UUID threadId, @NotNull UUID requestId, @NotBlank @Size(max=2000) String query,
                boolean externalConsent, boolean resume) { }
    record Verify(long owner, @NotNull @Size(max=30) List<@Valid @NotNull Ref> refs) { }

    @PostMapping("/api/v1/ai/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, String> create(Principal principal, @Valid @RequestBody Open body) {
        long owner = access.owner(principal.getName());
        var refs = access.scope(owner,body.fileIds());
        String id = UUID.randomUUID().toString();
        database.createConversation(id,owner,json.writeValueAsString(refs));
        return Map.of("id",id);
    }

    @GetMapping("/api/v1/ai/conversations")
    List<AiRepository.Conversation> list(Principal principal) {
        return database.conversations(access.owner(principal.getName()));
    }

    @GetMapping("/api/v1/ai/conversations/{id}")
    JsonNode history(Principal principal,@PathVariable UUID id) {
        long owner = access.owner(principal.getName());
        var refs = scope(owner,id);
        access.verify(owner,refs);
        var value = client.post("/internal/history", payload(owner,id,refs));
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
        var result = client.post("/internal/chat",request);
        scope(owner,turn.threadId());
        access.verify(owner,refs);
        return access.withSources(owner,refs,result);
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
