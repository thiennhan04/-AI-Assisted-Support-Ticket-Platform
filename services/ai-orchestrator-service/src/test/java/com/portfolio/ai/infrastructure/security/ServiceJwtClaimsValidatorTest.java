package com.portfolio.ai.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class ServiceJwtClaimsValidatorTest {
    private final ServiceJwtClaimsValidator validator =
            new ServiceJwtClaimsValidator("ai-internal");

    @Test
    void acceptsWorkerWithSignedTenantUserAndRoles() {
        assertThat(validator.validate(token().build()).hasErrors()).isFalse();
    }

    @Test
    void rejectsMissingExpiryTenantUserAndUnknownRoles() {
        assertThat(validator.validate(token().expiresAt(null).build()).hasErrors()).isTrue();
        assertThat(validator.validate(token().claim("tid", "invalid").build()).hasErrors())
                .isTrue();
        assertThat(validator.validate(token().claim("principal_id", "invalid").build()).hasErrors())
                .isTrue();
        assertThat(
                        validator
                                .validate(token().claim("roles", List.of("SUPERUSER")).build())
                                .hasErrors())
                .isTrue();
        assertThat(validator.validate(token().claim("roles", List.of()).build()).hasErrors())
                .isTrue();
    }

    @Test
    void rejectsUserSubjectWrongAudienceAndFutureIssueTime() {
        assertThat(
                        validator
                                .validate(token().subject(UUID.randomUUID().toString()).build())
                                .hasErrors())
                .isTrue();
        assertThat(
                        validator
                                .validate(token().audience(List.of("ticket-platform")).build())
                                .hasErrors())
                .isTrue();
        assertThat(
                        validator
                                .validate(token().issuedAt(Instant.now().plusSeconds(120)).build())
                                .hasErrors())
                .isTrue();
    }

    private Jwt.Builder token() {
        return Jwt.withTokenValue("unit-test")
                .header("alg", "RS256")
                .subject("ai-worker")
                .audience(List.of("ai-internal"))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .claim("tid", UUID.randomUUID().toString())
                .claim("principal_id", UUID.randomUUID().toString())
                .claim("roles", List.of("AGENT"));
    }
}
