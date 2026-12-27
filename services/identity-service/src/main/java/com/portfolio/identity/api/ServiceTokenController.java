package com.portfolio.identity.api;

import com.portfolio.identity.application.ServiceTokenService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/service-tokens")
public class ServiceTokenController {
    private final ServiceTokenService service;

    public ServiceTokenController(ServiceTokenService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<ServiceTokenResponse> issue(
            java.security.Principal client, @Valid @RequestBody ServiceTokenRequest request) {
        var issued = service.issue(client.getName(), request.tenantId(), request.requestedBy());
        var response =
                new ServiceTokenResponse(
                        issued.value(), "Bearer", issued.expiresInSeconds(), issued.roles());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    public record ServiceTokenRequest(@NotNull UUID tenantId, @NotNull UUID requestedBy) {}

    public record ServiceTokenResponse(
            String accessToken, String tokenType, long expiresIn, java.util.List<String> roles) {
        @Override
        public String toString() {
            return "ServiceTokenResponse[accessToken=REDACTED, tokenType=Bearer, expiresIn="
                    + expiresIn
                    + "]";
        }
    }
}
