/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.rail;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.core.context.ModelContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Input data for before/after model call events.
 *
 * <p>Mirrors Python's {@code ModelCallInputs} in
 * {@code openjiuwen/core/single_agent/rail/base.py}.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ModelCallInputs implements EventInputs {
    private List<Object> messages = new ArrayList<>();
    private List<Object> tools;

    @JsonIgnore
    private final Map<String, String> requestHeaders = new LinkedHashMap<>();

    @JsonIgnore
    private final Map<String, String> optionalRequestHeaders = new LinkedHashMap<>();

    @JsonProperty("model_context")
    private ModelContext modelContext;

    private Object response;

    public static Builder builder() {
        return new Builder();
    }

    public List<Object> getMessages() {
        return messages;
    }

    public void setMessages(List<Object> messages) {
        this.messages = messages == null ? new ArrayList<>() : new ArrayList<>(messages);
    }

    public List<Object> getTools() {
        return tools;
    }

    public void setTools(List<Object> tools) {
        this.tools = tools == null ? null : new ArrayList<>(tools);
    }

    public ModelContext getModelContext() {
        return modelContext;
    }

    public void setModelContext(ModelContext modelContext) {
        this.modelContext = modelContext;
    }

    public Object getResponse() {
        return response;
    }

    public void setResponse(Object response) {
        this.response = response;
    }

    @JsonIgnore
    public Map<String, String> getRequestHeaders() {
        return new LinkedHashMap<>(requestHeaders);
    }

    public void setRequestHeaders(Map<String, String> headers) {
        requestHeaders.clear();
        mergeRequestHeaders(headers);
    }

    public void mergeRequestHeaders(Map<String, String> headers) {
        mergeHeaders(requestHeaders, headers);
    }

    public Map<String, String> consumeRequestHeaders() {
        Map<String, String> headers = new LinkedHashMap<>(requestHeaders);
        requestHeaders.clear();
        return headers;
    }

    /**
     * Advisory request headers (for example automatic trace propagation).
     *
     * <p>Unlike {@link #getRequestHeaders() explicit headers}, these may be dropped when the
     * resolved model client does not support request-level headers or when they collide with
     * caller-provided headers, so an observability enhancement never breaks a model call.</p>
     *
     * @return a copy of the advisory headers
     * @since 0.1.19
     */
    @JsonIgnore
    public Map<String, String> getOptionalRequestHeaders() {
        return new LinkedHashMap<>(optionalRequestHeaders);
    }

    /**
     * Merges advisory request headers with replace semantics (header names are case-insensitive).
     *
     * @param headers advisory headers to merge
     * @since 0.1.19
     */
    public void mergeOptionalRequestHeaders(Map<String, String> headers) {
        mergeHeaders(optionalRequestHeaders, headers);
    }

    /**
     * Takes and clears the advisory request headers.
     *
     * @return a copy of the advisory headers
     * @since 0.1.19
     */
    public Map<String, String> consumeOptionalRequestHeaders() {
        Map<String, String> headers = new LinkedHashMap<>(optionalRequestHeaders);
        optionalRequestHeaders.clear();
        return headers;
    }

    private static void mergeHeaders(Map<String, String> target, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        headers.forEach((name, value) -> {
            target.keySet().removeIf(existingName -> sameHeaderName(existingName, name));
            target.put(name, value);
        });
    }

    private static boolean sameHeaderName(String first, String second) {
        if (first == null) {
            return second == null;
        }
        return second != null && first.equalsIgnoreCase(second);
    }

    /**
     * Fluent builder matching the 930 Lombok {@code ModelCallInputs.builder()} surface.
     */
    public static final class Builder {
        private List<Object> messages;

        /**
         * Sets the model-call messages.
         *
         * @param messages messages to send
         * @return this builder
         */
        public Builder messages(List<Object> messages) {
            this.messages = messages;
            return this;
        }

        /**
         * Builds model-call inputs from the collected fields.
         *
         * @return a new inputs object
         */
        public ModelCallInputs build() {
            ModelCallInputs inputs = new ModelCallInputs();
            if (messages != null) {
                inputs.setMessages(messages);
            }
            return inputs;
        }
    }
}
