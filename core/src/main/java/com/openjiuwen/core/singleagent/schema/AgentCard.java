/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.core.common.schema.BaseCard;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent card format definition.
 *
 * <p>Mirrors Python's {@code AgentCard} in
 * {@code openjiuwen/core/single_agent/schema/agent_card.py}.</p>
 *
 * @since 2026-12-04
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentCard extends BaseCard {
    @JsonProperty("input_params")
    private Object inputParams;

    @JsonProperty("output_params")
    private Object outputParams;

    @JsonProperty("interface_url")
    private String interfaceUrl;

    public AgentCard() {
        super();
    }

    public AgentCard(String id, String name, String description) {
        super(id, name, description);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Object getInputParams() {
        return inputParams;
    }

    public void setInputParams(Object inputParams) {
        this.inputParams = inputParams;
    }

    public Object getOutputParams() {
        return outputParams;
    }

    public void setOutputParams(Object outputParams) {
        this.outputParams = outputParams;
    }

    public String getInterfaceUrl() {
        return interfaceUrl;
    }

    public void setInterfaceUrl(String interfaceUrl) {
        this.interfaceUrl = interfaceUrl;
    }

    @Override
    public ToolInfo toolInfo() {
        return ToolInfo.builder()
                .name(getName())
                .description(getDescription())
                .parameters(parametersMap(inputParams))
                .build();
    }

    private static Map<String, Object> parametersMap(Object value) {
        if (!(value instanceof Map<?, ?> rawMap)) {
            return Map.of();
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        rawMap.forEach((key, mapValue) -> normalized.put(String.valueOf(key), mapValue));
        return normalized;
    }

    public static class Builder {
        private String id;
        private String name = "";
        private String description = "";
        private Object inputParams;
        private Object outputParams;
        private String interfaceUrl;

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

        public Builder inputParams(Object inputParams) {
            this.inputParams = inputParams;
            return this;
        }

        public Builder outputParams(Object outputParams) {
            this.outputParams = outputParams;
            return this;
        }

        public Builder interfaceUrl(String interfaceUrl) {
            this.interfaceUrl = interfaceUrl;
            return this;
        }

        public AgentCard build() {
            AgentCard card = id == null ? new AgentCard() : new AgentCard(id, name, description);
            card.setName(name);
            card.setDescription(description);
            card.setInputParams(inputParams);
            card.setOutputParams(outputParams);
            card.setInterfaceUrl(interfaceUrl);
            return card;
        }
    }
}
