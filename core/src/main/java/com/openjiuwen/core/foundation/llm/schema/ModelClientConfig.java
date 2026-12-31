/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.schema;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.core.common.clients.ClientRegistry;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Model client connection configuration.
 *
 * <p>Mirrors Python's {@code ModelClientConfig} in
 * {@code openjiuwen/core/foundation/llm/schema/config.py}.</p>
 */
@Data
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ModelClientConfig {

    /**
     * Default per-call timeout in seconds applied when the configuration does not declare one;
     * legacy-timeout explicitness checks also compare against this value.
     */
    public static final double DEFAULT_TIMEOUT_SECONDS = 60.0;

    /**
     * Extra-field key accepted via {@link #setExtraField} that maps to
     * {@code excludeHistoryReasoningContent}, so key-value configuration sources can
     * enable the switch without code changes.
     */
    public static final String EXTRA_EXCLUDE_HISTORY_REASONING_CONTENT = "exclude_history_reasoning_content";

    private static final Set<String> DEFERRED_PARITY_PROVIDERS = Set.of(
            "qwen",
            "test",
            "openai1111",
            "OpenAI1111"
    );

    private static final double CONNECT_MIN_SECONDS = 5.0D;
    private static final double CONNECT_MAX_SECONDS = 15.0D;
    private static final double IDLE_MIN_SECONDS = 300.0D;
    private static final double IDLE_MAX_SECONDS = 900.0D;

    @JsonProperty("client_id")
    private String clientId = UUID.randomUUID().toString();

    @JsonProperty("client_provider")
    private String clientProvider;

    @JsonProperty("api_key")
    private String apiKey;

    @JsonProperty("api_base")
    private String apiBase;

    private double timeout = 60.0;

    @JsonProperty("connect_timeout_seconds")
    private Double connectTimeoutSeconds;

    @JsonProperty("stream_idle_seconds")
    private Double streamIdleSeconds;

    @JsonIgnore
    @Setter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    private boolean isTimeoutExplicit;

    @JsonIgnore
    private int maxRetries = 2;

    @JsonIgnore
    @EqualsAndHashCode.Exclude
    private boolean isMaxRetriesExplicit;

    @JsonIgnore
    @EqualsAndHashCode.Exclude
    private boolean isRetryOnRateLimitExplicit;

    @JsonIgnore
    @EqualsAndHashCode.Exclude
    private boolean isRetryOnTemporaryExplicit;

    @JsonProperty("retry_on_rate_limit")
    private boolean isRetryOnRateLimit = true;

    @JsonProperty("retry_on_temporary")
    private boolean isRetryOnTemporary = true;

    @JsonProperty("verify_ssl")
    private boolean verifySsl = true;

    /**
     * Whether to exclude the {@code reasoning_content} of history assistant messages from
     * outgoing model requests. Default {@code false} keeps the legacy behavior of echoing
     * stored chain-of-thought back to the model on every tool-calling turn.
     */
    @JsonProperty("exclude_history_reasoning_content")
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private boolean isExcludeHistoryReasoningContent;

    /**
     * Alias switch with the reversed polarity of {@code isExcludeHistoryReasoningContent}:
     * {@code include_history_reasoning_content=false} excludes history reasoning content.
     * Explicit {@code true} on either switch wins over a default {@code false} on the other.
     */
    @JsonProperty("include_history_reasoning_content")
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private Boolean isIncludeHistoryReasoningContent;

    @JsonProperty("ssl_cert")
    private String sslCert;

    @JsonProperty("custom_headers")
    private Map<String, Object> customHeaders = new LinkedHashMap<>();

    @JsonProperty("http_version")
    private ModelHttpVersion httpVersion;

    private Map<String, Object> extraFields = new LinkedHashMap<>();

    public ModelClientConfig(String clientId, String clientProvider, String apiKey, String apiBase, double timeout,
                             int maxRetries, boolean verifySsl, String sslCert,
                             Map<String, Object> customHeaders, Map<String, Object> extraFields) {
        this.clientId = clientId;
        this.clientProvider = clientProvider;
        this.apiKey = apiKey;
        this.apiBase = apiBase;
        this.timeout = validatePositiveTimeout(timeout);
        this.isTimeoutExplicit = isNonDefaultLegacyTimeout(timeout);
        this.maxRetries = validateMaxRetries(maxRetries);
        this.isMaxRetriesExplicit = true;
        this.verifySsl = verifySsl;
        this.sslCert = sslCert;
        this.customHeaders = customHeaders;
        this.extraFields = extraFields;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static ModelClientConfig of(ProviderType provider, String apiKey, String apiBase) {
        return builder()
                .clientProvider(provider)
                .apiKey(apiKey)
                .apiBase(apiBase)
                .build();
    }

    public void setClientProvider(String clientProvider) {
        this.clientProvider = normalizeClientProvider(clientProvider);
    }

    public void setClientProvider(ProviderType clientProvider) {
        this.clientProvider = clientProvider == null ? null : clientProvider.getValue();
    }

    public void setTimeout(double timeout) {
        this.timeout = validatePositiveTimeout(timeout);
        if (isNonDefaultLegacyTimeout(timeout)) {
            this.isTimeoutExplicit = true;
        }
    }

    /**
     * Sets the connect-stage timeout; null means not configured.
     *
     * @param connectTimeoutSeconds connect timeout in seconds, must be within [5, 15] when set
     */
    public void setConnectTimeoutSeconds(Double connectTimeoutSeconds) {
        this.connectTimeoutSeconds = connectTimeoutSeconds == null
                ? null
                : validateConnectTimeoutSeconds(connectTimeoutSeconds);
    }

    /**
     * Sets the peer-silence idle timeout; null means not configured.
     *
     * @param streamIdleSeconds idle timeout in seconds, must be within [300, 900] when set
     */
    public void setStreamIdleSeconds(Double streamIdleSeconds) {
        this.streamIdleSeconds = streamIdleSeconds == null
                ? null
                : validateStreamIdleSeconds(streamIdleSeconds);
    }

    public String getClientId() {
        return clientId;
    }

    public String getClientProvider() {
        return clientProvider;
    }

    public String getApiKey() {
        return apiKey;
    }

    public String getApiBase() {
        return apiBase;
    }

    public double getTimeout() {
        return timeout;
    }

    /**
     * Returns the configured connect timeout, or null when not declared.
     *
     * @return connect timeout in seconds, nullable
     */
    public Double getConnectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    /**
     * Returns the configured stream idle timeout, or null when not declared.
     *
     * @return stream idle timeout in seconds, nullable
     */
    public Double getStreamIdleSeconds() {
        return streamIdleSeconds;
    }

    /**
     * Whether the legacy timeout field was explicitly set to a non-default value.
     * Explicitness is a construction-time fact and is not serialized.
     *
     * @return true when legacy timeout was explicitly configured
     */
    @JsonIgnore
    public boolean isTimeoutExplicit() {
        return isTimeoutExplicit;
    }

    private static boolean isNonDefaultLegacyTimeout(double timeout) {
        return java.math.BigDecimal.valueOf(timeout)
                .compareTo(java.math.BigDecimal.valueOf(DEFAULT_TIMEOUT_SECONDS)) != 0;
    }

    /**
     * Returns the max retry count.
     *
     * @return max retry count
     * @since 2026-10-19
     */
    @JsonProperty("max_retries")
    public int getMaxRetries() {
        return maxRetries;
    }

    /**
     * Sets the max retry count with validation. Bound by Jackson, so negative
     * configured values are rejected during deserialization.
     *
     * @param maxRetries retry count, must be >= 0
     * @since 2026-10-19
     */
    @JsonProperty("max_retries")
    public void setMaxRetries(int maxRetries) {
        this.maxRetries = validateMaxRetries(maxRetries);
        this.isMaxRetriesExplicit = true;
    }

    /**
     * Indicates whether the retry count was explicitly configured.
     *
     * @return true when the setting was explicitly declared
     */
    @JsonIgnore
    public boolean isMaxRetriesExplicit() {
        return isMaxRetriesExplicit;
    }

    public void setRetryOnRateLimit(boolean isRetryOnRateLimit) {
        this.isRetryOnRateLimit = isRetryOnRateLimit;
        this.isRetryOnRateLimitExplicit = true;
    }

    /**
     * Indicates whether rate-limit retry was explicitly configured.
     *
     * @return true when the switch was explicitly declared
     */
    @JsonIgnore
    public boolean isRetryOnRateLimitExplicit() {
        return isRetryOnRateLimitExplicit;
    }

    public void setRetryOnTemporary(boolean isRetryOnTemporary) {
        this.isRetryOnTemporary = isRetryOnTemporary;
        this.isRetryOnTemporaryExplicit = true;
    }

    /**
     * Indicates whether temporary-failure retry was explicitly configured.
     *
     * @return true when the switch was explicitly declared
     */
    @JsonIgnore
    public boolean isRetryOnTemporaryExplicit() {
        return isRetryOnTemporaryExplicit;
    }

    /**
     * Validates a configured max retry count.
     *
     * @param retries candidate value
     * @return the same value when valid
     * @throws IllegalArgumentException when the value is negative
     * @since 2026-10-19
     */
    public static int validateMaxRetries(int retries) {
        if (retries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0, got: " + retries);
        }
        return retries;
    }

    /**
     * Sets whether history assistant {@code reasoning_content} is excluded from outgoing
     * requests.
     *
     * @param isExcludeHistoryReasoningContent true to stop echoing stored chain-of-thought
     */
    @JsonProperty("exclude_history_reasoning_content")
    public void setExcludeHistoryReasoningContent(boolean isExcludeHistoryReasoningContent) {
        this.isExcludeHistoryReasoningContent = isExcludeHistoryReasoningContent;
    }

    /**
     * Alias setter for {@code include_history_reasoning_content=false}, mirroring the
     * natural "keep reasoning unless told otherwise" polarity.
     *
     * @param isIncludeHistoryReasoningContent false to exclude history reasoning content
     */
    @JsonProperty("include_history_reasoning_content")
    public void setIncludeHistoryReasoningContent(Boolean isIncludeHistoryReasoningContent) {
        this.isIncludeHistoryReasoningContent = isIncludeHistoryReasoningContent;
    }

    /**
     * Raw value of the {@code exclude_history_reasoning_content} switch.
     *
     * @return raw switch value without the include-alias applied
     */
    @JsonProperty("exclude_history_reasoning_content")
    public boolean isExcludeHistoryReasoningContent() {
        return isExcludeHistoryReasoningContent;
    }

    /**
     * Alias switch value, or null when the alias was not configured.
     *
     * @return raw include-alias value, nullable
     */
    @JsonProperty("include_history_reasoning_content")
    public Boolean getIncludeHistoryReasoningContent() {
        return isIncludeHistoryReasoningContent;
    }

    /**
     * Whether history assistant {@code reasoning_content} should be excluded from outgoing
     * requests. An explicit {@code include_history_reasoning_content=false} also enables
     * the exclusion.
     *
     * @return true when history reasoning content must not be echoed back
     */
    @JsonIgnore
    public boolean shouldExcludeHistoryReasoningContent() {
        return isExcludeHistoryReasoningContent || Boolean.FALSE.equals(isIncludeHistoryReasoningContent);
    }

    public boolean isVerifySsl() {
        return verifySsl;
    }

    public String getSslCert() {
        return sslCert;
    }

    public Map<String, String> getHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        if (customHeaders != null) {
            customHeaders.forEach((key, value) -> {
                if (key != null && value != null) {
                    headers.put(key, Objects.toString(value));
                }
            });
        }
        return headers;
    }

    public void setHeaders(Map<String, String> headers) {
        this.customHeaders = headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
    }

    /**
     * Mirrors Python's {@code validate_client_provider} in
     * {@code openjiuwen/core/foundation/llm/schema/config.py}.
     *
     * @param provider provider string or enum value
     * @return normalized provider string
     */
    public static String normalizeClientProvider(Object provider) {
        if (provider == null) {
            return null;
        }
        if (provider instanceof ProviderType providerType) {
            return providerType.getValue();
        }
        String normalized = String.valueOf(provider).strip();
        if (normalized.isEmpty()) {
            return normalized;
        }
        ProviderType member = ProviderType.fromPythonMemberName(normalized);
        if (member != null) {
            return normalized;
        }
        ProviderType lowerValue = ProviderType.fromLowercaseValue(normalized);
        if (lowerValue != null) {
            return lowerValue.getValue();
        }
        List<String> supportedTypes = supportedTypes();
        if (supportedTypes.contains(normalized)) {
            return normalized;
        }
        if (DEFERRED_PARITY_PROVIDERS.contains(normalized)) {
            return normalized;
        }
        throw unavailableProvider(normalized);
    }

    private static RuntimeException unavailableProvider(String normalized) {
        throw ErrorHelper.buildError(
                StatusCode.MODEL_PROVIDER_INVALID,
                "error_msg",
                "unavailable model provider: " + normalized + ",and available providers are: " + supportedTypes()
        );
    }

    private static List<String> supportedTypes() {
        LinkedHashSet<String> supported = new LinkedHashSet<>();
        for (String name : ClientRegistry.getClientRegistry().listClients()) {
            if (name != null && name.startsWith("llm_")) {
                supported.add(name.substring(4));
            }
        }
        for (ProviderType providerType : ProviderType.values()) {
            supported.add(providerType.getValue());
        }
        return new ArrayList<>(supported);
    }

    @JsonAnyGetter
    public Map<String, Object> getExtraFields() {
        return extraFields;
    }

    @JsonAnySetter
    public void setExtraField(String key, Object value) {
        if (EXTRA_EXCLUDE_HISTORY_REASONING_CONTENT.equals(key)) {
            this.isExcludeHistoryReasoningContent = isTruthySwitch(value);
            return;
        }
        if (extraFields == null) {
            extraFields = new LinkedHashMap<>();
        }
        extraFields.put(key, value);
    }

    private static boolean isTruthySwitch(Object value) {
        if (value instanceof Boolean isBoolValue) {
            return isBoolValue;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    public static class ModelClientConfigBuilder {
        private String clientId = UUID.randomUUID().toString();
        private Object clientProvider;
        private String apiKey;
        private String apiBase;
        private double timeout = 60.0;
        private Double connectTimeoutSeconds;
        private Double streamIdleSeconds;
        private boolean isTimeoutExplicit;
        private boolean isMaxRetriesExplicit;
        private boolean isRetryOnRateLimitExplicit;
        private boolean isRetryOnTemporaryExplicit;
        private int maxRetries = 2;
        private boolean isRetryOnRateLimit = true;
        private boolean isRetryOnTemporary = true;
        private boolean verifySsl = true;
        private boolean isExcludeHistoryReasoningContent;
        private String sslCert;
        private Map<String, Object> customHeaders = new LinkedHashMap<>();
        private ModelHttpVersion httpVersion;
        private Map<String, Object> extraFields = new LinkedHashMap<>();

        protected ModelClientConfigBuilder() {
        }

        public ModelClientConfigBuilder clientId(String clientId) {
            this.clientId = clientId;
            return this;
        }

        public ModelClientConfigBuilder clientProvider(String clientProvider) {
            this.clientProvider = clientProvider;
            return this;
        }

        public ModelClientConfigBuilder clientProvider(ProviderType clientProvider) {
            this.clientProvider = clientProvider;
            return this;
        }

        public ModelClientConfigBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public ModelClientConfigBuilder apiBase(String apiBase) {
            this.apiBase = apiBase;
            return this;
        }

        public ModelClientConfigBuilder timeout(double timeout) {
            this.timeout = timeout;
            if (isNonDefaultLegacyTimeout(timeout)) {
                this.isTimeoutExplicit = true;
            }
            return this;
        }

        /**
         * Sets the connect-stage timeout; null means not configured.
         *
         * @param connectTimeoutSeconds connect timeout in seconds
         * @return this builder
         */
        public ModelClientConfigBuilder connectTimeoutSeconds(Double connectTimeoutSeconds) {
            this.connectTimeoutSeconds = connectTimeoutSeconds;
            return this;
        }

        /**
         * Sets the peer-silence idle timeout; null means not configured.
         *
         * @param streamIdleSeconds idle timeout in seconds
         * @return this builder
         */
        public ModelClientConfigBuilder streamIdleSeconds(Double streamIdleSeconds) {
            this.streamIdleSeconds = streamIdleSeconds;
            return this;
        }

        /**
         * Sets the max retry count with validation.
         *
         * @param maxRetries retry count, must be >= 0
         * @return this builder
         * @since 2026-10-19
         */
        public ModelClientConfigBuilder maxRetries(int maxRetries) {
            this.maxRetries = validateMaxRetries(maxRetries);
            this.isMaxRetriesExplicit = true;
            return this;
        }

        /**
         * Sets whether rate limited failures are retried.
         *
         * @param isRetryOnRateLimit retry switch for the rate limited category
         * @return this builder
         * @since 2026-10-19
         */
        public ModelClientConfigBuilder retryOnRateLimit(boolean isRetryOnRateLimit) {
            this.isRetryOnRateLimit = isRetryOnRateLimit;
            this.isRetryOnRateLimitExplicit = true;
            return this;
        }

        /**
         * Sets whether temporary failures are retried.
         *
         * @param isRetryOnTemporary retry switch for the temporary category
         * @return this builder
         * @since 2026-10-19
         */
        public ModelClientConfigBuilder retryOnTemporary(boolean isRetryOnTemporary) {
            this.isRetryOnTemporary = isRetryOnTemporary;
            this.isRetryOnTemporaryExplicit = true;
            return this;
        }

        public ModelClientConfigBuilder verifySsl(boolean verifySsl) {
            this.verifySsl = verifySsl;
            return this;
        }

        /**
         * Sets whether history assistant {@code reasoning_content} is excluded from
         * outgoing model requests.
         *
         * @param isExcludeHistoryReasoningContent true to stop echoing stored reasoning
         * @return this builder
         */
        public ModelClientConfigBuilder excludeHistoryReasoningContent(boolean isExcludeHistoryReasoningContent) {
            this.isExcludeHistoryReasoningContent = isExcludeHistoryReasoningContent;
            return this;
        }

        public ModelClientConfigBuilder sslCert(String sslCert) {
            this.sslCert = sslCert;
            return this;
        }

        public ModelClientConfigBuilder customHeaders(Map<String, Object> customHeaders) {
            this.customHeaders = customHeaders;
            return this;
        }

        public ModelClientConfigBuilder headers(Map<String, ?> headers) {
            this.customHeaders = new LinkedHashMap<>();
            if (headers != null) {
                headers.forEach((key, value) -> {
                    if (key != null && value != null) {
                        this.customHeaders.put(key, value);
                    }
                });
            }
            return this;
        }

        public ModelClientConfigBuilder httpVersion(ModelHttpVersion httpVersion) {
            this.httpVersion = httpVersion;
            return this;
        }

        public ModelClientConfigBuilder extraFields(Map<String, Object> extraFields) {
            this.extraFields = extraFields;
            return this;
        }

        public ModelClientConfig build() {
            ModelClientConfig config = new ModelClientConfig();
            config.clientId = clientId == null ? UUID.randomUUID().toString() : clientId;
            config.clientProvider = normalizeClientProvider(clientProvider);
            config.apiKey = apiKey;
            config.apiBase = apiBase;
            config.timeout = validatePositiveTimeout(timeout);
            config.connectTimeoutSeconds = connectTimeoutSeconds == null
                    ? null
                    : validateConnectTimeoutSeconds(connectTimeoutSeconds);
            config.streamIdleSeconds = streamIdleSeconds == null
                    ? null
                    : validateStreamIdleSeconds(streamIdleSeconds);
            config.isTimeoutExplicit = isTimeoutExplicit;
            config.maxRetries = validateMaxRetries(maxRetries);
            config.isMaxRetriesExplicit = isMaxRetriesExplicit;
            config.isRetryOnRateLimit = isRetryOnRateLimit;
            config.isRetryOnTemporary = isRetryOnTemporary;
            config.isRetryOnRateLimitExplicit = isRetryOnRateLimitExplicit;
            config.isRetryOnTemporaryExplicit = isRetryOnTemporaryExplicit;
            config.verifySsl = verifySsl;
            config.isExcludeHistoryReasoningContent = isExcludeHistoryReasoningContent;
            config.sslCert = sslCert;
            config.customHeaders = customHeaders == null ? null : new LinkedHashMap<>(customHeaders);
            config.httpVersion = httpVersion;
            config.extraFields = extraFields == null ? new LinkedHashMap<>() : new LinkedHashMap<>(extraFields);
            return config;
        }
    }

    public static final class Builder extends ModelClientConfigBuilder {
        private Builder() {
            super();
        }

        @Override
        public Builder clientId(String clientId) {
            super.clientId(clientId);
            return this;
        }

        @Override
        public Builder clientProvider(String clientProvider) {
            super.clientProvider(clientProvider);
            return this;
        }

        @Override
        public Builder clientProvider(ProviderType clientProvider) {
            super.clientProvider(clientProvider);
            return this;
        }

        @Override
        public Builder apiKey(String apiKey) {
            super.apiKey(apiKey);
            return this;
        }

        @Override
        public Builder apiBase(String apiBase) {
            super.apiBase(apiBase);
            return this;
        }

        @Override
        public Builder timeout(double timeout) {
            super.timeout(timeout);
            return this;
        }

        /**
         * Sets the connect-stage timeout; null means not configured.
         *
         * @param connectTimeoutSeconds connect timeout in seconds
         * @return this builder
         */
        @Override
        public Builder connectTimeoutSeconds(Double connectTimeoutSeconds) {
            super.connectTimeoutSeconds(connectTimeoutSeconds);
            return this;
        }

        /**
         * Sets the peer-silence idle timeout; null means not configured.
         *
         * @param streamIdleSeconds idle timeout in seconds
         * @return this builder
         */
        @Override
        public Builder streamIdleSeconds(Double streamIdleSeconds) {
            super.streamIdleSeconds(streamIdleSeconds);
            return this;
        }

        /**
         * Sets the max retry count with validation.
         *
         * @param maxRetries retry count, must be >= 0
         * @return this builder
         * @since 2026-10-19
         */
        @Override
        public Builder maxRetries(int maxRetries) {
            super.maxRetries(maxRetries);
            return this;
        }

        /**
         * Sets whether rate limited failures are retried.
         *
         * @param isRetryOnRateLimit retry switch for the rate limited category
         * @return this builder
         * @since 2026-10-19
         */
        @Override
        public Builder retryOnRateLimit(boolean isRetryOnRateLimit) {
            super.retryOnRateLimit(isRetryOnRateLimit);
            return this;
        }

        /**
         * Sets whether temporary failures are retried.
         *
         * @param isRetryOnTemporary retry switch for the temporary category
         * @return this builder
         * @since 2026-10-19
         */
        @Override
        public Builder retryOnTemporary(boolean isRetryOnTemporary) {
            super.retryOnTemporary(isRetryOnTemporary);
            return this;
        }

        @Override
        public Builder verifySsl(boolean verifySsl) {
            super.verifySsl(verifySsl);
            return this;
        }

        @Override
        public Builder sslCert(String sslCert) {
            super.sslCert(sslCert);
            return this;
        }

        @Override
        public Builder customHeaders(Map<String, Object> customHeaders) {
            super.customHeaders(customHeaders);
            return this;
        }

        @Override
        public Builder headers(Map<String, ?> headers) {
            super.headers(headers);
            return this;
        }

        @Override
        public Builder httpVersion(ModelHttpVersion httpVersion) {
            super.httpVersion(httpVersion);
            return this;
        }

        @Override
        public Builder extraFields(Map<String, Object> extraFields) {
            super.extraFields(extraFields);
            return this;
        }
    }

    private static double validatePositiveTimeout(double timeout) {
        if (Double.isNaN(timeout) || timeout <= 0.0D) {
            // Match Pydantic gt=0 message fragment used by Python ModelClientConfig.
            throw new IllegalArgumentException(
                    "Input should be greater than 0 [type=greater_than, input_value=" + timeout
                            + ", input_type=float]");
        }
        return timeout;
    }

    /**
     * Validates a configured connect timeout value.
     *
     * @param seconds candidate value
     * @return the same value when valid
     * @throws IllegalArgumentException when the value is NaN or outside [5, 15]
     */
    public static double validateConnectTimeoutSeconds(double seconds) {
        if (Double.isNaN(seconds) || seconds < CONNECT_MIN_SECONDS || seconds > CONNECT_MAX_SECONDS) {
            throw new IllegalArgumentException(
                    "connectTimeoutSeconds must be within [5, 15] seconds, got: " + seconds);
        }
        return seconds;
    }

    /**
     * Validates a configured stream idle timeout value.
     *
     * @param seconds candidate value
     * @return the same value when valid
     * @throws IllegalArgumentException when the value is NaN or outside [300, 900]
     */
    public static double validateStreamIdleSeconds(double seconds) {
        if (Double.isNaN(seconds) || seconds < IDLE_MIN_SECONDS || seconds > IDLE_MAX_SECONDS) {
            throw new IllegalArgumentException(
                    "streamIdleSeconds must be within [300, 900] seconds, got: " + seconds);
        }
        return seconds;
    }

    @Override
    public String toString() {
        return "ModelClientConfig{clientId='" + clientId + "', clientProvider='" + clientProvider
                + "', apiBase='" + apiBase + "'}";
    }
}
