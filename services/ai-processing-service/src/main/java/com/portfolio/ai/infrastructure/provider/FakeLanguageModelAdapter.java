package com.portfolio.ai.infrastructure.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.application.LanguageModelPort;
import java.util.Locale;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ai.model.provider", havingValue = "fake", matchIfMissing = true)
public class FakeLanguageModelAdapter implements LanguageModelPort {
    private final ObjectMapper mapper;

    public FakeLanguageModelAdapter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String modelId() {
        return "fake-ticket-analysis-v1";
    }

    @Override
    public String generate(GenerationRequest request) {
        if (request.input().has("knowledge")) {
            var source = request.input().path("knowledge").get(0);
            var draft = mapper.createObjectNode();
            String excerpt = source.path("excerpt").asText();
            draft.put("reply", "Demo draft for agent review. Retrieved guidance: " + excerpt);
            var citation = draft.putArray("citations").addObject();
            citation.put("chunkId", source.path("chunkId").asText());
            citation.put("documentId", source.path("documentId").asText());
            citation.put("label", source.path("label").asText());
            draft.put("needsHumanReview", true);
            draft.putArray("riskFlags").add("UNCERTAIN");
            return draft.toString();
        }
        var subject = request.input().get("subject").asText();
        var description = request.input().get("description").asText();
        var text = (subject + " " + description).toLowerCase(Locale.ROOT);
        String category;
        if (containsAny(text, "payment", "paid", "refund")) category = "PAYMENT";
        else if (containsAny(text, "login", "sign in", "password")) category = "ACCOUNT";
        else if (containsAny(text, "error", "crash", "bug")) category = "TECHNICAL";
        else category = "GENERAL";
        var priority =
                containsAny(text, "outage", "all users", "security breach") ? "URGENT" : "MEDIUM";
        var result = mapper.createObjectNode();
        result.put("summary", subject.substring(0, Math.min(subject.length(), 1000)));
        result.put("category", category);
        result.put("priority", priority);
        result.put("rationale", "Deterministic demo suggestion; a support agent must review it.");
        return result.toString();
    }

    private boolean containsAny(String text, String... keywords) {
        for (var keyword : keywords) if (text.contains(keyword)) return true;
        return false;
    }
}
