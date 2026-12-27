package com.portfolio.identity.infrastructure.config;

import java.util.Set;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Separate credentials and tenant allowlist for Knowledge delegation, never Worker privileges. */
@ConfigurationProperties("identity.processing-client")
public record ProcessingClientProperties(
        boolean enabled, String passwordHash, Set<UUID> tenantIds) {
    public ProcessingClientProperties {
        tenantIds = tenantIds == null ? Set.of() : Set.copyOf(tenantIds);
        // Apply the same fail-closed credential rules as the existing Worker client.
        ServiceClientProperties.validateCredentials(enabled, passwordHash, tenantIds);
    }
}
