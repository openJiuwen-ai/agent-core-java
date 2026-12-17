package com.openjiuwen.core.extension.model;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Outcome of withdrawing a plugin.
 *
 * @param pluginId            the plugin that was withdrawn
 * @param drained             whether every in-flight call finished before the deadline
 * @param inflightCount       calls still running when the report was produced
 * @param drainTime           time spent waiting for drain
 * @param retainedHandlers    handler ids still present on the bus after unpublish
 * @param classLoaderClosed   whether the plugin class loader was closed
 */
public record UnloadResult(
        String pluginId,
        boolean drained,
        int inflightCount,
        Duration drainTime,
        List<String> retainedHandlers,
        boolean classLoaderClosed) {

    public UnloadResult {
        Objects.requireNonNull(pluginId, "pluginId");
        drainTime = drainTime == null ? Duration.ZERO : drainTime;
        retainedHandlers = retainedHandlers == null ? List.of() : List.copyOf(retainedHandlers);
    }

    /**
     * Whether the plugin left no trace behind.
     *
     * @return {@code true} when drain succeeded, no handler was retained and the loader was closed
     */
    public boolean isClean() {
        return drained && inflightCount == 0 && retainedHandlers.isEmpty() && classLoaderClosed;
    }
}
