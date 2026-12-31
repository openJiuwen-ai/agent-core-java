/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.common.clients;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mirrors Python's {@code tests/unit_tests/core/common/clients/test_client_registry.py}.
 */
class ClientRegistryTest {

    @Test
    void registerClientFactory() {
        ClientRegistry registry = new ClientRegistry();
        registry.registerClient("test_client", "test", kwargs -> Map.of());

        assertTrue(registry.listClients().contains("test_test_client"));
    }

    @Test
    void registerClassAndInstantiate() {
        ClientRegistry registry = new ClientRegistry();
        registry.registerClass(TestDatabaseClient.class);

        assertTrue(registry.listClients().contains("database_mysql"));
        Object instance = registry.getClient("database_mysql", Map.of("host", "localhost"));
        TestDatabaseClient client = assertInstanceOf(TestDatabaseClient.class, instance);
        assertEquals("localhost", client.getConfig().get("host"));
    }

    @Test
    void getClientByNameAndType() {
        ClientRegistry registry = new ClientRegistry();
        Object sentinel = new Object();
        registry.registerClient("redis", "cache", kwargs -> sentinel);

        assertEquals(sentinel, registry.getClient("redis", "cache"));

        registry.unregister("redis", "cache");
    }

    @Test
    void getClientWithoutClientType() {
        ClientRegistry registry = new ClientRegistry();
        Object sentinel = new Object();
        registry.registerClient("default_client", null, kwargs -> sentinel);

        assertEquals(sentinel, registry.getClient("default_client", (String) null));
        registry.unregister("default_client", null);
    }

    @Test
    void getClientRejectsEmptyName() {
        ClientRegistry registry = new ClientRegistry();
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> registry.getClient(""));
        assertTrue(error.getMessage().contains("cannot be empty"));
    }

    @Test
    void getClientRejectsUnknownName() {
        ClientRegistry registry = new ClientRegistry();
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> registry.getClient("unknown"));
        assertTrue(error.getMessage().contains("Unknown client type"));
    }

    @Test
    void getClientSurfacesCreationFailure() {
        ClientRegistry registry = new ClientRegistry();
        registry.registerClient("failing", "test", kwargs -> {
            throw new Exception("Creation failed");
        });

        RuntimeException error = assertThrows(
                RuntimeException.class,
                () -> registry.getClient("failing", "test"));
        assertTrue(error.getMessage().contains("Failed to create client"));
    }

    @Test
    void unregisterRemovesClient() {
        ClientRegistry registry = new ClientRegistry();
        registry.registerClient("redis", "cache", kwargs -> Map.of());

        registry.unregister("redis", "cache");

        assertTrue(registry.listClients().stream().noneMatch("cache_redis"::equals));
    }

    @Test
    void unregisterRejectsUnknownClient() {
        ClientRegistry registry = new ClientRegistry();
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> registry.unregister("nonexistent"));
        assertTrue(error.getMessage().contains("not registered"));
    }

    @Test
    void listClientsReturnsRegisteredEntries() {
        ClientRegistry registry = new ClientRegistry();
        registry.registerClient("client1", "type1", kwargs -> Map.of());
        registry.registerClient("client2", "type2", kwargs -> Map.of());

        List<String> clients = registry.listClients();
        assertTrue(clients.contains("type1_client1"));
        assertTrue(clients.contains("type2_client2"));
    }

    @Test
    void concurrentRegisterClientAllowsExactlyOneWinner() throws Exception {
        ClientRegistry registry = new ClientRegistry();
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger registered = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        registry.registerClient("redis", "cache", kwargs -> "client");
                        registered.incrementAndGet();
                    } catch (IllegalArgumentException alreadyRegistered) {
                        rejected.incrementAndGet();
                    }
                    return null;
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
        } finally {
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(1, registered.get());
        assertEquals(threads - 1, rejected.get());
        assertEquals(List.of("cache_redis"), registry.listClients());
        assertEquals("client", registry.getClient("redis", "cache"));
    }

    @Test
    void concurrentRegisterDifferentClientsKeepsEveryEntry() throws Exception {
        ClientRegistry registry = new ClientRegistry();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                int index = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        registry.registerClient("client" + index, "type", kwargs -> index);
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
        assertEquals(threads, registry.listClients().size());
        for (int i = 0; i < threads; i++) {
            assertEquals(Integer.valueOf(i), registry.getClient("client" + i, "type"));
        }
    }

    @Test
    void concurrentRegisterClassRegistersOnceWithoutError() throws Exception {
        ClientRegistry registry = new ClientRegistry();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        registry.registerClass(TestDatabaseClient.class);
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
        assertEquals(List.of("database_mysql"), registry.listClients());
        assertInstanceOf(TestDatabaseClient.class,
                registry.getClient("database_mysql", Map.of("host", "localhost")));
    }

    @Test
    void baseClientCarriesConfigMetadataAndNoopLifecycle() {
        BaseClient client = new BaseClient(Map.of("key", "value"));

        assertEquals("value", client.getConfig().get("key"));
        assertNotNull(client.getMetadata());
        assertEquals(client, client.enter());
        assertTrue(client.close().join());
    }

    private static final class TestDatabaseClient extends BaseClient {
        private static final String __client_name__ = "mysql";
        private static final String __client_type__ = "database";

        private TestDatabaseClient(Map<String, Object> kwargs) {
            super(kwargs);
        }
    }
}
