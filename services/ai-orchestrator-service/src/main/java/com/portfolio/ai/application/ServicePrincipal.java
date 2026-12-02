package com.portfolio.ai.application;

import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

public record ServicePrincipal(UUID tenantId, UUID requestedBy) {
    public static ServicePrincipal from(Jwt jwt) {
        var tenantId = UUID.fromString(jwt.getClaimAsString("tid"));
        var requestedBy = UUID.fromString(jwt.getClaimAsString("principal_id"));
        return new ServicePrincipal(tenantId, requestedBy);
    }
}
