/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.tool;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.core.common.schema.BaseCard;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Tool metadata card.
 *
 * <p>Mirrors Python's {@code ToolCard} in
 * {@code openjiuwen/core/foundation/tool/base.py}.</p>
 *
 * <p>Builder compatibility supports Python's {@code OpenApiClient} cards in
 * {@code openjiuwen/core/foundation/tool/mcp/client/openapi_client.py}.</p>
 */
public class ToolCard extends BaseCard {
    private Map<String, Object> inputParams = new LinkedHashMap<>();
    private Map<String, Object> properties = new LinkedHashMap<>();
    private boolean isParallelSafe = true;
    private boolean isStateless;
    private boolean isIdempotent;

    /**
     * Trust declaration for tool-result guarding.
     *
     * <p>Three internal states: {@code null} = undeclared, {@code TRUE} =
     * exemption application (still needs a host-allowlist hit — dual
     * validation), {@code FALSE} = explicitly distrusted (hard veto). A
     * declared value of null (a present JSON key without a value, or an
     * explicit programmatic empty declaration) is a declaration without a
     * value and reads as FALSE. The raw declaration is bound to the JSON
     * field directly; code consumers read the card-side verdict via
     * {@link #getTrusted()}.</p>
     */
    @JsonProperty("trusted")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean isTrusted;

    /**
     * Whether the trusted attribute was ever declared (setter invoked or
     * trustedDeclared key read). Serialized under {@code trustedDeclared}
     * only when true; the JSON binding is one-way — a declaration can be
     * added, never removed, so contradictory keys cannot disarm a veto.
     */
    @JsonProperty("trustedDeclared")
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private boolean isTrustedDeclared;

    /**
     * Whether the tool can be unloaded while the process keeps running.
     *
     * <p>Defaults to {@code true} because the overwhelming majority of tools are stateless wrappers.
     * A tool that pins process-wide resources declares {@code false}, and the plugin platform then
     * defers its removal to the next restart rather than producing a half-unloaded tool whose closures
     * still reference a closed class loader.</p>
     *
     * <p>Stored as {@code null} for the default so JSON serialization omits the field on cards that
     * never changed the default, keeping legacy output byte-identical.</p>
     */
    private Boolean isUnloadable;

    /**
     * Whether the tool can be reloaded after being unloaded.
     *
     * <p>Defaults to {@code true}. Meaningful only when the tool is unloadable.</p>
     */
    private Boolean isReloadable;

    /**
     * Owning plugin id, {@code null} for a platform built-in tool.
     *
     * <p>Lets unload bookkeeping attribute a tool to the plugin that contributed it, which is what makes
     * "unload everything plugin X added" possible without a separate index.</p>
     */
    private String pluginId;

    public ToolCard() {
        super();
    }

    public ToolCard(String id, String name, String description) {
        super(id, name, description);
    }

    public ToolCard(String id, String name, String description, Map<String, Object> inputParams) {
        this(id, name, description, inputParams, null);
    }

    public ToolCard(String id, String name, String description,
                    Map<String, Object> inputParams, Map<String, Object> properties) {
        super(id, name, description);
        setInputParams(inputParams);
        setProperties(properties);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Map<String, Object> getInputParams() {
        return inputParams;
    }

    public void setInputParams(Map<String, Object> inputParams) {
        // Prefer caller reference when the map is already mutable (Python assigns directly).
        // Copy unmodifiable maps (e.g. Map.of) so getters remain mutable per ToolCard instance.
        if (inputParams == null) {
            this.inputParams = new LinkedHashMap<>();
            return;
        }
        if (inputParams instanceof LinkedHashMap || inputParams instanceof HashMap) {
            this.inputParams = inputParams;
            return;
        }
        this.inputParams = new LinkedHashMap<>(inputParams);
    }

    public Map<String, Object> getProperties() {
        return properties;
    }

    public void setProperties(Map<String, Object> properties) {
        if (properties == null) {
            this.properties = new LinkedHashMap<>();
            return;
        }
        if (properties instanceof LinkedHashMap || properties instanceof HashMap) {
            this.properties = properties;
            return;
        }
        this.properties = new LinkedHashMap<>(properties);
    }

    public boolean isParallelSafe() {
        return isParallelSafe;
    }

    public void setParallelSafe(boolean isParallelSafe) {
        this.isParallelSafe = isParallelSafe;
    }

    public boolean isStateless() {
        return isStateless;
    }

    public void setStateless(boolean isStateless) {
        this.isStateless = isStateless;
    }

    public boolean isIdempotent() {
        return isIdempotent;
    }

    public void setIdempotent(boolean isIdempotent) {
        this.isIdempotent = isIdempotent;
    }

    /**
     * Sets the trust declaration for tool-result guarding. Every invocation
     * marks the attribute declared: an empty value (null) is a declaration
     * without a value, not an undeclared card. An absent JSON key never
     * invokes this setter, so legacy cards without the field stay undeclared.
     *
     * @param isTrusted declaration value; {@code null} = declared without a value
     */
    @JsonProperty("trusted")
    public void setTrusted(Boolean isTrusted) {
        this.isTrusted = isTrusted;
        this.isTrustedDeclared = true;
    }

    /**
     * JSON binding of the declaration flag. Package private on purpose:
     * external code has no business flipping it, Jackson reaches it through
     * the annotation. One-way (OR) semantics — the declaration survives
     * contradictory key pairs and key order.
     *
     * @param isDeclared declaration flag carried by the trustedDeclared key
     */
    @JsonProperty("trustedDeclared")
    void setTrustedDeclared(boolean isDeclared) {
        this.isTrustedDeclared = this.isTrustedDeclared || isDeclared;
    }

    /**
     * Returns the card-side verdict for the guard pipeline: {@code true} =
     * the declaration does not veto (undeclared, or declared TRUE — both
     * still need the host-allowlist hit), {@code false} = hard veto
     * (declared FALSE, or declared without a value). Hosts consume this
     * verdict through their trusted lookup; the raw declaration is bound to
     * the trusted JSON field only and has no code-level read accessor.
     *
     * @return whether the declaration side passes
     */
    @JsonIgnore
    public boolean getTrusted() {
        return !isTrustedDeclared || Boolean.TRUE.equals(isTrusted);
    }

    /**
     * Whether the tool can be unloaded at runtime.
     *
     * @return {@code true} when the tool supports runtime removal
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isUnloadable() {
        return isUnloadable == null || isUnloadable;
    }

    /**
     * JSON view of the unload flag, omitted while it holds the default value.
     *
     * @return {@code null} for the default, otherwise the declared value
     */
    @com.fasterxml.jackson.annotation.JsonProperty("unloadable")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getUnloadableSetting() {
        return isUnloadable;
    }

    /**
     * Declares whether the tool can be unloaded at runtime.
     *
     * @param isUnloadable {@code false} to require a restart for removal
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public void setUnloadable(boolean isUnloadable) {
        this.isUnloadable = isUnloadable ? null : Boolean.FALSE;
    }

    /**
     * JSON setter for the unload flag.
     *
     * @param isUnloadable the declared value, {@code null} for the default
     */
    @com.fasterxml.jackson.annotation.JsonProperty("unloadable")
    public void setUnloadableSetting(Boolean isUnloadable) {
        this.isUnloadable = isUnloadable;
    }

    /**
     * Whether the tool can be reloaded after removal.
     *
     * @return {@code true} when the tool supports reloading
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isReloadable() {
        return isReloadable == null || isReloadable;
    }

    /**
     * JSON view of the reload flag, omitted while it holds the default value.
     *
     * @return {@code null} for the default, otherwise the declared value
     */
    @com.fasterxml.jackson.annotation.JsonProperty("reloadable")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getReloadableSetting() {
        return isReloadable;
    }

    /**
     * Declares whether the tool can be reloaded after removal.
     *
     * @param isReloadable {@code false} to require a restart for reload
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public void setReloadable(boolean isReloadable) {
        this.isReloadable = isReloadable ? null : Boolean.FALSE;
    }

    /**
     * JSON setter for the reload flag.
     *
     * @param isReloadable the declared value, {@code null} for the default
     */
    @com.fasterxml.jackson.annotation.JsonProperty("reloadable")
    public void setReloadableSetting(Boolean isReloadable) {
        this.isReloadable = isReloadable;
    }

    /**
     * The plugin that contributes this tool.
     *
     * @return the plugin id, or {@code null} for a platform built-in
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPluginId() {
        return pluginId;
    }

    /**
     * Attributes this tool to a plugin.
     *
     * @param pluginId the plugin id, {@code null} for a platform built-in
     */
    public void setPluginId(String pluginId) {
        this.pluginId = pluginId;
    }

    /**
     * Whether removing this tool requires a process restart.
     *
     * @return {@code true} when the tool is not unloadable
     */
    public boolean requiresRestart() {
        return !isUnloadable();
    }

    /**
     * Build the tool function-calling descriptor.
     *
     * @return tool information with this card's name, description, and input parameters
     */
    @Override
    public ToolInfo toolInfo() {
        return ToolInfo.builder()
                .name(getName())
                .description(getDescription())
                .parameters(inputParams != null ? inputParams : Map.of())
                .build();
    }

    public ToolInfo tool_info() {
        return toolInfo();
    }

    @Override
    public String toString() {
        return toStr();
    }

    /**
     * equals.
     *
     * <p>Value equality over the declaration surface: the base identity
     * (id, name, description) plus the parameter and property maps and
     * the parallel-safe/stateless/idempotent flags. Used by the
     * ability-declaration reuse check when a second registration claims
     * an existing equivalent tool.</p>
     *
     * @param other the object to compare against
     * @return whether the two cards declare the same tool
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || getClass() != other.getClass()) {
            return false;
        }
        ToolCard toolCard = (ToolCard) other;
        return super.equals(other)
                && Objects.equals(inputParams, toolCard.inputParams)
                && Objects.equals(properties, toolCard.properties)
                && isParallelSafe == toolCard.isParallelSafe
                && isStateless == toolCard.isStateless
                && isIdempotent == toolCard.isIdempotent
                && Objects.equals(isTrusted, toolCard.isTrusted)
                && isTrustedDeclared == toolCard.isTrustedDeclared
                && isUnloadable() == toolCard.isUnloadable()
                && isReloadable() == toolCard.isReloadable()
                && Objects.equals(pluginId, toolCard.pluginId);
    }

    /**
     * hashCode.
     *
     * @return the hash code consistent with {@link #equals(Object)}
     */
    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), inputParams, properties, isParallelSafe, isStateless, isIdempotent,
                isTrusted, isTrustedDeclared, isUnloadable(), isReloadable(), pluginId);
    }

    /**
     * Builder kept for compatibility with existing translated Java callers.
     *
     * <p>Mirrors Python's {@code ToolCard} construction in
     * {@code openjiuwen/core/foundation/tool/base.py}.</p>
     *
     * <p>Supports Python's {@code OpenApiClient} card compatibility in
     * {@code openjiuwen/core/foundation/tool/mcp/client/openapi_client.py}.</p>
     */
    public static class Builder {
        private String id;
        private String name = "";
        private String description = "";
        private Map<String, Object> inputParams;
        private Map<String, Object> properties;
        private Boolean isParallelSafe;
        private Boolean isStateless;
        private Boolean isIdempotent;
        private Boolean isTrusted;
        private boolean isTrustedDeclared;
        private Boolean isUnloadable;
        private Boolean isReloadable;
        private String pluginId;

        protected Builder() {
        }

        public Builder id(String id) {
            this.id = id;
            return this;
        }

        public Builder name(String name) {
            this.name = name != null ? name : "";
            return this;
        }

        public Builder description(String description) {
            this.description = description != null ? description : "";
            return this;
        }

        public Builder inputParams(Map<String, Object> inputParams) {
            this.inputParams = inputParams;
            return this;
        }

        public Builder properties(Map<String, Object> properties) {
            this.properties = properties;
            return this;
        }

        /**
         * Explicitly declares the tool parallel-safe (same as {@code parallelSafe(true)}).
         *
         * @return this builder
         */
        public Builder parallelSafe() {
            this.isParallelSafe = true;
            return this;
        }

        /**
         * Explicitly declares the tool must not run concurrently with sibling calls.
         *
         * <p>Use for tools that write shared state, session directories, or external
         * side effects. Unknown tools are also treated as serial by the dispatcher.</p>
         *
         * @return this builder
         */
        public Builder notParallelSafe() {
            this.isParallelSafe = false;
            return this;
        }

        public Builder parallelSafe(boolean isParallelSafe) {
            this.isParallelSafe = isParallelSafe;
            return this;
        }

        public Builder stateless(boolean isStateless) {
            this.isStateless = isStateless;
            return this;
        }

        public Builder idempotent(boolean isIdempotent) {
            this.isIdempotent = isIdempotent;
            return this;
        }

        /**
         * Declares tool-result trust for the guard pipeline. Invoking this
         * method marks the attribute declared; a {@code null} argument is a
         * declaration without a value and lands as a hard veto.
         *
         * @param isTrusted declaration value; {@code null} = declared without a value
         * @return this builder
         */
        public Builder trusted(Boolean isTrusted) {
            this.isTrusted = isTrusted;
            this.isTrustedDeclared = true;
            return this;
        }

        /**
         * Declares whether the tool can be unloaded at runtime.
         *
         * @param isUnloadable {@code false} to require a restart for removal
         * @return this builder
         */
        public Builder unloadable(boolean isUnloadable) {
            this.isUnloadable = isUnloadable;
            return this;
        }

        /**
         * Declares whether the tool can be reloaded after removal.
         *
         * @param isReloadable {@code false} to require a restart for reload
         * @return this builder
         */
        public Builder reloadable(boolean isReloadable) {
            this.isReloadable = isReloadable;
            return this;
        }

        /**
         * Attributes the tool to a plugin.
         *
         * @param pluginId the plugin id, {@code null} for a platform built-in
         * @return this builder
         */
        public Builder pluginId(String pluginId) {
            this.pluginId = pluginId;
            return this;
        }

        public ToolCard build() {
            ToolCard card = id == null ? new ToolCard() : new ToolCard(id, name, description);
            card.setName(name);
            card.setDescription(description);
            card.setInputParams(inputParams);
            card.setProperties(properties);
            if (isParallelSafe != null) {
                card.setParallelSafe(isParallelSafe);
            }
            if (isStateless != null) {
                card.setStateless(isStateless);
            }
            if (isIdempotent != null) {
                card.setIdempotent(isIdempotent);
            }
            if (isTrustedDeclared) {
                card.setTrusted(isTrusted);
            }
            if (isUnloadable != null) {
                card.setUnloadable(isUnloadable);
            }
            if (isReloadable != null) {
                card.setReloadable(isReloadable);
            }
            if (pluginId != null) {
                card.setPluginId(pluginId);
            }
            return card;
        }
    }
}
