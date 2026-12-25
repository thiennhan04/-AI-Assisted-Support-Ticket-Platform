package com.portfolio.ai.infrastructure.security;

import com.portfolio.ai.application.ServicePrincipal;
import java.time.Instant;
import java.util.Set;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

public class ServiceJwtClaimsValidator implements OAuth2TokenValidator<Jwt> {
    private static final Set<String> ROLES = Set.of("ADMIN", "AGENT", "CUSTOMER");
    private final String audience;

    public ServiceJwtClaimsValidator(String audience) {
        this.audience = audience;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        try {
            if (!"ai-worker".equals(token.getSubject())
                    || !token.getAudience().contains(audience)
                    || token.getExpiresAt() == null
                    || token.getIssuedAt() == null
                    || token.getIssuedAt().isAfter(Instant.now().plusSeconds(60))) {
                return invalid();
            }
            ServicePrincipal.from(token);
            var roles = token.getClaimAsStringList("roles");
            if (roles == null || roles.isEmpty() || !ROLES.containsAll(roles)) {
                return invalid();
            }
            return OAuth2TokenValidatorResult.success();
        } catch (RuntimeException exception) {
            return invalid();
        }
    }

    private OAuth2TokenValidatorResult invalid() {
        return OAuth2TokenValidatorResult.failure(
                new OAuth2Error("invalid_token", "Invalid service identity or delegation", null));
    }
}
