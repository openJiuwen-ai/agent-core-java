/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.common.clients.ClientRegistry;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.testsupport.ModelRegistryIsolation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@ExtendWith(ModelRegistryIsolation.class)
class ModelFactoryRegistrationTest {
    @Test
    @DisplayName("Built-in OpenAI-compatible providers are available without manual registration")
    void testBuiltInProvidersAreRegistered() {
        ModelRequestConfig requestConfig = ModelRequestConfig.builder().modelName("demo-model").build();

        for (String provider : List.of("OpenAI", "OpenRouter", "SiliconFlow", "DashScope")) {
            assertDoesNotThrow(() -> new Model(newClientConfig(provider), requestConfig),
                    () -> "Provider should be available by default: " + provider);
        }
    }

    @Test
    @DisplayName("Unsupported provider still reports the registered provider set")
    void testUnsupportedProviderErrorListsBuiltInProviders() {
        BaseError error = assertThrows(BaseError.class,
                () -> new Model(newClientConfig("UnknownProvider"), ModelRequestConfig.builder().build()));

        assertTrue(error.getMessage().contains("OpenAI"));
        assertTrue(error.getMessage().contains("OpenRouter"));
        assertTrue(error.getMessage().contains("SiliconFlow"));
        assertTrue(error.getMessage().contains("DashScope"));
    }

    @Test
    @DisplayName("Concurrent factory registration for one provider stays consistent and never throws")
    void testConcurrentFactoryRegistrationIsThreadSafe() throws Exception {
        String provider = "ConcurrentTestProvider";
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        Model.registerFactory(new Model.ModelClientFactory() {
                            @Override
                            public String providerName() {
                                return provider;
                            }

                            @Override
                            public Model.ModelClient create(ModelRequestConfig modelConfig,
                                    ModelClientConfig modelClientConfig) {
                                return null;
                            }
                        });
                    } catch (Throwable failure) {
                        failures.add(failure);
                    }
                    return null;
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertTrue(failures.isEmpty(), () -> "concurrent registration failed: " + failures);
        assertTrue(ClientRegistry.getClientRegistry().isRegistered(provider, "llm"));
    }

    private static ModelClientConfig newClientConfig(String provider) {
        return ModelClientConfig.builder().clientProvider(provider).apiKey("test-key").apiBase("https://example.com/v1")
                .verifySsl(false).build();
    }
}
