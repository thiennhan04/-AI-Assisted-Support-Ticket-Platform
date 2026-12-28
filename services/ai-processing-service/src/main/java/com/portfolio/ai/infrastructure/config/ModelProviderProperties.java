package com.portfolio.ai.infrastructure.config;

import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Explicit fields and getters keep the runtime settings easy to find in the IDE. */
@Component
@ConfigurationProperties("ai.model")
public class ModelProviderProperties {
    private String provider = "fake";
    private String modelId = "configured-model";
    private String url = "http://localhost:8090/generate";
    private String apiKey = "";
    private Duration requestTimeout = Duration.ofSeconds(5);
    private int maxRetries = 1;
    private Duration retryDelay = Duration.ofMillis(100);
    private int failureThreshold = 3;
    private Duration circuitOpenDuration = Duration.ofSeconds(30);
    private int maxConcurrentCalls = 4;
    private int maxInputTokens = 12000;
    private int maxOutputTokens = 1500;
    private boolean idempotencySupported;
    private boolean budgetEnabled = true;
    private BigDecimal dailyBudgetUsd = new BigDecimal("5.00");
    private BigDecimal inputUsdPerMillion = BigDecimal.ZERO;
    private BigDecimal outputUsdPerMillion = BigDecimal.ZERO;
    private BigDecimal cachedInputUsdPerMillion = BigDecimal.ZERO;

    @PostConstruct
    public void validate() {
        if (!Set.of("fake", "http").contains(provider)) {
            throw new IllegalArgumentException("Unknown model provider");
        }
        if (requestTimeout == null
                || requestTimeout.toMillis() < 1
                || requestTimeout.compareTo(Duration.ofSeconds(30)) > 0
                || retryDelay == null
                || retryDelay.isNegative()
                || retryDelay.toMillis() > 1000
                || maxRetries < 0
                || maxRetries > 2
                || failureThreshold < 1
                || failureThreshold > 100
                || maxConcurrentCalls < 1
                || maxConcurrentCalls > 32
                || circuitOpenDuration == null
                || circuitOpenDuration.toMillis() < 1
                || circuitOpenDuration.compareTo(Duration.ofMinutes(10)) > 0
                || maxInputTokens < 1
                || maxInputTokens > 1000000
                || maxOutputTokens < 1
                || maxOutputTokens > 16000) {
            throw new IllegalArgumentException("Invalid model limits");
        }
        validateMoney(dailyBudgetUsd, new BigDecimal("1000000"));
        validateMoney(inputUsdPerMillion, new BigDecimal("1000"));
        validateMoney(outputUsdPerMillion, new BigDecimal("1000"));
        validateMoney(cachedInputUsdPerMillion, inputUsdPerMillion);
        if ("http".equals(provider)) {
            URI endpoint = URI.create(url);
            boolean local =
                    endpoint.getHost() != null
                            && Set.of("localhost", "127.0.0.1", "[::1]")
                                    .contains(endpoint.getHost());
            if (endpoint.getHost() == null
                    || endpoint.getUserInfo() != null
                    || endpoint.getFragment() != null
                    || (!"https".equals(endpoint.getScheme())
                            && !(local && "http".equals(endpoint.getScheme())))
                    || apiKey == null
                    || apiKey.isBlank()
                    || modelId == null
                    || modelId.isBlank()
                    || modelId.length() > 100
                    || !budgetEnabled
                    || inputUsdPerMillion.signum() <= 0
                    || outputUsdPerMillion.signum() <= 0) {
                throw new IllegalArgumentException(
                        "HTTP model requires TLS, credentials, pricing and budget protection");
            }
        }
    }

    private void validateMoney(BigDecimal value, BigDecimal maximum) {
        if (value == null
                || value.signum() < 0
                || value.compareTo(maximum) > 0
                || value.scale() > 6) {
            throw new IllegalArgumentException("Invalid model price or budget");
        }
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String value) {
        provider = value;
    }

    public String getModelId() {
        return modelId;
    }

    public void setModelId(String value) {
        modelId = value;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String value) {
        url = value;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String value) {
        apiKey = value;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration value) {
        requestTimeout = value;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public void setMaxRetries(int value) {
        maxRetries = value;
    }

    public Duration getRetryDelay() {
        return retryDelay;
    }

    public void setRetryDelay(Duration value) {
        retryDelay = value;
    }

    public int getFailureThreshold() {
        return failureThreshold;
    }

    public void setFailureThreshold(int value) {
        failureThreshold = value;
    }

    public Duration getCircuitOpenDuration() {
        return circuitOpenDuration;
    }

    public void setCircuitOpenDuration(Duration value) {
        circuitOpenDuration = value;
    }

    public int getMaxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    public void setMaxConcurrentCalls(int value) {
        maxConcurrentCalls = value;
    }

    public int getMaxInputTokens() {
        return maxInputTokens;
    }

    public void setMaxInputTokens(int value) {
        maxInputTokens = value;
    }

    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(int value) {
        maxOutputTokens = value;
    }

    public boolean isIdempotencySupported() {
        return idempotencySupported;
    }

    public void setIdempotencySupported(boolean value) {
        idempotencySupported = value;
    }

    public boolean isBudgetEnabled() {
        return budgetEnabled;
    }

    public void setBudgetEnabled(boolean value) {
        budgetEnabled = value;
    }

    public BigDecimal getDailyBudgetUsd() {
        return dailyBudgetUsd;
    }

    public void setDailyBudgetUsd(BigDecimal value) {
        dailyBudgetUsd = value;
    }

    public BigDecimal getInputUsdPerMillion() {
        return inputUsdPerMillion;
    }

    public void setInputUsdPerMillion(BigDecimal value) {
        inputUsdPerMillion = value;
    }

    public BigDecimal getOutputUsdPerMillion() {
        return outputUsdPerMillion;
    }

    public void setOutputUsdPerMillion(BigDecimal value) {
        outputUsdPerMillion = value;
    }

    public BigDecimal getCachedInputUsdPerMillion() {
        return cachedInputUsdPerMillion;
    }

    public void setCachedInputUsdPerMillion(BigDecimal value) {
        cachedInputUsdPerMillion = value;
    }
}
