package com.portfolio.ai.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;

public final class JsonUtil {
    private JsonUtil() {}

    public static String sha256(JsonNode json) {
        var canonicalJson = canonicalize(json);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public static String requiredText(JsonNode object, String fieldName, int maximumLength) {
        var value = object == null ? null : object.get(fieldName);
        if (value == null
                || !value.isTextual()
                || value.textValue().isBlank()
                || value.textValue().length() > maximumLength) {
            throw new IllegalArgumentException("Invalid text field: " + fieldName);
        }
        return value.textValue();
    }

    private static String canonicalize(JsonNode node) {
        if (node.isObject()) {
            var names = new ArrayList<String>();
            node.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            var fields = new ArrayList<String>();
            for (var name : names) {
                var key = JsonNodeFactory.instance.textNode(name).toString();
                fields.add(key + ":" + canonicalize(node.get(name)));
            }
            return "{" + String.join(",", fields) + "}";
        }
        if (node.isArray()) {
            var values = new ArrayList<String>();
            for (var item : node) values.add(canonicalize(item));
            return "[" + String.join(",", values) + "]";
        }
        if (node.isNumber()) return node.decimalValue().stripTrailingZeros().toString();
        return node.toString();
    }
}
