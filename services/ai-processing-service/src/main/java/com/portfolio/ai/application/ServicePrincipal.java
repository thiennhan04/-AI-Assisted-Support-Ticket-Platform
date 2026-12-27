package com.portfolio.ai.application;

import java.util.Set;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

public record ServicePrincipal(UUID tenantId, UUID requestedBy, Set<String> roles) {
    public ServicePrincipal {
        roles = Set.copyOf(roles);
    }

    public ServicePrincipal(UUID tenantId, UUID requestedBy) {
        this(tenantId, requestedBy, Set.of());
    }

    public boolean canRequestDraft() {
        return roles.contains("ADMIN") || roles.contains("AGENT");
    }

    public static ServicePrincipal from(Jwt jwt) {
        var tenantId = UUID.fromString(jwt.getClaimAsString("tid"));
        var requestedBy = UUID.fromString(jwt.getClaimAsString("principal_id"));
        var roles = Set.copyOf(jwt.getClaimAsStringList("roles"));
        return new ServicePrincipal(tenantId, requestedBy, roles);
    }
}
