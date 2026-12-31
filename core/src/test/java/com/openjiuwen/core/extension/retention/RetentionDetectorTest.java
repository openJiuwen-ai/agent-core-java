package com.openjiuwen.core.extension.retention;

import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.extension.classloader.PluginClassLoader;
import com.openjiuwen.core.events.EventBusImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the three-ledger residue detection that makes leaks deterministic on the JVM instead of leaving
 * them to surface as metaspace exhaustion.
 */
class RetentionDetectorTest {

    @Test
    @DisplayName("a clean uninstall reports no residue")
    void cleanStateHasNoRetention() {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);

        RetentionReport report = detector.detect("com.example.clean");

        assertThat(report.hasRetention()).isFalse();
        assertThat(report.totalRetained()).isZero();
    }

    @Test
    @DisplayName("ledger 1 catches handlers still registered under the plugin id")
    void detectsHandlerRetention() {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);

        // The plugin's real registration path attributes handlers to its own id, so a leftover
        // handler is attributed rather than being filed under the platform owner.
        String handlerId = bus.registerEventHandlers("com.example.plugin",
                List.of(new com.openjiuwen.core.events.HandlerDeclaration(
                        EventTypes.TOOL_CALL, (input, output) -> null))).get(0);

        assertThat(detector.detectHandlerRetention("com.example.plugin")).hasSize(1);
        assertThat(detector.detect("com.example.plugin").hasRetention()).isTrue();

        // A different plugin id must report clean.
        assertThat(detector.detect("com.example.other").hasRetention()).isFalse();

        bus.unregisterEventHandler(handlerId);
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).isEmpty();
        assertThat(detector.detect("com.example.plugin").hasRetention()).isFalse();
    }

    @Test
    @DisplayName("ledger 1 ignores platform-owned handlers when inspecting a plugin")
    void platformHandlersAreNotPluginResidue() {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);

        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> null, null, HandlerLevel.CORE);

        assertThat(detector.detectHandlerRetention("com.example.plugin")).isEmpty();
    }

    @Test
    @DisplayName("ledger 2 catches a live thread named after the plugin")
    void detectsThreadRetention() throws Exception {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);
        String pluginId = "com.example.threaded";

        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch stop = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            running.countDown();
            try {
                stop.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "plugin-worker-" + pluginId);
        worker.set(thread);
        thread.setDaemon(true);
        thread.start();
        assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();

        List<Thread> retained = detector.detectThreadRetention(pluginId);

        assertThat(retained).isNotEmpty();
        stop.countDown();
        thread.join(2000);
    }

    @Test
    @DisplayName("ledger 2 ignores very short plugin ids to avoid false positives")
    void shortPluginIdIsNotAttributed() {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);

        assertThat(detector.detectThreadRetention("p")).isEmpty();
    }

    @Test
    @DisplayName("ledger 3 reports a tracked loader that is still open")
    void detectsOpenClassLoader() {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);
        PluginClassLoader loader = new PluginClassLoader(
                "com.example.loader", new URL[0], getClass().getClassLoader());
        detector.trackClassLoader("com.example.loader", loader);

        assertThat(detector.detectClassLoaderRetention("com.example.loader")).isNotEmpty();
    }

    @Test
    @DisplayName("ledger 3 stops reporting once the loader is closed")
    void closedClassLoaderIsClean() throws Exception {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);
        PluginClassLoader loader = new PluginClassLoader(
                "com.example.loader", new URL[0], getClass().getClassLoader());
        detector.trackClassLoader("com.example.loader", loader);

        loader.close();

        assertThat(loader.isClosed()).isTrue();
        assertThat(detector.detectClassLoaderRetention("com.example.loader")).isEmpty();
    }

    @Test
    @DisplayName("forget drops loader tracking")
    void forgetDropsTracking() {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);
        detector.trackClassLoader("com.example.loader",
                new PluginClassLoader("com.example.loader", new URL[0], getClass().getClassLoader()));

        detector.forget("com.example.loader");

        assertThat(detector.detectClassLoaderRetention("com.example.loader")).isEmpty();
    }

    @Test
    @DisplayName("the report renders a compact audit summary")
    void summaryIsCompact() {
        EventBusImpl bus = new EventBusImpl();
        RetentionDetector detector = new RetentionDetector(bus);

        RetentionReport report = detector.detect("com.example.audit");

        assertThat(report.summary())
                .contains("plugin=com.example.audit")
                .contains("handlers=0")
                .contains("threads=0")
                .contains("classloaders=0");
    }
}
