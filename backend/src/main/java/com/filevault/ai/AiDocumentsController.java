package com.filevault.ai;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/ai")
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiDocumentsController {
    private final AiAccess access;

    AiDocumentsController(AiAccess access) { this.access = access; }

    record Search(@NotNull @Size(max=10) List<@NotNull UUID> fileIds,
                  @NotBlank @Size(max=2000) String query,
                  @Min(1) @Max(10) int topK) { }

    @GetMapping("/documents")
    List<AiAccess.Document> documents(Principal principal, @RequestParam(defaultValue = "0") int page) {
        return access.documents(principal.getName(),page);
    }

    @PostMapping("/documents/{id}/index")
    @ResponseStatus(HttpStatus.ACCEPTED)
    AiAccess.JobView queue(Principal principal,@PathVariable UUID id,
                           @RequestParam(defaultValue = "false") boolean rebuild) {
        return access.queue(principal.getName(),id,rebuild);
    }

    @GetMapping("/index-jobs/{id}")
    AiAccess.JobView job(Principal principal,@PathVariable UUID id) {
        return access.job(principal.getName(),id);
    }

    @PostMapping("/search")
    JsonNode search(Principal principal,@Valid @RequestBody Search request) {
        return access.search(principal.getName(),request.fileIds(),request.query(),request.topK());
    }
}
