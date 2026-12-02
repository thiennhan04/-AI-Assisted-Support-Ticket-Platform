package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.domain.AiJobException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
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
        var canonical = canonicalize(snapshot);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var bytes = canonical.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private String canonicalize(JsonNode node) {
        if (node.isObject()) {
            var names = new ArrayList<String>();
            node.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            var fields = new ArrayList<String>();
            for (var name : names) {
                var key = mapper.getNodeFactory().textNode(name).toString();
                fields.add(key + ":" + canonicalize(node.get(name)));
            }
            return "{" + String.join(",", fields) + "}";
        }
        if (node.isArray()) {
            var values = new ArrayList<String>();
            for (var item : node) {
                values.add(canonicalize(item));
            }
            return "[" + String.join(",", values) + "]";
        }
        if (node.isNumber()) {
            return node.decimalValue().stripTrailingZeros().toString();
        }
        return node.toString();
    }
}
