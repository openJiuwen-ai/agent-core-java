/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.context_evolver.core.context;

import com.openjiuwen.core.common.logging.LoggerProtocol;
import com.openjiuwen.core.common.logging.Loggers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mirrors Python's {@code ServiceContext} in
 * {@code openjiuwen/extensions/context_evolver/core/context/service_context.py}.
 */
public class ServiceContext {

    private static final LoggerProtocol LOGGER = Loggers.COMMON;
    private static final Map<String, Object> SHARED_SERVICES = new LinkedHashMap<>();

    private final Map<String, Object> services;

    public ServiceContext() {
        this(false);
    }

    private ServiceContext(boolean isIsolated) {
        this.services = isIsolated ? new LinkedHashMap<>() : SHARED_SERVICES;
        LOGGER.info("ServiceContext initialized");
    }

    /**
     * Creates a context whose services are visible only to the owning
     * instance. The default constructor intentionally keeps the historical
     * singleton behavior for existing standalone operations.
     */
    public static ServiceContext isolated() {
        return new ServiceContext(true);
    }

    public void registerService(String name, Object service) {
        services.put(name, service);
        LOGGER.info("Registered service: %s", name);
    }

    public Object getService(String name) {
        return services.get(name);
    }

    public Object getLlm() {
        return getService("llm");
    }

    public Object getEmbeddingModel() {
        return getService("embedding_model");
    }

    public Object getVectorStore() {
        return getService("vector_store");
    }

    public void clear() {
        services.clear();
        LOGGER.info("ServiceContext cleared");
    }

    @Override
    public String toString() {
        return "ServiceContext(services=" + List.copyOf(services.keySet()) + ")";
    }
}
