package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.util.JsonUtil;
import com.portfolio.contracts.AiAnalysisCompletedV1;
import java.util.Set;

public record TicketAnalysisResult(
        String summary, String category, String priority, String rationale) {
    private static final Set<String> FIELDS =
            Set.of("summary", "category", "priority", "rationale");

    public static TicketAnalysisResult parse(String response, ObjectMapper mapper) {
        if (response == null || response.length() > 16000) throw invalidOutput();
        try {
            var reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            var json = reader.readTree(response);
            if (json == null || !json.isObject() || json.size() != FIELDS.size())
                throw invalidOutput();
            for (var field : FIELDS) if (!json.has(field)) throw invalidOutput();
            var summary = JsonUtil.requiredText(json, "summary", 1000);
            var category = JsonUtil.requiredText(json, "category", 30);
            var priority = JsonUtil.requiredText(json, "priority", 20);
            var rationale = JsonUtil.requiredText(json, "rationale", 1000);
            if (!AiAnalysisCompletedV1.CATEGORIES.contains(category)
                    || !AiAnalysisCompletedV1.PRIORITIES.contains(priority)) throw invalidOutput();
            return new TicketAnalysisResult(summary, category, priority, rationale);
        } catch (Exception exception) {
            throw invalidOutput();
        }
    }

    private static IllegalArgumentException invalidOutput() {
        return new IllegalArgumentException("Analysis output does not match the schema");
    }
}
