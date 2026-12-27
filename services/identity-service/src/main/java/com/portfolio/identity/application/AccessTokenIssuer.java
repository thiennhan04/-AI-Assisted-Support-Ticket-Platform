package com.portfolio.identity.application;

import com.portfolio.identity.domain.UserAccount;
import java.time.Instant;
import java.util.List;

public interface AccessTokenIssuer {

    IssuedAccessToken issue(UserAccount user, Instant issuedAt);

    IssuedAccessToken issueService(UserAccount user, Instant issuedAt);

    IssuedAccessToken issueKnowledge(UserAccount user, Instant issuedAt);

    record IssuedAccessToken(String value, long expiresInSeconds, List<String> roles) {
        public IssuedAccessToken {
            roles = List.copyOf(roles);
        }

        public IssuedAccessToken(String value, long expiresInSeconds) {
            this(value, expiresInSeconds, List.of());
        }
    }
}
