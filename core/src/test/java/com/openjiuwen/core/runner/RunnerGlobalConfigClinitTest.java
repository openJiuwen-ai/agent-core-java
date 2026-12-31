/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner;

import com.openjiuwen.core.session.checkpointer.CheckpointerConfig;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Reproduces the fresh-JVM ordering where middleware adapters write the global
 * {@link RunnerConfig} (for example the Redis checkpointer config) before the
 * {@code Runner} class is initialized. Historically the static initializer
 * replaced the global config with {@code DEFAULT_RUNNER_CONFIG}, silently
 * dropping the checkpointer config: sessions then fell back to the in-memory
 * checkpointer and Redis never saw session state keys.
 *
 * <p>{@code Runner} class initialization happens once per loader, so the test
 * loads a private copy of the class through a selective-delegating class
 * loader: only {@code Runner} (and its host-class copies that must see the
 * same statics) are defined in the child loader, every other class is
 * delegated to this test's loader. {@code RunnerConfig} is therefore shared
 * process-globally, mirroring a fresh JVM where the config is written before
 * anything touches {@code Runner}.</p>
 */
class RunnerGlobalConfigClinitTest {

    /**
     * Classes defined by the child loader. {@code Runner} and its nested
     * {@code RunnerImpl} must be redefined in the child loader so the static
     * initializer runs again and the two classes share one loader (package-
     * private access between them fails across loaders). Every other type
     * delegates so {@code RunnerConfig} statics stay shared.
     */
    private static final String[] CHILD_CLASSES = {
        "com.openjiuwen.core.runner.Runner",
        "com.openjiuwen.core.runner.Runner$RunnerImpl",
    };

    /**
     * Loader delegating everything except {@link #CHILD_CLASSES} to the test
     * class's loader, so the child redefines only {@code Runner}.
     */
    static final class SelectiveClassLoader extends ClassLoader {
        private final ClassLoader delegate;

        SelectiveClassLoader(ClassLoader delegate) {
            super(null);
            this.delegate = delegate;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                for (String childClass : CHILD_CLASSES) {
                    if (name.equals(childClass)) {
                        Class<?> loaded = findLoadedClass(name);
                        if (loaded == null) {
                            loaded = defineChildClass(name);
                        }
                        if (resolve) {
                            resolveClass(loaded);
                        }
                        return loaded;
                    }
                }
                return delegate.loadClass(name);
            }
        }

        private Class<?> defineChildClass(String name) throws ClassNotFoundException {
            String resource = name.replace('.', '/') + ".class";
            try (var stream = delegate.getResourceAsStream(resource)) {
                assertNotNull(stream, "class resource not found: " + resource);
                byte[] bytes = stream.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (java.io.IOException exception) {
                throw new ClassNotFoundException(name, exception);
            }
        }
    }

    /**
     * Sets the global config the way service adapters do before Runner starts,
     * then touches Runner for the first time (static initialization), and
     * asserts the global config survives.
     */
    @Test
    @DisplayName("Runner static init adopts pre-set global config instead of replacing it")
    void runnerStaticInitKeepsPresetGlobalConfig() throws Exception {
        // Given: middleware adapter writes a Redis checkpointer config into the
        // process-global RunnerConfig before anything touches Runner.
        RunnerConfig redisConfig = RunnerConfig.builder()
                .distributedMode(false)
                .checkpointerConfig(new CheckpointerConfig("redis",
                        Map.of("url", "redis://localhost:6379")))
                .build();
        RunnerConfig.setRunnerConfig(redisConfig);

        try {
            // When: a fresh class loader initializes Runner for the first time
            // (mirrors Runner.start() being the first Runner touch in a fresh JVM).
            Class<?> runnerCopy = new SelectiveClassLoader(RunnerGlobalConfigClinitTest.class.getClassLoader())
                    .loadClass("com.openjiuwen.core.runner.Runner");

            // Then: the global config still carries the Redis checkpointer config.
            Object adopted = runnerCopy.getMethod("getConfig").invoke(null);
            assertNotNull(adopted);
            CheckpointerConfig checkpointer = ((RunnerConfig) adopted).getCheckpointerConfig();
            assertNotNull(checkpointer, "static init must not drop the pre-set checkpointer config");
            assertEquals("redis", checkpointer.getType());
            assertSame(redisConfig, RunnerConfig.getRunnerConfig(),
                    "static init must not replace the global RunnerConfig instance");
        } finally {
            RunnerConfig.setRunnerConfig(null);
        }
    }

    /**
     * Without a pre-set global config the static initializer still lands on
     * the documented default (non-distributed, no checkpointer config).
     */
    @Test
    @DisplayName("Runner static init without preset config keeps default semantics")
    void runnerStaticInitWithoutPresetKeepsDefault() throws Exception {
        RunnerConfig.setRunnerConfig(null);

        try {
            Class<?> runnerCopy = new SelectiveClassLoader(RunnerGlobalConfigClinitTest.class.getClassLoader())
                    .loadClass("com.openjiuwen.core.runner.Runner");

            Object config = runnerCopy.getMethod("getConfig").invoke(null);
            assertNotNull(config);
            assertEquals(false, ((RunnerConfig) config).isDistributedMode());
        } finally {
            RunnerConfig.setRunnerConfig(null);
        }
    }
}
