/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.tool;

import com.fasterxml.jackson.annotation.JsonInclude;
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
 *
 * @since 2026-12-04
 */
public class ToolCard extends BaseCard {
    private Map<String, Object> inputParams = new LinkedHashMap<>();
    private Map<String, Object> properties = new LinkedHashMap<>();
    private boolean isParallelSafe = true;
    private boolean isStateless;
    private boolean isIdempotent;

    /**
     * Trust declaration for tool-result guarding (FEAT-070).
     *
     * <p>Three states: {@code null} = undeclared (results enter the guard
     * pipeline), {@code TRUE} = trusted (results pass through unmodified),
     * {@code FALSE} = explicitly distrusted (results are sanitized and
     * wrapped). Serialized JSON omits the field when null, so legacy cards
     * without the field stay undeclared and existing serialization output
     * is unchanged.</p>
     */
    private Boolean isTrusted;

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
     * Returns the trust declaration for tool-result guarding.
     *
     * @return {@code null} = undeclared, {@code TRUE} = trusted (exempt),
     *         {@code FALSE} = explicitly distrusted
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getTrusted() {
        return isTrusted;
    }

    /**
     * Sets the trust declaration for tool-result guarding.
     *
     * @param isTrusted three-state declaration; {@code null} keeps the card undeclared
     */
    public void setTrusted(Boolean isTrusted) {
        this.isTrusted = isTrusted;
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
                && Objects.equals(isTrusted, toolCard.isTrusted);
    }

    /**
     * hashCode.
     *
     * @return the hash code consistent with {@link #equals(Object)}
     */
    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), inputParams, properties, isParallelSafe, isStateless, isIdempotent,
                isTrusted);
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
         * Declares tool-result trust for the guard pipeline.
         *
         * @param isTrusted three-state declaration ({@code null} = undeclared)
         * @return this builder
         */
        public Builder trusted(Boolean isTrusted) {
            this.isTrusted = isTrusted;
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
            if (isTrusted != null) {
                card.setTrusted(isTrusted);
            }
            return card;
        }
    }
}
