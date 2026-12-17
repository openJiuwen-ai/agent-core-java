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
        if (!verdict.safe()) {
            throw new PluginException(null, "plugin artifact rejected: " + verdict.summary());
        }

        Path staging = null;
        try {
            staging = layout.newStagingDir();
            extractor.extract(pluginFile, staging);

            Path manifest = locateManifest(staging);
            LoadedDescriptor loaded = DescriptorLoader.load(manifest, manifestParser);
            PluginDescriptor descriptor = loaded.descriptor();

            if (records.containsKey(descriptor.id())) {
                throw new PluginDependencyException(descriptor.id(),
                        "plugin " + descriptor.id() + " is already installed; uninstall it first");
            }
            verifyDependencies(descriptor);

            Path target = layout.pluginVersionDir(descriptor.id(), descriptor.version());
            moveIntoPlace(staging, target);
            staging = null;

            PluginRecord record = new PluginRecord(descriptor, target);
            try {
                withLock(descriptor.id(), () -> {
                    records.put(descriptor.id(), record);
                    transition(record, PluginState.INSTALLED, "artifact extracted to " + target);
                    return record;
                });
            } catch (PluginException | RuntimeException failure) {
                records.remove(descriptor.id());
                deleteQuietly(target);
                throw failure;
            }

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
            if (record.hasLiveResources() || record.state() != PluginState.INSTALLED
                    || record.state() == PluginState.UNINSTALLED) {
                report = withdraw(record, "uninstall");
            }

            if (record.state() != PluginState.UNINSTALLING
                    && PluginStateMachine.isAllowed(record.state(), PluginState.UNINSTALLING)) {
                transition(record, PluginState.UNINSTALLING, "removing files");
            }

            deleteQuietly(layout.pluginDir(pluginId));
            deleteQuietly(layout.dataDir(pluginId));

            records.remove(pluginId);
            locks.remove(pluginId);
            retentionDetector.forget(pluginId);
            drainCoordinator.forget(pluginId);
            splitPackageDetector.unregister(pluginId);
            pluginGate.unregister(pluginId);

            LOG.info("uninstalled plugin {}: clean={}", pluginId, report.isClean());
            return report;
        });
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

            PluginClassLoader loader = new PluginClassLoader(
                    pluginId,
                    toUrls(collectClasspath(record.artifactDir())),
                    DefaultPluginManager.class.getClassLoader(),
                    descriptor.classloaderConfig().whitelist());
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
            List<String> published = eventBus.registerEventHandlers(registrar.drain());
            factories.forEach(record::addFactory);
            record.publishedHandlerIds(published);

            // Open and immediately close a drain gate so withdrawal always has a gate to close.
            drainCoordinator.beginCall(pluginId);
            drainCoordinator.endCall(pluginId);

            transition(record, PluginState.ENABLED,
                    published.size() + " handler(s) from " + factories.size() + " extension(s)");
            LOG.info("enabled plugin {} with {} handler(s)", pluginId, published.size());
        } catch (PluginException failure) {
            rollbackEnable(record, failure);
            throw failure;
        } catch (IOException | RuntimeException failure) {
            rollbackEnable(record, failure);
            throw new PluginException(pluginId,
                    "cannot enable plugin: " + failure.getMessage(), failure);
        }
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
    }

    /**
     * Runs the prepare stage for every factory against one shared registrar.
     *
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
     */
    private UnloadResult hotUpdateLocked(String pluginId, Path newPluginFile) throws PluginException {
        PluginRecord record = records.get(pluginId);

        SecurityVerdict verdict = securityChecker.inspect(newPluginFile);
        if (!verdict.safe()) {
            throw new PluginException(pluginId,
                    "replacement artifact rejected: " + verdict.summary());
        }

        Path staging = null;
        try {
            staging = layout.newStagingDir();
            extractor.extract(newPluginFile, staging);

            LoadedDescriptor loaded = DescriptorLoader.load(locateManifest(staging), manifestParser);
            PluginDescriptor newDescriptor = loaded.descriptor();
            if (!pluginId.equals(newDescriptor.id())) {
                throw new PluginException(pluginId,
                        "replacement artifact declares plugin id '" + newDescriptor.id()
                                + "', expected '" + pluginId + "'");
            }

            Path newDir = layout.pluginVersionDir(newDescriptor.id(), newDescriptor.version());
            moveIntoPlace(staging, newDir);
            staging = null;

            PluginDescriptor previousDescriptor = record.descriptor();
            Path previousDir = record.artifactDir();
            boolean wasEnabled = record.state() == PluginState.ENABLED;

            // Build the new generation while the old one keeps serving.
            PluginClassLoader newLoader = new PluginClassLoader(
                    pluginId,
                    toUrls(collectClasspath(newDir)),
                    DefaultPluginManager.class.getClassLoader(),
                    newDescriptor.classloaderConfig().whitelist());
            DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar(pluginId);
            DefaultPluginContext newContext = new DefaultPluginContext(
                    newDescriptor,
                    newLoader,
                    layout.ensureDataDir(pluginId),
                    DescriptorSupport.configFrom(newDescriptor),
                    platformServices,
                    eventBus);

            List<ExtensionFactory> newFactories;
            try {
                newFactories = instantiateFactories(pluginId, newDescriptor, newLoader);
                prepareAll(pluginId, newFactories, newContext, registrar);
            } catch (PluginException preparationFailure) {
                destroyFactories(pluginId, newFactories = List.of());
                closeLoader(pluginId, newLoader);
                deleteQuietly(newDir);
                throw preparationFailure;
            }

            List<String> oldHandlerIds = List.copyOf(record.publishedHandlerIds());
            PluginClassLoader oldLoader = record.classLoader();
            List<ExtensionFactory> oldFactories = List.copyOf(record.factories());

            // Publish-then-unpublish keeps at least one live handler for every affected type.
            List<String> published = wasEnabled
                    ? eventBus.replacePublished(oldHandlerIds, registrar.drain())
                    : eventBus.registerEventHandlers(registrar.drain());

            if (!wasEnabled) {
                // A disabled plugin skips the LOADING edge during a hot update, so walk the state
                // machine explicitly instead of jumping straight to ENABLED.
                if (PluginStateMachine.isAllowed(record.state(), PluginState.LOADING)) {
                    transition(record, PluginState.LOADING, "hot update while disabled");
                }
            }

            record.clearLoadedGeneration();
            record.classLoader(newLoader);
            newFactories.forEach(record::addFactory);
            record.publishedHandlerIds(published);
            record.descriptor(newDescriptor);
            record.artifactDir(newDir);
            retentionDetector.trackClassLoader(pluginId, newLoader);

            UnloadResult report = wasEnabled
                    ? retireGeneration(pluginId, oldLoader, oldFactories, oldHandlerIds)
                    : closeLoaderOnly(pluginId, oldLoader, oldFactories);

            if (!previousDescriptor.version().equals(newDescriptor.version())) {
                // Only delete the old tree once its loader is closed.
                deleteQuietly(previousDir);
            }
            if (!wasEnabled && PluginStateMachine.isAllowed(record.state(), PluginState.ENABLED)) {
                transition(record, PluginState.ENABLED, "hot updated while disabled");
            }

            fire(PluginLifecycleEvent.of(pluginId, PluginState.ENABLED, PluginState.ENABLED,
                    "hot updated " + previousDescriptor.version() + " -> " + newDescriptor.version()));
            LOG.info("hot updated plugin {} {} -> {}",
                    pluginId, previousDescriptor.version(), newDescriptor.version());
            return report;
        } catch (IOException failure) {
            throw new PluginException(pluginId,
                    "cannot hot update plugin: " + failure.getMessage(), failure);
        } finally {
            deleteQuietly(staging);
        }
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
        // believes is stopping would be worse than a stale call failing loudly.
        List<String> handlerIds = List.copyOf(record.publishedHandlerIds());
        if (!handlerIds.isEmpty()) {
            eventBus.unregisterEventHandlers(handlerIds);
        }
        record.publishedHandlerIds(List.of());

        destroyFactories(pluginId, record.factories());
        record.factories().clear();

        boolean loaderClosed = closeLoader(pluginId, record.classLoader());
        record.classLoader(null);
        // Revoke capabilities together with the handlers: a withdrawn plugin must not retain grants.
        pluginGate.unregister(pluginId);

        RetentionReport report = retentionDetector.detect(pluginId);

        PluginState nextState = (!drainResult.drained() || report.hasResidue())
                ? PluginState.STALE
                : PluginState.DISABLED;
        if (PluginStateMachine.isAllowed(record.state(), nextState)) {
            record.state(nextState);
        } else {
            record.state(previous);
        }
        fire(new PluginLifecycleEvent(pluginId, previous, record.state(), Instant.now(),
                reason + "; drained=" + drainResult.drained(), null));

        if (record.state() == PluginState.STALE) {
            LOG.warn("plugin {} is stale after withdrawal: {}", pluginId, report.summary());
        }

        return new UnloadResult(
                pluginId,
                drainResult.drained(),
                drainResult.inflightCount(),
                drainResult.drained() ? drainResult.waited() : drainResult.waited(),
                report.retainedHandlerIds(),
                loaderClosed);
    }

    /**
     * Retires a previous generation during a hot update, leaving the plugin enabled.
     *
     * @return a drain report describing the retired generation
     */
    private UnloadResult retireGeneration(
            String pluginId,
            PluginClassLoader oldLoader,
            List<ExtensionFactory> oldFactories,
            List<String> oldHandlerIds) {

        DrainResult drainResult = drainCoordinator.drain(pluginId, drainTimeout);
        if (!oldHandlerIds.isEmpty()) {
            // replacePublished already withdrew these; this is a defensive second pass.
            eventBus.unregisterEventHandlers(oldHandlerIds);
        }
        destroyFactories(pluginId, oldFactories);
        boolean loaderClosed = closeLoader(pluginId, oldLoader);

        RetentionReport report = retentionDetector.detect(pluginId);
        return new UnloadResult(
                pluginId,
                drainResult.drained(),
                drainResult.inflightCount(),
                drainResult.waited(),
                report.retainedHandlerIds(),
                loaderClosed);
    }

    /** Closes an old generation that was never published, used when hot updating a disabled plugin. */
    private UnloadResult closeLoaderOnly(
            String pluginId,
            PluginClassLoader oldLoader,
            List<ExtensionFactory> oldFactories) {
        destroyFactories(pluginId, oldFactories);
        boolean loaderClosed = closeLoader(pluginId, oldLoader);
        return new UnloadResult(pluginId, true, 0, Duration.ZERO, List.of(), loaderClosed);
    }

    private void destroyFactories(String pluginId, List<ExtensionFactory> factories) {
        for (ExtensionFactory factory : factories) {
            try {
                factory.destroy();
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

    /** Undoes a partially completed enable so a retry starts from a clean slate. */
    private void rollbackEnable(PluginRecord record, Throwable failure) {
        String pluginId = record.pluginId();
        record.lastFailure(failure);

        List<String> handlerIds = List.copyOf(record.publishedHandlerIds());
        if (!handlerIds.isEmpty()) {
            try {
                eventBus.unregisterEventHandlers(handlerIds);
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
    private interface LockedAction<T> {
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

    /** Moves a plugin to a new state, enforcing the state machine and notifying observers. */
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
