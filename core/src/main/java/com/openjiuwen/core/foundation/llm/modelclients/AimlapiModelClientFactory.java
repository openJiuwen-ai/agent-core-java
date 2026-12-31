/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.modelclients;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;

/**
 * Default factory for the AI/ML API provider alias.
 *
 * <p>AI/ML API serves an OpenAI-compatible API at {@link #DEFAULT_API_BASE}; configure it with
 * {@code clientProvider("AIMLAPI")}, that base URL as {@code apiBase} and the AI/ML API key as
 * {@code apiKey} (sent as {@code Authorization: Bearer <key>}).</p>
 *
 * @since 0.1.7
 */
public class AimlapiModelClientFactory implements Model.ModelClientFactory {
    /**
     * OpenAI-compatible base URL of AI/ML API.
     */
    public static final String DEFAULT_API_BASE = "https://api.aimlapi.com/v1";

    /**
     * providerName.
     *
     * @return the result
     * @since 0.1.7
     */
    @Override
    public String providerName() {
        return ProviderType.AIMLAPI.getValue();
    }

    /**
     * create.
     *
     * @param modelConfig modelConfig
     * @param clientConfig clientConfig
     * @return the result
     * @since 0.1.7
     */
    @Override
    public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
        return new OpenAiCompatibleModelClient(modelConfig, clientConfig);
    }
}
