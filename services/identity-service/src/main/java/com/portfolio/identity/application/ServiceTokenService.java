package com.portfolio.identity.application;

import com.portfolio.identity.domain.UserRepository;
import com.portfolio.identity.infrastructure.config.ProcessingClientProperties;
import com.portfolio.identity.infrastructure.config.ServiceClientProperties;
import java.time.Clock;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ServiceTokenService {
    private final UserRepository users;
    private final AccessTokenIssuer tokens;
    private final ServiceClientProperties client;
    private final Clock clock;
    private final ProcessingClientProperties processing;

    public ServiceTokenService(
            UserRepository users,
            AccessTokenIssuer tokens,
            ServiceClientProperties client,
            ProcessingClientProperties processing,
            Clock clock) {
        this.users = users;
        this.tokens = tokens;
        this.client = client;
        this.processing = processing;
        this.clock = clock;
    }

    @Transactional
    public AccessTokenIssuer.IssuedAccessToken issue(
            String clientId, UUID tenantId, UUID requestedBy) {
        boolean worker =
                "ai-worker".equals(clientId)
                        && client.enabled()
                        && client.tenantIds().contains(tenantId);
        boolean knowledge =
                "ai-processing-service".equals(clientId)
                        && processing.enabled()
                        && processing.tenantIds().contains(tenantId);
        if (!worker && !knowledge) {
            throw forbidden();
        }
        var user =
                users.findByTenantIdAndUserIdForUpdate(tenantId, requestedBy)
                        .orElseThrow(this::forbidden);
        var now = clock.instant();
        if (!user.canAuthenticateAt(now) || user.roles().isEmpty()) {
            throw forbidden();
        }
        // Each trusted client may delegate only existing users in its own tenant allowlist.
        if (knowledge) {
            return tokens.issueKnowledge(user, now);
        }
        return tokens.issueService(user, now);
    }

    private AccessDeniedException forbidden() {
        return new AccessDeniedException("Service delegation is not permitted");
    }
}
