package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.domain.AiJobException;
import com.portfolio.ai.util.JsonUtil;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;

@Component
public class AiJobInputHasher {
    private static final int MAX_INPUT_BYTES = 65536;
    private final ObjectMapper mapper;

    public AiJobInputHasher(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public String hash(CreateAiJobRequest request) {
        var input = request.input();
        if (!input.isObject() || input.isEmpty()) {
            throw new AiJobException("INVALID_JOB_INPUT", 400, "Input must be a non-empty object");
        }
        var inputBytes = input.toString().getBytes(StandardCharsets.UTF_8);
        if (inputBytes.length > MAX_INPUT_BYTES) {
            throw new AiJobException("AI_JOB_INPUT_TOO_LARGE", 413, "Input exceeds 64 KiB");
        }
        // Bind the operation and delegated user, not transport metadata such as correlation ID.
        var snapshot = mapper.createObjectNode();
        snapshot.put("tenantId", request.tenantId().toString());
        snapshot.put("jobType", request.jobType().name());
        snapshot.put("subjectType", request.subjectType());
        snapshot.put("subjectId", request.subjectId().toString());
        snapshot.put("requestedBy", request.requestedBy().toString());
        snapshot.set("input", input);
        return JsonUtil.sha256(snapshot);
    }
}
