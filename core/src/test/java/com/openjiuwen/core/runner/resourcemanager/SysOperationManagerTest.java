/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.resourcemanager;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mirrors Python tests for
 * {@code openjiuwen/core/runner/resources_manager/sys_operation_manager.py}.
 */
class SysOperationManagerTest {

    @Test
    void addGetAndRemoveLocalSysOperation() {
        SysOperationManager manager = new SysOperationManager();
        SysOperation operation = new SysOperation(new SysOperationCard("local-1", OperationMode.LOCAL, null));

        manager.addSysOperation("local-1", operation);

        assertSame(operation, manager.getSysOperation("local-1"));
        assertSame(operation, manager.removeSysOperation("local-1"));
        assertNull(manager.getSysOperation("local-1"));
    }

    @Test
    void nullIdsAndDuplicateIdsUsePythonErrorStatus() {
        SysOperationManager manager = new SysOperationManager();
        SysOperation operation = new SysOperation(new SysOperationCard("local-1", OperationMode.LOCAL, null));

        BaseError addError = assertThrows(BaseError.class, () -> manager.addSysOperation(null, operation));
        assertEquals(StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR, addError.getStatus());

        manager.addSysOperation("local-1", operation);
        BaseError duplicateError = assertThrows(BaseError.class, () -> manager.addSysOperation("local-1", operation));
        assertEquals(StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR, duplicateError.getStatus());

        BaseError getError = assertThrows(BaseError.class, () -> manager.getSysOperation(null));
        assertEquals(StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR, getError.getStatus());

        BaseError removeError = assertThrows(BaseError.class, () -> manager.removeSysOperation(null));
        assertEquals(StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR, removeError.getStatus());
    }

    @Test
    void sandboxIsolationKeyConflictIsRejectedUntilOwnerIsRemoved() {
        SysOperationManager manager = new SysOperationManager();
        SysOperation first = sandboxOperation("sandbox-1");
        SysOperation second = sandboxOperation("sandbox-2");

        manager.addSysOperation("sandbox-1", first);

        IllegalArgumentException conflict = assertThrows(IllegalArgumentException.class,
                () -> manager.addSysOperation("sandbox-2", second));
        assertTrue(conflict.getMessage().contains("sandbox-1"));
        assertTrue(conflict.getMessage().contains("sandbox-2"));

        assertSame(first, manager.removeSysOperation("sandbox-1"));
        manager.addSysOperation("sandbox-2", second);

        assertSame(second, manager.getSysOperation("sandbox-2"));
        assertEquals("sandbox-2", manager.getSandboxKeyOwnerSnapshot().get(second.getIsolationKeyTemplate()));
    }

    @Test
    void concurrentSameIsolationKeyKeepsSingleOwner() throws Exception {
        int rounds = 400;
        int threads = 8;
        ExecutorService pool = newPool(threads, "sysop-mgr-isolation");
        try {
            for (int round = 0; round < rounds; round++) {
                SysOperationManager manager = new SysOperationManager();
                CountDownLatch ready = new CountDownLatch(threads);
                CountDownLatch go = new CountDownLatch(1);
                AtomicInteger successes = new AtomicInteger();
                List<Future<?>> futures = new ArrayList<>();
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    String id = "sandbox-" + round + "-" + i;
                    ids.add(id);
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        try {
                            manager.addSysOperation(id, sandboxOperation(id));
                            successes.incrementAndGet();
                        } catch (IllegalArgumentException | BaseError ignored) {
                            // losers must fail visibly after the winner is registered
                        }
                        return null;
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                for (Future<?> future : futures) {
                    future.get(5, TimeUnit.SECONDS);
                }
                int present = 0;
                for (String id : ids) {
                    if (manager.getSysOperation(id) != null) {
                        present++;
                    }
                }
                assertEquals(1, successes.get(), "round " + round + " must accept exactly one registration");
                assertEquals(1, present, "round " + round + " must keep exactly one sandbox operation");
                assertEquals(1, manager.getSandboxKeyOwnerSnapshot().size(),
                        "round " + round + " must keep exactly one isolation-key owner");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDistinctIsolationKeysAllRegister() throws Exception {
        int threads = 8;
        SysOperationManager manager = new SysOperationManager();
        ExecutorService pool = newPool(threads, "sysop-mgr-distinct");
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                String id = "distinct-" + i;
                String prefix = "iso-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    manager.addSysOperation(id, sandboxOperation(id, prefix));
                    successes.incrementAndGet();
                    return null;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(threads, successes.get());
        assertEquals(threads, manager.getSandboxKeyOwnerSnapshot().size());
        for (int i = 0; i < threads; i++) {
            assertTrue(manager.getSysOperation("distinct-" + i) != null);
        }
    }

    private static ExecutorService newPool(int threads, String poolName) {
        AtomicInteger seq = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(threads * 2), runnable -> {
                    Thread thread = new Thread(runnable, poolName + "-" + seq.incrementAndGet());
                    thread.setUncaughtExceptionHandler((failedThread, error) ->
                            System.err.println("Uncaught exception in " + failedThread.getName()
                                    + ": " + error.getMessage()));
                    return thread;
                });
    }

    private static SysOperation sandboxOperation(String id) {
        return sandboxOperation(id, "shared");
    }

    private static SysOperation sandboxOperation(String id, String prefix) {
        SysOperationCard card = new SysOperationCard();
        card.setId(id);
        card.setMode(OperationMode.SANDBOX);
        card.setGatewayConfig(SandboxGatewayConfig.builder()
                .isolation(SandboxIsolationConfig.builder()
                        .containerScope(ContainerScope.SYSTEM)
                        .prefix(prefix)
                        .build())
                .launcherConfig(SandboxLauncherConfig.builder()
                        .launcherType("pre_deploy")
                        .sandboxType("aio")
                        .build())
                .build());
        return new SysOperation(card);
    }
}
