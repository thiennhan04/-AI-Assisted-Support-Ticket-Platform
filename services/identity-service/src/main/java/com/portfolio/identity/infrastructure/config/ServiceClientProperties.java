package com.portfolio.identity.infrastructure.config;

import java.util.Set;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("identity.service-client")
public record ServiceClientProperties(boolean enabled, String passwordHash, Set<UUID> tenantIds) {
    public ServiceClientProperties {
        tenantIds = tenantIds == null ? Set.of() : Set.copyOf(tenantIds);
        validateCredentials(enabled, passwordHash, tenantIds);
    }

    static void validateCredentials(boolean enabled, String passwordHash, Set<UUID> tenantIds) {
        if (enabled
                && (passwordHash == null
                        || !passwordHash.matches("\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}")
                        || tenantIds.isEmpty())) {
            throw new IllegalArgumentException(
                    "Enabled service client requires a bcrypt hash and tenant allowlist");
        }
    }
}
