package com.portfolio.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.identity.infrastructure.config.ServiceClientProperties;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class ServiceClientPropertiesTest {
    @Test
    void disabledClientNeedsNoCredentials() {
        var properties = new ServiceClientProperties(false, "", null);
        assertThat(properties.tenantIds()).isEmpty();
    }

    @Test
    void enabledClientRequiresBcryptAndExplicitTenantAllowlist() {
        var tenant = Set.of(UUID.randomUUID());
        assertThatThrownBy(() -> new ServiceClientProperties(true, "plain-secret", tenant))
                .isInstanceOf(IllegalArgumentException.class);
        var hash = new BCryptPasswordEncoder(4).encode("test-only-secret");
        assertThatThrownBy(() -> new ServiceClientProperties(true, hash, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new ServiceClientProperties(true, hash, tenant).tenantIds()).isEqualTo(tenant);
    }
}
