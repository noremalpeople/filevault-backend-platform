package com.filevault.ai;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiStatusController {
    private final DocPilotClient client;

    AiStatusController(DocPilotClient client) {
        this.client = client;
    }

    @GetMapping("/api/v1/ai/status")
    JsonNode status() {
        return client.ping();
    }
}
