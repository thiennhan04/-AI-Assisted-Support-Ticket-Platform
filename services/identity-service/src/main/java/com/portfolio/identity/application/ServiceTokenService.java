package com.portfolio.identity.application;

import com.portfolio.identity.domain.UserRepository;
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

    public ServiceTokenService(
            UserRepository users,
            AccessTokenIssuer tokens,
            ServiceClientProperties client,
            Clock clock) {
        this.users = users;
        this.tokens = tokens;
        this.client = client;
        this.clock = clock;
    }

    @Transactional
    public AccessTokenIssuer.IssuedAccessToken issue(UUID tenantId, UUID requestedBy) {
        if (!client.enabled() || !client.tenantIds().contains(tenantId)) {
            throw forbidden();
        }
        var user =
                users.findByTenantIdAndUserIdForUpdate(tenantId, requestedBy)
                        .orElseThrow(this::forbidden);
        var now = clock.instant();
        if (!user.canAuthenticateAt(now) || user.roles().isEmpty()) {
            throw forbidden();
        }
        // The trusted Worker may delegate only existing users in explicitly configured tenants.
        return tokens.issueService(user, now);
    }

    private AccessDeniedException forbidden() {
        return new AccessDeniedException("Service delegation is not permitted");
    }
}
