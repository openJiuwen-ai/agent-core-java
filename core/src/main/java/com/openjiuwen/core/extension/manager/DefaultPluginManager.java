/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.manager;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.extension.exception.PluginDependencyException;
import com.openjiuwen.core.extension.exception.PluginException;
import com.openjiuwen.core.extension.factory.ExtensionFactory;
import com.openjiuwen.core.extension.lifecycle.PluginLifecycleEvent;
import com.openjiuwen.core.extension.lifecycle.PluginLifecycleListener;
import com.openjiuwen.core.extension.lifecycle.PluginManager;
import com.openjiuwen.core.extension.model.PluginSnapshot;
import com.openjiuwen.core.extension.model.PluginState;
import com.openjiuwen.core.extension.model.PluginStateMachine;
import com.openjiuwen.core.extension.model.RestartReason;
import com.openjiuwen.core.extension.model.UnloadResult;
import com.openjiuwen.core.extension.abi.AbiCheckResult;
import com.openjiuwen.core.extension.abi.AbiGate;
import com.openjiuwen.core.extension.abi.AbiIncompatibleException;
import com.openjiuwen.core.extension.classloader.PluginClassLoader;
import com.openjiuwen.core.extension.classloader.SplitPackageDetector;
import com.openjiuwen.core.extension.context.DefaultPlatformServices;
import com.openjiuwen.core.extension.context.DefaultPluginContext;
import com.openjiuwen.core.extension.descriptor.DescriptorLoader;
import com.openjiuwen.core.extension.descriptor.DescriptorSupport;
import com.openjiuwen.core.extension.descriptor.LoadedDescriptor;
import com.openjiuwen.core.extension.drain.DrainCoordinator;
import com.openjiuwen.core.extension.drain.DrainResult;
import com.openjiuwen.core.events.DefaultExtensionRegistrar;
import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.extension.manifest.PluginManifestParser;
import com.openjiuwen.core.extension.retention.RetentionDetector;
import com.openjiuwen.core.extension.retention.RetentionReport;
import com.openjiuwen.core.extension.security.PluginGate;
import com.openjiuwen.core.extension.security.PluginSecurityChecker;
import com.openjiuwen.core.extension.security.SafeExtractor;
import com.openjiuwen.core.extension.security.SecurityVerdict;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Default {@link PluginManager}.
 *
 * <h2>Concurrency model</h2>
 *
 * <p>Each plugin has its own {@link ReentrantLock}. Lifecycle operations on one plugin serialise while
 * distinct plugins proceed independently, so installing plugin B never waits on a drain of plugin A.
 * The record map is a {@link ConcurrentHashMap}, and locks are only acquired after the record is
 * found, which keeps the query paths lock free.</p>
 *
 * <h2>Failure handling</h2>
 *
 * <p>Every multi-step operation is written as "create, publish, on failure undo". The undo path
 * releases resources in reverse creation order: unpublish handlers, destroy factories, close the
 * loader. A plugin that fails to enable therefore leaves no handler behind and no open loader, which
 * is what lets a retry start from a clean slate.</p>
 *
 * <h2>Drain before close</h2>
 *
 * <p>Disablement never closes a class loader while its code may still be running. If draining times
 * out, the plugin is marked {@link PluginState#STALE} instead of being closed anyway: closing would
 * turn a slow call into {@code NoClassDefFoundError} in the caller's thread. A stale plugin is visible
 * in {@link #snapshot()} so an operator can act on it.</p>
 *
 * <h2>Locking discipline</h2>
 *
 * <p>All methods acquire the per-plugin lock through {@link #withLock} and never call another public
 * method of this class while holding it. Internal helpers assume the lock is already held, which keeps
 * reentrancy out of the design entirely.</p>
 *
 * @since 2026-12-17
 */
public final class DefaultPluginManager implements PluginManager {
    private static final Logger LOG = LoggerFactory.getLogger(DefaultPluginManager.class);

    /** Default grace period for in-flight calls during withdrawal. */
    private static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(30);

    /** Descriptor location inside an artifact. */
    private static final String MANIFEST_SUFFIX = "jiuwen-plugin.yaml";

    private final PluginStorageLayout layout;
    private final ExtensionEventBus eventBus;
    private final PluginManifestParser manifestParser;
    private final PluginSecurityChecker securityChecker;
    private final SafeExtractor extractor;
    private final AbiGate abiGate;
    private final SplitPackageDetector splitPackageDetector;
    private final DrainCoordinator drainCoordinator;
    private final RetentionDetector retentionDetector;
    private final PluginGate pluginGate;
    private final DefaultPlatformServices platformServices;
    private final Duration drainTimeout;

    private final Map<String, PluginRecord> records = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final List<PluginLifecycleListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * Creates the manager with production defaults.
     *
     * @param layout           the storage layout
     * @param eventBus         the shared bus handlers are published on
     * @param drainCoordinator the shared drain coordinator
     * @param platformVersion  version string reported to plugins
     */
    public DefaultPluginManager(
            PluginStorageLayout layout,
            ExtensionEventBus eventBus,
            DrainCoordinator drainCoordinator,
            String platformVersion) {
        this(layout, eventBus, drainCoordinator, platformVersion, DEFAULT_DRAIN_TIMEOUT);
    }

    /**
     * Creates the manager with an explicit drain timeout.
     *
     * @param layout           the storage layout
     * @param eventBus         the shared bus
     * @param drainCoordinator the shared drain coordinator
     * @param platformVersion  version string reported to plugins
     * @param drainTimeout     grace period granted to in-flight calls during withdrawal
     */
    public DefaultPluginManager(
            PluginStorageLayout layout,
            ExtensionEventBus eventBus,
            DrainCoordinator drainCoordinator,
            String platformVersion,
            Duration drainTimeout) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.drainCoordinator = Objects.requireNonNull(drainCoordinator, "drainCoordinator");
        this.drainTimeout = Objects.requireNonNull(drainTimeout, "drainTimeout");
        this.manifestParser = new PluginManifestParser();
        this.securityChecker = new PluginSecurityChecker();
        this.extractor = new SafeExtractor();
        this.abiGate = new AbiGate();
        this.splitPackageDetector = new SplitPackageDetector();
        this.retentionDetector = new RetentionDetector(eventBus);
        this.pluginGate = new PluginGate();
        this.platformServices = new DefaultPlatformServices(
                Objects.requireNonNull(platformVersion, "platformVersion"));
    }

    // ================================================================ install

    @Override
    public PluginDescriptor install(Path pluginFile) throws PluginException {
        Objects.requireNonNull(pluginFile, "pluginFile");
        ensureLayout();

        SecurityVerdict verdict = securityChecker.inspect(pluginFile);
        if (!verdict.isSafe()) {
            throw new PluginException(null, "plugin artifact rejected: " + verdict.summary());
        }

        Path staging = null;
        try {
            staging = layout.newStagingDir();
            extractor.extract(pluginFile, staging);

            LoadedDescriptor loaded = prepareArtifact(staging);
            PluginDescriptor descriptor = loaded.descriptor();

            final Path stagedDir = staging;
            final Path target = layout.pluginVersionDir(descriptor.id(), descriptor.version());
            withLock(descriptor.id(), () -> {
                // Re-check under the plugin lock: two concurrent installs of the same id must not
                // both pass validation and then race to move into the same target directory.
                if (records.containsKey(descriptor.id())) {
                    throw new PluginDependencyException(descriptor.id(),
                            "plugin " + descriptor.id() + " is already installed; uninstall it first");
                }
                verifyDependencies(descriptor);

                try {
                    moveIntoPlace(stagedDir, target);
                } catch (IOException failure) {
                    throw new PluginException(descriptor.id(),
                            "cannot install plugin from " + pluginFile + ": " + failure.getMessage(),
                            failure);
                }

                PluginRecord record = new PluginRecord(descriptor, target);
                records.put(descriptor.id(), record);
                try {
                    transition(record, PluginState.INSTALLED, "artifact extracted to " + target);
                } catch (IllegalStateException failure) {
                    records.remove(descriptor.id());
                    deleteQuietly(target);
                    throw failure;
                }
                return record;
            });
            staging = null;

            LOG.info("installed plugin {} version {} from {}",
                    descriptor.id(), descriptor.version(), pluginFile.getFileName());
            return descriptor;
        } catch (PluginException failure) {
            throw failure;
        } catch (IOException failure) {
            throw new PluginException(null, "cannot install plugin from " + pluginFile + ": "
                    + failure.getMessage(), failure);
        } finally {
            deleteQuietly(staging);
        }
    }

    @Override
    public UnloadResult uninstall(String pluginId) throws PluginException {
        requireRecord(pluginId);
        return withLock(pluginId, () -> {
            PluginRecord record = records.get(pluginId);
            if (record == null) {
                throw new PluginException(pluginId, "plugin " + pluginId + " is not installed");
            }

            UnloadResult report = cleanResult(pluginId, record);

            List<String> dependents = dependentPlugins(pluginId);
            if (!dependents.isEmpty()) {
                throw new PluginDependencyException(pluginId,
                        "plugin " + pluginId + " is required by " + dependents
                                + "; uninstall the dependent plugin(s) first");
            }

            if (record.hasLiveResources() || record.state() != PluginState.INSTALLED) {
                report = withdraw(record, "uninstall");
            }

            if (record.state() != PluginState.UNINSTALLING
                    && PluginStateMachine.isAllowed(record.state(), PluginState.UNINSTALLING)) {
                transition(record, PluginState.UNINSTALLING, "removing files");
            }

            deleteQuietly(layout.pluginDir(pluginId));
            deleteQuietly(layout.dataDir(pluginId));

            records.remove(pluginId);
            retentionDetector.forget(pluginId);
            drainCoordinator.forget(pluginId);
            splitPackageDetector.unregister(pluginId);
            pluginGate.unregister(pluginId);

            LOG.info("uninstalled plugin {}: clean={}", pluginId, report.isClean());
            return report;
        });
    }

    /**
     * Plugins that still depend on a plugin, used to refuse removing a dependency in use.
     *
     * @param pluginId the plugin being removed
     * @return ids of installed plugins that declare a dependency on {@code pluginId}
     */
    private List<String> dependentPlugins(String pluginId) {
        List<String> dependents = new ArrayList<>();
        for (PluginRecord other : records.values()) {
            if (!other.pluginId().equals(pluginId)
                    && other.descriptor().requiresPackages().contains(pluginId)) {
                dependents.add(other.pluginId());
            }
        }
        dependents.sort(Comparator.naturalOrder());
        return dependents;
    }

    // ================================================================ enable / disable

    @Override
    public void enable(String pluginId) throws PluginException {
        requireRecord(pluginId);
        withLock(pluginId, () -> {
            enableLocked(records.get(pluginId));
            return null;
        });
    }

    @Override
    public void disable(String pluginId) throws PluginException {
        requireRecord(pluginId);
        withLock(pluginId, () -> {
            PluginRecord record = records.get(pluginId);
            if (record.state() == PluginState.DISABLED || record.state() == PluginState.INSTALLED) {
                return null;
            }
            if (record.state() == PluginState.UNINSTALLED) {
                throw new PluginException(pluginId, "cannot disable an uninstalled plugin");
            }
            withdraw(record, "disable");
            LOG.info("disabled plugin {}", pluginId);
            return null;
        });
    }

    // ================================================================ hot update / restart

    @Override
    public UnloadResult hotUpdate(String pluginId, Path newPluginFile) throws PluginException {
        Objects.requireNonNull(newPluginFile, "newPluginFile");
        requireRecord(pluginId);
        return withLock(pluginId, () -> hotUpdateLocked(pluginId, newPluginFile));
    }
    @Override
    public UnloadResult restart(String pluginId, RestartReason reason) throws PluginException {
        Objects.requireNonNull(reason, "reason");
        requireRecord(pluginId);
        return withLock(pluginId, () -> {
            PluginRecord record = records.get(pluginId);
            UnloadResult report = withdraw(record, "restart: " + reason);
            enableLocked(record);
            LOG.info("restarted plugin {} for {}", pluginId, reason);
            return report;
        });
    }

    // ================================================================ queries

    @Override
    public Optional<PluginDescriptor> getDescriptor(String pluginId) {
        if (pluginId == null) {
            return Optional.empty();
        }
        PluginRecord record = records.get(pluginId);
        return record == null ? Optional.empty() : Optional.of(record.descriptor());
    }

    @Override
    public List<PluginDescriptor> listInstalled() {
        return sortedRecords().stream().map(PluginRecord::descriptor).toList();
    }

    @Override
    public List<PluginDescriptor> listEnabled() {
        return sortedRecords().stream()
                .filter(record -> record.state() == PluginState.ENABLED)
                .map(PluginRecord::descriptor)
                .toList();
    }

    @Override
    public PluginState getState(String pluginId) {
        if (pluginId == null) {
            return PluginState.UNINSTALLED;
        }
        PluginRecord record = records.get(pluginId);
        return record == null ? PluginState.UNINSTALLED : record.state();
    }

    @Override
    public PluginSnapshot snapshot() {
        Map<String, PluginState> states = new LinkedHashMap<>();
        for (PluginRecord record : sortedRecords()) {
            states.put(record.pluginId(), record.state());
        }
        return new PluginSnapshot(states, eventBus.getGeneration(), Instant.now());
    }

    // ================================================================ observers

    @Override
    public void addLifecycleListener(PluginLifecycleListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    @Override
    public void removeLifecycleListener(PluginLifecycleListener listener) {
        listeners.remove(listener);
    }

    /**
     * The security gate, for host code that mediates plugin access to files, network and threads.
     *
     * @return the gate
     */
    public PluginGate gate() {
        return pluginGate;
    }

    // ================================================================ internals: enable

    /**
     * Enables a plugin. Assumes the caller holds this plugin's lock.
     *
     * @param record the plugin to enable
     * @throws PluginException when loading, prepare or publish fails
     */
    private void enableLocked(PluginRecord record) throws PluginException {
        String pluginId = record.pluginId();
        if (record.state() == PluginState.ENABLED) {
            return;
        }
        if (record.state() != PluginState.INSTALLED
                && record.state() != PluginState.DISABLED
                && record.state() != PluginState.ERROR) {
            throw new PluginException(pluginId, "cannot enable a plugin in state " + record.state());
        }

        transition(record, PluginState.LOADING, "creating class loader and extensions");

        try {
            publishEnabled(record);
        } catch (PluginException failure) {
            rollbackEnable(record, failure);
            throw failure;
        } catch (IOException | RuntimeException failure) {
            rollbackEnable(record, failure);
            throw new PluginException(pluginId,
                    "cannot enable plugin: " + failure.getMessage(), failure);
        } catch (Error fatal) {
            // A factory can throw an Error (OOM, StackOverflow, ...). Without rollback the plugin
            // would stay in LOADING forever and could never be enabled again.
            rollbackEnable(record, fatal);
            throw fatal;
        }
    }

    /**
     * Builds the class loader, extensions and handlers for a plugin being enabled, then publishes it.
     *
     * @param record the plugin being enabled, already moved to {@code LOADING}
     * @throws PluginException when loading, prepare or publish fails
     * @throws IOException     when the class path or data directory cannot be prepared
     */
    private void publishEnabled(PluginRecord record) throws PluginException, IOException {
        String pluginId = record.pluginId();
        PluginDescriptor descriptor = record.descriptor();
        if (descriptor.extensions().isEmpty()) {
            // A plugin with no entry points would enable yet contribute nothing, which is almost
            // certainly a packaging mistake rather than an intentional empty plugin.
            throw new PluginException(pluginId,
                    "plugin declares no extensions; nothing would be published");
        }

        List<String> overlaps = splitPackageDetector.conflictingPackages(
                pluginId, DescriptorSupport.packagesOf(descriptor));

        // Resolve grants before any plugin code runs: a plugin's very first action may be a
        // capability-gated call, so the gate must already be primed.
        pluginGate.register(descriptor);

        PluginClassLoader loader = createClassLoader(pluginId, record.artifactDir(), descriptor);
        record.classLoader(loader);
        retentionDetector.trackClassLoader(pluginId, loader);

        splitPackageDetector.register(pluginId, DescriptorSupport.packagesOf(descriptor));
        if (!overlaps.isEmpty()) {
            LOG.warn("plugin {} shares packages with another plugin: {}", pluginId, overlaps);
        }

        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar(pluginId);
        DefaultPluginContext context = buildContext(descriptor, loader);

        List<ExtensionFactory> factories = instantiateFactories(pluginId, descriptor, loader);
        prepareAll(pluginId, factories, context, registrar);

        // Publish only after every extension prepared. A partially prepared plugin must never
        // become visible to dispatch.
        List<String> published = eventBus.registerEventHandlers(pluginId, registrar.drain());
        factories.forEach(record::addFactory);
        record.publishedHandlerIds(published);

        // Open and immediately close a drain gate so withdrawal always has a gate to close.
        // The in-flight counter itself is maintained by the bus through the invocation gate
        // wired in PluginService, so this pair only ensures the gate exists from the start.
        drainCoordinator.beginCall(pluginId);
        drainCoordinator.endCall(pluginId);

        transition(record, PluginState.ENABLED,
                published.size() + " handler(s) from " + factories.size() + " extension(s)");
        LOG.info("enabled plugin {} with {} handler(s)", pluginId, published.size());
    }

    /**
     * Creates the isolating class loader for a plugin artifact directory.
     *
     * @param pluginId the plugin id
     * @param artifactDir the directory holding the plugin's class path
     * @param descriptor the descriptor whose class loader policy applies
     * @return the new class loader
     * @throws MalformedURLException when a class path entry cannot be turned into a URL
     * @throws IOException           when the artifact directory cannot be walked
     */
    private PluginClassLoader createClassLoader(
            String pluginId, Path artifactDir, PluginDescriptor descriptor)
            throws MalformedURLException, IOException {
        return new PluginClassLoader(
                pluginId,
                toUrls(collectClasspath(artifactDir)),
                DefaultPluginManager.class.getClassLoader(),
                descriptor.classloaderConfig().whitelist(),
                descriptor.classloaderConfig().mode());
    }

    /**
     * Loads and instantiates each declared {@link ExtensionFactory}.
     *
     * @param pluginId   the plugin id
     * @param descriptor its descriptor
     * @param loader     the loader to resolve through
     * @return the created factories, in descriptor order
     * @throws PluginException when a class cannot be loaded, fails the ABI gate, or cannot be constructed
     */
    private List<ExtensionFactory> instantiateFactories(
            String pluginId,
            PluginDescriptor descriptor,
            PluginClassLoader loader) throws PluginException {
        List<ExtensionFactory> factories = new ArrayList<>(descriptor.extensions().size());

        try {
            for (PluginDescriptor.ExtensionDescriptor extension : descriptor.extensions()) {
                Class<?> implementation;
                try {
                    // TCCL lets plugin code that resolves classes reflectively find its own siblings.
                    Thread current = Thread.currentThread();
                    ClassLoader previous = current.getContextClassLoader();
                    try {
                        current.setContextClassLoader(loader);
                        implementation = Class.forName(extension.module(), true, loader);
                    } finally {
                        current.setContextClassLoader(previous);
                    }
                } catch (ClassNotFoundException | LinkageError missing) {
                    throw new PluginException(pluginId,
                            "extension '" + extension.id() + "' names class '" + extension.module()
                                    + "' which cannot be loaded: " + missing, missing);
                }

                AbiCheckResult abiResult = abiGate.checkExtensionFactory(pluginId, implementation);
                try {
                    abiResult.throwIfIncompatible();
                } catch (AbiIncompatibleException incompatible) {
                    throw new PluginException(pluginId,
                            "extension '" + extension.id() + "' is not ABI compatible: "
                                    + incompatible.getMessage(), incompatible);
                }

                try {
                    Object instance = implementation.getDeclaredConstructor().newInstance();
                    if (!(instance instanceof ExtensionFactory factory)) {
                        throw new PluginException(pluginId,
                                "extension '" + extension.id() + "' class " + extension.module()
                                        + " does not implement ExtensionFactory");
                    }
                    factories.add(factory);
                } catch (PluginException failure) {
                    throw failure;
                } catch (ReflectiveOperationException failure) {
                    throw new PluginException(pluginId,
                            "extension '" + extension.id() + "' cannot be instantiated: "
                                    + failure.getMessage(), failure);
                }
            }
            return factories;
        } catch (PluginException | RuntimeException | Error failure) {
            // Factories created before the failure are already live objects; destroy them so a
            // failed enable/hot update does not leak them.
            destroyFactories(pluginId, factories);
            throw failure;
        }
    }

    /**
     * Runs the prepare stage for every factory against one shared registrar.
     *
     * @param pluginId  the plugin being prepared
     * @param factories the factories to prepare
     * @param context   the plugin context handed to each factory
     * @param registrar the shared registrar collecting declarations
     * @throws PluginException when any factory fails to prepare or produces no declarations
     */
    private void prepareAll(
            String pluginId,
            List<ExtensionFactory> factories,
            DefaultPluginContext context,
            DefaultExtensionRegistrar registrar) throws PluginException {
        for (ExtensionFactory factory : factories) {
            try {
                factory.create(context, registrar);
            } catch (PluginException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new PluginException(pluginId,
                        "prepare stage failed for " + factory.getClass().getName() + ": "
                                + failure.getMessage(), failure);
            }
        }

        if (registrar.size() == 0) {
            throw new PluginException(pluginId,
                    "plugin prepared no handlers; refusing to enable it inert");
        }
    }

    // ================================================================ internals: hot update

    /**
     * Replaces a running plugin with a new artifact. Assumes the caller holds the plugin's lock.
     *
     * <p>The replacement is fully staged and prepared before anything live is touched, so a broken
     * artifact leaves the running generation untouched. Once prepared, the new generation is published
     * through {@code replacePublished} — which registers before unregistering — and only then is the
     * old generation drained and destroyed.</p>
     *
     * @param pluginId      the plugin being replaced
     * @param newPluginFile the replacement artifact
     * @return the unload report of the withdrawn generation
     * @throws PluginException when staging, validation or publication fails
     */
    private UnloadResult hotUpdateLocked(String pluginId, Path newPluginFile) throws PluginException {
        PluginRecord record = records.get(pluginId);

        SecurityVerdict verdict = securityChecker.inspect(newPluginFile);
        if (!verdict.isSafe()) {
            throw new PluginException(pluginId,
                    "replacement artifact rejected: " + verdict.summary());
        }

        Path staging = null;
        try {
            staging = layout.newStagingDir();
            extractor.extract(newPluginFile, staging);

            LoadedDescriptor loaded = prepareArtifact(staging);
            PluginDescriptor newDescriptor = loaded.descriptor();
            if (!pluginId.equals(newDescriptor.id())) {
                throw new PluginException(pluginId,
                        "replacement artifact declares plugin id '" + newDescriptor.id()
                                + "', expected '" + pluginId + "'");
            }

            Path previousDir = record.artifactDir();
            Path newDir = hotUpdateDirectory(pluginId, newDescriptor, previousDir);
            moveIntoPlace(staging, newDir);
            staging = null;
            return replaceGeneration(record, newDescriptor, newDir, previousDir);
        } catch (IOException failure) {
            throw new PluginException(pluginId,
                    "cannot hot update plugin: " + failure.getMessage(), failure);
        } finally {
            deleteQuietly(staging);
        }
    }

    /**
     * Picks the directory a replacement generation is extracted into.
     *
     * @param pluginId    the plugin being updated
     * @param descriptor  the replacement descriptor
     * @param previousDir the directory of the live generation
     * @return the target directory for the replacement
     */
    private Path hotUpdateDirectory(String pluginId, PluginDescriptor descriptor, Path previousDir) {
        Path newDir = layout.pluginVersionDir(descriptor.id(), descriptor.version());
        if (newDir.equals(previousDir)) {
            // Same version replaced in place: extracting over the live directory would delete
            // the files the running loader still maps, so this generation goes to a fresh
            // sibling directory and the old tree is removed only after the loader is closed.
            newDir = layout.pluginDir(pluginId).resolve(
                    descriptor.version() + "-update-"
                            + UUID.randomUUID().toString().substring(0, 8));
        }
        return newDir;
    }

    /**
     * Prepares a replacement generation fully and swaps it in for the live one.
     *
     * @param record      the plugin record being replaced
     * @param newDescriptor the replacement descriptor
     * @param newDir      the directory the replacement was extracted into
     * @param previousDir the directory of the live generation
     * @return the unload report of the withdrawn generation
     * @throws PluginException when preparation fails
     * @throws IOException     when the plugin context cannot be built
     */
    private UnloadResult replaceGeneration(
            PluginRecord record, PluginDescriptor newDescriptor, Path newDir, Path previousDir)
            throws PluginException, IOException {
        String pluginId = record.pluginId();

        // Resolve the replacement's grants before any of its code runs, and restore the previous
        // grants if preparation fails so the running generation keeps its capabilities.
        pluginGate.register(newDescriptor);
        PluginClassLoader newLoader = createClassLoader(pluginId, newDir, newDescriptor);
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar(pluginId);
        DefaultPluginContext newContext = new DefaultPluginContext(
                newDescriptor,
                newLoader,
                layout.ensureDataDir(pluginId),
                DescriptorSupport.configFrom(newDescriptor),
                platformServices,
                eventBus);

        List<ExtensionFactory> newFactories = List.of();
        try {
            newFactories = instantiateFactories(pluginId, newDescriptor, newLoader);
            prepareAll(pluginId, newFactories, newContext, registrar);
        } catch (PluginException | RuntimeException | Error preparationFailure) {
            destroyFactories(pluginId, newFactories);
            closeLoader(pluginId, newLoader);
            deleteQuietly(newDir);
            restoreGrants(pluginId, record.descriptor());
            throw preparationFailure;
        }
        return swapGeneration(record, newDescriptor, newDir, previousDir, newLoader, newFactories,
                registrar);
    }

    /**
     * Publishes the prepared replacement and retires the previous generation.
     *
     * @param record        the plugin record being replaced
     * @param newDescriptor the replacement descriptor
     * @param newDir        the directory the replacement was extracted into
     * @param previousDir   the directory of the live generation
     * @param newLoader     the loader of the replacement generation
     * @param newFactories  the factories of the replacement generation
     * @param registrar     the registrar holding the replacement's declarations
     * @return the unload report of the withdrawn generation
     */
    private UnloadResult swapGeneration(
            PluginRecord record,
            PluginDescriptor newDescriptor,
            Path newDir,
            Path previousDir,
            PluginClassLoader newLoader,
            List<ExtensionFactory> newFactories,
            DefaultExtensionRegistrar registrar) {
        String pluginId = record.pluginId();
        boolean isEnabledBefore = record.state() == PluginState.ENABLED;
        if (record.state() == PluginState.STALE) {
            // A stale plugin's gate was left closed by the timed-out drain. Re-admit calls so
            // the freshly published handlers are dispatchable; calls still in flight remain
            // counted so the old generation is not torn down underneath them.
            drainCoordinator.reopen(pluginId);
        }

        // Publish-then-unpublish keeps at least one live handler for every affected type.
        List<String> oldHandlerIds = List.copyOf(record.publishedHandlerIds());
        List<String> published = isEnabledBefore
                ? eventBus.replacePublished(pluginId, oldHandlerIds, registrar.drain())
                : eventBus.registerEventHandlers(pluginId, registrar.drain());

        if (!isEnabledBefore) {
            // A disabled or stale plugin skips the LOADING edge during a hot update, so walk
            // the state machine explicitly instead of jumping straight to ENABLED.
            if (PluginStateMachine.isAllowed(record.state(), PluginState.LOADING)) {
                transition(record, PluginState.LOADING, "hot update while disabled");
            }
        }

        PluginDescriptor previousDescriptor = record.descriptor();
        PluginClassLoader oldLoader = record.classLoader();
        List<ExtensionFactory> oldFactories = List.copyOf(record.factories());
        installGeneration(record, newDescriptor, newDir, newLoader, newFactories, published);
        UnloadResult report = retireGeneration(record, oldLoader, oldFactories, oldHandlerIds);
        finishSwap(record, newDescriptor, newDir, previousDir, previousDescriptor,
                isEnabledBefore, report);
        return report;
    }

    /**
     * Switches the record over to the replacement generation and tracks it for retention.
     *
     * @param record       the plugin record being switched
     * @param newDescriptor the replacement descriptor
     * @param newDir       the replacement generation's directory
     * @param newLoader    the replacement generation's class loader
     * @param newFactories the replacement generation's factories
     * @param published    the published handler ids of the replacement
     */
    private void installGeneration(
            PluginRecord record,
            PluginDescriptor newDescriptor,
            Path newDir,
            PluginClassLoader newLoader,
            List<ExtensionFactory> newFactories,
            List<String> published) {
        record.clearLoadedGeneration();
        record.classLoader(newLoader);
        newFactories.forEach(record::addFactory);
        record.publishedHandlerIds(published);
        record.descriptor(newDescriptor);
        record.artifactDir(newDir);
        retentionDetector.trackClassLoader(record.pluginId(), newLoader);
    }

    /**
     * Releases the previous generation's directory and fires the completion notification.
     *
     * @param record             the plugin record already switched to the new generation
     * @param newDescriptor      the replacement descriptor
     * @param newDir             the new generation's directory
     * @param previousDir        the previous generation's directory
     * @param previousDescriptor the previous generation's descriptor
     * @param isEnabledBefore    whether the plugin was enabled before the update
     * @param report             the unload report of the previous generation
     */
    private void finishSwap(
            PluginRecord record,
            PluginDescriptor newDescriptor,
            Path newDir,
            Path previousDir,
            PluginDescriptor previousDescriptor,
            boolean isEnabledBefore,
            UnloadResult report) {
        String pluginId = record.pluginId();
        // Only delete the old tree once its loader is closed; a loader kept alive because the
        // old generation did not drain leaves the directory pinned.
        if (!previousDir.equals(newDir) && report.isClassLoaderClosed()) {
            deleteQuietly(previousDir);
        }
        if (!isEnabledBefore && PluginStateMachine.isAllowed(record.state(), PluginState.ENABLED)) {
            transition(record, PluginState.ENABLED, "hot updated while disabled");
        }

        fire(PluginLifecycleEvent.of(pluginId, PluginState.ENABLED, PluginState.ENABLED,
                "hot updated " + previousDescriptor.version() + " -> " + newDescriptor.version()));
        LOG.info("hot updated plugin {} {} -> {}",
                pluginId, previousDescriptor.version(), newDescriptor.version());
    }

    // ================================================================ internals: withdraw

    /**
     * Takes a plugin out of service and releases every resource it holds.
     *
     * @param record the plugin to withdraw
     * @param reason why, for the lifecycle event
     * @return the drain report
     */
    private UnloadResult withdraw(PluginRecord record, String reason) {
        String pluginId = record.pluginId();
        PluginState previous = record.state();

        if (PluginStateMachine.isAllowed(previous, PluginState.DISABLING)) {
            transition(record, PluginState.DISABLING, reason);
        }

        DrainResult drainResult = drainCoordinator.drain(pluginId, drainTimeout);

        // Unpublish regardless of the drain outcome: leaving handlers live for a plugin the platform
        // believes is stopping would be worse than a stale call failing loudly. A dispatch already
        // in flight keeps running against its snapshot, so the loader must stay open for it.
        List<String> handlerIds = List.copyOf(record.publishedHandlerIds());
        if (!handlerIds.isEmpty()) {
            eventBus.unregisterEventHandlers(handlerIds);
        }
        record.publishedHandlerIds(List.of());

        boolean isLoaderClosed;
        if (drainResult.isDrained()) {
            destroyFactories(pluginId, record.factories());
            record.factories().clear();
            destroyRetired(record);
            isLoaderClosed = closeLoader(pluginId, record.classLoader());
            record.classLoader(null);
            // Revoke capabilities together with the handlers: a withdrawn plugin must not retain grants.
            pluginGate.unregister(pluginId);
        } else {
            // Closing the loader while a handler is still on the stack would turn a slow call into a
            // NoClassDefFoundError. Keep loader, factories and grants alive and mark the plugin STALE
            // so a later disable/uninstall can retry the drain and finish the cleanup.
            isLoaderClosed = record.classLoader() == null;
        }

        RetentionReport report = retentionDetector.detect(pluginId);

        PluginState nextState = (drainResult.isDrained() && !report.hasRetention())
                ? PluginState.DISABLED
                : PluginState.STALE;
        if (PluginStateMachine.isAllowed(record.state(), nextState)) {
            record.state(nextState);
        } else {
            record.state(previous);
        }
        fire(new PluginLifecycleEvent(pluginId, previous, record.state(), Instant.now(),
                reason + "; drained=" + drainResult.isDrained(), null));

        if (record.state() == PluginState.STALE) {
            LOG.warn("plugin {} is stale after withdrawal: {}", pluginId, report.summary());
        }
        if (drainResult.isDrained()) {
            // Teardown is complete; release the closed gate so a later enable starts fresh.
            drainCoordinator.forget(pluginId);
        }

        return new UnloadResult(
                pluginId,
                drainResult.isDrained(),
                drainResult.inflightCount(),
                drainResult.waited(),
                report.retainedHandlerIds(),
                isLoaderClosed);
    }

    /**
     * Retires a previous generation during a hot update, leaving the plugin enabled.
     *
     * <p>The plugin stays in service, so the drain gate is not closed: waiting until the counter
     * reaches zero is enough to know the old generation is no longer on any stack. If old calls
     * outlive the timeout their factories and loader are kept in the record's retired lists and
     * released by a later withdrawal instead of being closed underneath a running call.</p>
     *
     * @param record         the plugin record being updated
     * @param oldLoader      the class loader of the retired generation
     * @param oldFactories   the factories of the retired generation
     * @param oldHandlerIds  the handler ids of the retired generation
     * @return a drain report describing the retired generation
     */
    private UnloadResult retireGeneration(
            PluginRecord record,
            PluginClassLoader oldLoader,
            List<ExtensionFactory> oldFactories,
            List<String> oldHandlerIds) {
        String pluginId = record.pluginId();
        DrainResult drainResult = drainCoordinator.awaitQuiescent(pluginId, drainTimeout);
        if (!oldHandlerIds.isEmpty()) {
            // replacePublished already withdrew these; this is a defensive second pass.
            eventBus.unregisterEventHandlers(oldHandlerIds);
        }
        boolean isLoaderClosed;
        if (drainResult.isDrained()) {
            destroyFactories(pluginId, oldFactories);
            isLoaderClosed = closeLoader(pluginId, oldLoader);
        } else {
            LOG.warn("old generation of {} did not drain ({} in flight); deferring its teardown",
                    pluginId, drainResult.inflightCount());
            record.retire(oldFactories, oldLoader);
            isLoaderClosed = false;
        }

        RetentionReport report = retentionDetector.detect(pluginId);
        return new UnloadResult(
                pluginId,
                drainResult.isDrained(),
                drainResult.inflightCount(),
                drainResult.waited(),
                report.retainedHandlerIds(),
                isLoaderClosed);
    }

    /**
     * Destroys factories and closes loaders of generations whose drain timed out earlier.
     *
     * @param record the plugin record holding the retired generations
     */
    private void destroyRetired(PluginRecord record) {
        String pluginId = record.pluginId();
        if (record.retiredFactories().isEmpty() && record.retiredLoaders().isEmpty()) {
            return;
        }
        destroyFactories(pluginId, record.retiredFactories());
        record.retiredFactories().clear();
        for (PluginClassLoader loader : record.retiredLoaders()) {
            closeLoader(pluginId, loader);
        }
        record.retiredLoaders().clear();
    }

    private void destroyFactories(String pluginId, List<ExtensionFactory> factories) {
        for (ExtensionFactory factory : factories) {
            try {
                factory.destroy();
                // code-gate-ignore: G.ERR.02 — teardown is best effort: plugin code may throw any runtime exception and must not block withdrawal
            } catch (RuntimeException failure) {
                // Destroy is best effort: a plugin that throws here must not block withdrawal.
                LOG.warn("plugin {} extension {} threw from destroy()",
                        pluginId, factory.getClass().getName(), failure);
            }
        }
    }

    private boolean closeLoader(String pluginId, PluginClassLoader loader) {
        if (loader == null) {
            return true;
        }
        try {
            loader.close();
            return true;
        } catch (IOException failure) {
            LOG.warn("plugin {} class loader could not be closed", pluginId, failure);
            return false;
        }
    }

    /**
     * Undoes a partially completed enable so a retry starts from a clean slate.
     *
     * @param record  the plugin record to roll back
     * @param failure the failure that triggered the rollback
     */
    private void rollbackEnable(PluginRecord record, Throwable failure) {
        String pluginId = record.pluginId();
        record.lastFailure(failure);

        List<String> handlerIds = List.copyOf(record.publishedHandlerIds());
        if (!handlerIds.isEmpty()) {
            try {
                eventBus.unregisterEventHandlers(handlerIds);
                // code-gate-ignore: G.ERR.02 — rollback is best effort: a cleanup failure must not mask the original enable failure
            } catch (RuntimeException cleanupFailure) {
                LOG.warn("plugin {} rollback could not unpublish handlers", pluginId, cleanupFailure);
            }
        }
        record.publishedHandlerIds(List.of());

        destroyFactories(pluginId, record.factories());
        record.factories().clear();
        closeLoader(pluginId, record.classLoader());
        record.classLoader(null);
        retentionDetector.forget(pluginId);
        splitPackageDetector.unregister(pluginId);
        pluginGate.unregister(pluginId);

        PluginState previous = record.state();
        record.state(PluginState.ERROR);
        fire(new PluginLifecycleEvent(pluginId, previous, PluginState.ERROR,
                Instant.now(), "enable failed", failure));
        LOG.error("plugin {} enable failed and was rolled back", pluginId, failure);
    }

    /**
     * Restores a plugin's grants to the previous descriptor after a failed hot update preparation.
     *
     * @param pluginId the plugin whose grants to restore
     * @param previous the descriptor of the still-running generation
     */
    private void restoreGrants(String pluginId, PluginDescriptor previous) {
        try {
            pluginGate.register(previous);
            // code-gate-ignore: G.ERR.02 — grant restoration is best effort: a failure must not mask the original preparation failure
        } catch (RuntimeException restoreFailure) {
            // The old generation is still live, so failing to restore its grants is worth a warning
            // but must not mask the original preparation failure.
            LOG.warn("plugin {} grants could not be restored after a failed hot update",
                    pluginId, restoreFailure);
        }
    }

    // ================================================================ internals: shared

    /**
     * Runs an action while holding a plugin's lock.
     *
     * <p>Exist so lock acquisition and release appear exactly once per public entry point.</p>
     *
     * @param pluginId the plugin whose lock to take
     * @param action   the action to run
     * @param <T>      the action's result type
     * @return the action result
     * @throws PluginException whatever the action throws
     */
    private <T> T withLock(String pluginId, LockedAction<T> action) throws PluginException {
        ReentrantLock lock = lockFor(pluginId);
        lock.lock();
        try {
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    /** An action that may fail with a {@link PluginException}. */
    @FunctionalInterface
    private interface LockedAction<T extends Object> {
        /**
         * Runs the action while the plugin lock is held.
         *
         * @return the action result
         * @throws PluginException when the action fails
         */
        T run() throws PluginException;
    }

    private void ensureLayout() throws PluginException {
        try {
            layout.initialize();
        } catch (IOException failure) {
            throw new PluginException(null, "cannot initialise plugin storage: "
                    + failure.getMessage(), failure);
        }
    }

    private PluginRecord requireRecord(String pluginId) throws PluginException {
        if (pluginId == null) {
            throw new PluginException(null, "pluginId must not be null");
        }
        PluginRecord record = records.get(pluginId);
        if (record == null) {
            throw new PluginException(pluginId, "plugin " + pluginId + " is not installed");
        }
        return record;
    }

    private ReentrantLock lockFor(String pluginId) {
        return locks.computeIfAbsent(pluginId, id -> new ReentrantLock());
    }

    private List<PluginRecord> sortedRecords() {
        return records.values().stream()
                .sorted(Comparator.comparing(PluginRecord::installedAt)
                        .thenComparing(PluginRecord::pluginId))
                .toList();
    }

    /**
     * Finds the descriptor inside an extracted artifact.
     *
     * <p>The canonical path is {@code META-INF/jiuwen-plugin.yaml}; a root-level copy is accepted too
     * so authors are not forced into one exact layout.</p>
     *
     * @param root the extracted artifact root
     * @return the manifest path
     * @throws PluginException when no manifest is present
     */
    private static Path locateManifest(Path root) throws PluginException {
        Path canonical = root.resolve(PluginManifestParser.MANIFEST_PATH);
        if (Files.isRegularFile(canonical)) {
            return canonical;
        }
        Path flat = root.resolve(MANIFEST_SUFFIX);
        if (Files.isRegularFile(flat)) {
            return flat;
        }
        throw new PluginException(null,
                "artifact does not contain " + PluginManifestParser.MANIFEST_PATH);
    }

    /**
     * Locates and parses the manifest from an extracted staging directory.
     *
     * @param stagingDir the extracted artifact root
     * @return the loaded descriptor
     * @throws PluginException when the manifest is missing or invalid
     */
    private LoadedDescriptor prepareArtifact(Path stagingDir) throws PluginException {
        return DescriptorLoader.load(locateManifest(stagingDir), manifestParser);
    }

    private void verifyDependencies(PluginDescriptor descriptor) throws PluginDependencyException {
        List<String> missing = new ArrayList<>();
        for (String required : descriptor.requiresPackages()) {
            if (!records.containsKey(required)) {
                missing.add(required);
            }
        }
        if (!missing.isEmpty()) {
            throw new PluginDependencyException(descriptor.id(),
                    "plugin " + descriptor.id() + " requires plugins that are not installed: " + missing);
        }
    }

    /**
     * Moves a fully extracted staging directory into its final location.
     *
     * <p>Extraction happens in staging so a half-extracted artifact never appears at a path the loader
     * would scan.</p>
     *
     * @param staging the staged directory to move
     * @param target  the final location
     * @throws IOException when the move fails
     */
    private void moveIntoPlace(Path staging, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            deleteRecursively(target);
        }
        try {
            Files.move(staging, target);
        } catch (IOException crossDevice) {
            // Staging and the plugin root may sit on different mounts; fall back to a recursive copy.
            LOG.debug("atomic move failed ({}), falling back to copy", crossDevice.getMessage());
            copyRecursively(staging, target);
            deleteRecursively(staging);
        }
    }

    /**
     * Builds the classpath for a plugin directory: the directory itself plus any jars inside it or its
     * {@code lib/} subdirectory.
     *
     * @param artifactDir the extracted plugin root
     * @return the ordered classpath entries
     * @throws IOException when the directory cannot be listed
     */
    private List<Path> collectClasspath(Path artifactDir) throws IOException {
        List<Path> entries = new ArrayList<>();
        if (!Files.isDirectory(artifactDir)) {
            return entries;
        }
        // A bare classes layout is a valid plugin shape, so include the root unconditionally.
        entries.add(artifactDir);
        try (Stream<Path> children = Files.list(artifactDir)) {
            children.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .forEach(entries::add);
        }
        Path lib = artifactDir.resolve("lib");
        if (Files.isDirectory(lib)) {
            try (Stream<Path> jars = Files.list(lib)) {
                jars.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".jar"))
                        .sorted()
                        .forEach(entries::add);
            }
        }
        return entries;
    }

    private static URL[] toUrls(List<Path> paths) throws MalformedURLException {
        URL[] urls = new URL[paths.size()];
        for (int index = 0; index < paths.size(); index++) {
            urls[index] = paths.get(index).toUri().toURL();
        }
        return urls;
    }

    private DefaultPluginContext buildContext(PluginDescriptor descriptor, PluginClassLoader loader)
            throws IOException {
        return new DefaultPluginContext(
                descriptor,
                loader,
                layout.ensureDataDir(descriptor.id()),
                DescriptorSupport.configFrom(descriptor),
                platformServices,
                eventBus);
    }

    /**
     * Moves a plugin to a new state, enforcing the state machine and notifying observers.
     *
     * @param record the plugin record to transition
     * @param target the target state
     * @param detail human readable context recorded on the lifecycle event
     */
    private void transition(PluginRecord record, PluginState target, String detail) {
        PluginState previous = record.state();
        PluginStateMachine.requireAllowed(record.pluginId(), previous, target);
        record.state(target);
        fire(PluginLifecycleEvent.of(record.pluginId(), previous, target, detail));
    }

    private void fire(PluginLifecycleEvent event) {
        for (PluginLifecycleListener listener : listeners) {
            try {
                listener.onTransition(event);
                // code-gate-ignore: G.ERR.02 — listener isolation: an observer failure must never break an already-applied transition
            } catch (RuntimeException failure) {
                // An observer must never break a transition that already happened.
                LOG.warn("lifecycle listener {} threw for plugin {}",
                        listener.getClass().getName(), event.pluginId(), failure);
            }
        }
    }

    private static UnloadResult cleanResult(String pluginId, PluginRecord record) {
        return new UnloadResult(pluginId, true, 0, Duration.ZERO, List.of(),
                record.classLoader() == null);
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            deleteRecursively(path);
        } catch (IOException failure) {
            LOG.warn("could not delete {}: {}", path, failure.getMessage());
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        if (Files.isDirectory(path)) {
            try (Stream<Path> children = Files.list(path)) {
                for (Path child : children.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    private static void copyRecursively(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (Stream<Path> children = Files.list(source)) {
            for (Path child : children.toList()) {
                Path destination = target.resolve(child.getFileName().toString());
                if (Files.isDirectory(child)) {
                    copyRecursively(child, destination);
                } else {
                    Files.copy(child, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
