package com.portfolio.ai.domain;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "prompt_template", schema = "ai")
public class AnalysisPrompt {
    @Id private UUID id;
    private UUID tenantId;
    private String jobType;
    private String name;
    private String semanticVersion;
    private String systemTemplate;
    private String userTemplate;

    @JdbcTypeCode(SqlTypes.JSON)
    private JsonNode outputSchema;

    private String checksum;
    private String status;
    private Instant createdAt;

    protected AnalysisPrompt() {}

    public UUID getId() {
        return id;
    }

    public String getVersion() {
        return name + "/" + semanticVersion;
    }

    public String getSystemTemplate() {
        return systemTemplate;
    }

    public String getUserTemplate() {
        return userTemplate;
    }

    public JsonNode getOutputSchema() {
        return outputSchema.deepCopy();
    }

    public String getChecksum() {
        return checksum;
    }
}
