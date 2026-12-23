package org.evochora.datapipeline;

import java.lang.reflect.Constructor;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.evochora.compiler.api.CompilationException;
import org.evochora.datapipeline.resume.ResumeException;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.services.ISimulationSource;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IMonitorable;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.api.services.IServiceFactory;
import org.evochora.datapipeline.api.services.ResourceBinding;
import org.evochora.datapipeline.api.services.ServiceStatus;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;

/**
 * Owns the life cycle of the pipeline's services and binds them to the resources they work with.
 * <p>
 * The manager is built from the block {@code pipeline} of the configuration and reads nothing
 * outside it; {@link ServiceManagerSettings} reads the block. It builds every
 * declared resource once from its {@link ResourceDefinition}, except those
 * {@code startup.excluded-resources} names, builds one factory per declared
 * service, and — unless auto-start is switched off — starts the services named in the startup
 * sequence. A service exists as an object only from a successful {@link #startService(String)}
 * until the next start of the same name; before the first start there is a configured name and a
 * factory, but no instance.
 * <p>
 * <strong>A complete pipeline or none.</strong> Building the manager ends at the first fault of
 * the block, of a resource, of a service entry or of the start of a service of the startup
 * sequence; nothing is skipped. It stops what it started and closes what it built, and throws a
 * {@link PipelineStartException} for a known cause, see {@link #ServiceManager(Config)}.
 * <p>
 * <strong>Resources outlive services.</strong> A start binds a service to the resources its
 * configuration names and, where a resource is contextual, hands the service a wrapper made for
 * that binding rather than the resource itself. Stopping a service leaves both the bindings and
 * those wrappers in place; only {@link #shutdown()} closes the resources. That is what makes a
 * stop/start cycle possible while the process keeps running, and it is also why a manager cannot be
 * used again after a shutdown: closed resources are not reopened.
 * <p>
 * <strong>Failure to start in a running manager.</strong> A start asked for once the manager is
 * built — of one service, of all of them or a restart — that fails leaves the service without an
 * instance, reported as {@link IService.State#STOPPED}, and the manager goes on. A recognised
 * reason — insufficient memory, a program that does not compile, a checkpoint that cannot be
 * resumed from, a rejected configuration — is logged with an explanation. Any other failure,
 * exception or {@link Error}, is a defect and passed on as a {@link ServiceStartException}; the
 * start of all services logs it with its stack trace and starts the ones after it all the same.
 * One method decides whether a reason is recognised; the start in the constructor and the starts
 * asked for later only act on its decision differently.
 * <p>
 * <strong>Failure while running.</strong> The manager does not watch its services. One that ends in
 * {@link IService.State#ERROR} stays registered in that state: it is skipped by
 * {@link #stopAll()}, it makes {@link #isHealthy()} false and shows up in
 * {@link #getServiceErrors()}, and it is replaced only by an explicit start of its name.
 * <p>
 * <strong>Threading.</strong> The registries are concurrent maps and the reporting methods take
 * their snapshots without locking, so they may be called from any thread while services run. The
 * life-cycle methods — starting, stopping, pausing, resuming and restarting one service or all of
 * them, and {@link #shutdown()} — hold the manager's lock, so each one sees the state the previous
 * one left: a start asked for while a stop runs waits for the stop to end. Within the lock,
 * {@link #stopAll()} still stops distinct services in parallel. Should its wait for them be
 * interrupted, it releases the lock while those stops may still run.
 */
public class ServiceManager implements IMonitorable {

    private static final Logger log = LoggerFactory.getLogger(ServiceManager.class);

    private final Map<String, IServiceFactory> serviceFactories = new ConcurrentHashMap<>();
    // Contains all service instances (RUNNING, PAUSED, STOPPED, ERROR)
    // Services are removed only on explicit restart or during shutdown
    private final Map<String, IService> services = new ConcurrentHashMap<>();
    private final Map<String, IResource> resources = new ConcurrentHashMap<>();
    private final Map<String, List<ResourceBinding>> serviceResourceBindings = new ConcurrentHashMap<>();
    private final List<String> startupSequence;
    // The resources that are defined and not built in this node, from startup.excluded-resources
    private final Set<String> excludedResources;
    private final Map<String, List<PendingBinding>> pendingBindingsMap = new ConcurrentHashMap<>();
    // Stores the wrapped resources currently being created for a service (used to coordinate between factory and bindings)
    private final Map<String, Map<String, List<IResource>>> activeWrappedResources = new ConcurrentHashMap<>();
    // Cached reference to the service that owns the current simulation run (set during startService)
    private volatile ISimulationSource simulationSource;

    /**
     * Builds the manager from the block {@code pipeline} and, unless told otherwise, brings the
     * pipeline up: completely, or not at all.
     * <p>
     * In this order, ending at the first fault: the settings are read, every entry of
     * {@code resources} and {@code services} among them; the initializers the resource entries
     * declare in their {@code init} blocks are run, each class once, before any resource class is
     * loaded, because some drivers read system properties when they are loaded; every resource is
     * built. A resource {@code startup.excluded-resources} names is neither built nor is its
     * initializer run. Every service entry is checked: its class, its constructor, and that every
     * binding names a defined resource; a service of the startup sequence must bind only resources
     * that are built. Then, if {@code startup.auto-start} is true and
     * {@code startup.sequence} is not empty, the services it names are started in that order, and
     * a memory estimate for the running pipeline is logged afterwards when a simulation runs among
     * them. Otherwise nothing is started and the services wait for {@link #startAll()} or
     * {@link #startService(String)}.
     * <p>
     * A fault of any of these steps ends the start: nothing is skipped. Before the constructor
     * throws, the services it started are stopped and the resources it built are closed, as
     * {@link #shutdown()} does. A known cause ends it with a {@link PipelineStartException} whose
     * message says what cannot be read, built or started; among them a service of the sequence
     * that cannot start for a cause {@link #startService(String)} recognises, with the explanation
     * that method logs. A cause the manager does not recognise is passed on as it is, a
     * {@link ServiceStartException} for the start of a service, so that whoever handles it logs it
     * with its stack trace.
     *
     * @param pipelineConfig the block {@code pipeline}, holding {@code startup}, {@code resources}
     *                       and {@code services}
     * @throws PipelineStartException if a setting of the block is missing, unknown or of the wrong
     *                                type, {@code startup.sequence} names a service twice,
     *                                {@code startup.excluded-resources} names a resource twice or
     *                                one that is not defined, an initializer cannot be run, a
     *                                resource cannot be built, a service entry cannot be used, a
     *                                service of the sequence binds a resource that is not built,
     *                                a name of the startup sequence
     *                                is not defined, or a service of the sequence cannot start for a
     *                                known cause
     * @throws ServiceStartException if a service of the startup sequence cannot start for a cause
     *                               the manager does not recognise
     */
    public ServiceManager(Config pipelineConfig) {
        ServiceManagerSettings settings = readSettings(pipelineConfig);
        this.startupSequence = settings.startupSequence();
        this.excludedResources = settings.excludedResources();
        log.debug("Initializing ServiceManager...");
        try {
            List<ResourceDefinition> built = settings.resources().stream()
                    .filter(definition -> !excludedResources.contains(definition.name()))
                    .toList();
            // Run resource initializers BEFORE loading any resource classes
            // This allows initializers to set system properties that drivers read at load time
            runResourceInitializers(built);
            instantiateResources(built);
            Set<String> defined = settings.resources().stream().map(ResourceDefinition::name)
                    .collect(Collectors.toSet());
            buildServiceFactories(settings.services(), defined);

            log.debug("ServiceManager initialized with {} resources and {} service factories.", resources.size(), serviceFactories.size());

            boolean autoStart = settings.autoStart();
            if (autoStart && !this.startupSequence.isEmpty()) {
                log.debug("\u001B[34m========== Service Startup ==========\u001B[0m");
                startStartupSequence();

                // Perform memory estimation AFTER services are instantiated
                // This allows iterating over actual service instances
                performMemoryEstimation();
            } else if (!autoStart) {
                log.debug("Auto-start is disabled. Services must be started manually via API.");
            } else {
                log.debug("No startup sequence defined. Services must be started manually via API.");
            }
        } catch (RuntimeException | Error e) {
            // A start gives the whole pipeline or none of it: what was started or built is taken
            // down again before the failure is passed on
            shutdown();
            throw e;
        }
    }

    /**
     * Reads the settings of the manager.
     *
     * @throws PipelineStartException if a setting is missing, unknown or of the wrong type; the
     *                                message names it
     */
    private static ServiceManagerSettings readSettings(Config pipelineConfig) {
        try {
            return ServiceManagerSettings.fromConfig(pipelineConfig);
        } catch (IllegalArgumentException e) {
            throw new PipelineStartException(e.getMessage(), e);
        }
    }

    /**
     * Runs resource initializers before any resource classes are loaded.
     * <p>
     * Initializers are used for early system-level configuration that must happen
     * before certain drivers are loaded (e.g., H2's temp directory must be set
     * before the H2 driver is loaded because H2 caches the value at load time).
     * <p>
     * The method:
     * <ol>
     *   <li>Collects the initializers the resource definitions declare</li>
     *   <li>Deduplicates them by class name (each initializer runs once, with the settings of the
     *       first resource that declares it)</li>
     *   <li>Runs each initializer through the definition of that first resource</li>
     * </ol>
     *
     * @param definitions the definitions of the resources
     * @throws PipelineStartException if an initializer cannot be run; the message names the first
     *                                resource that declares it
     */
    private void runResourceInitializers(List<ResourceDefinition> definitions) {
        // Deduplicate by className; the first one wins, for consistent behaviour
        Map<String, ResourceDefinition> declaringResourceByClass = new LinkedHashMap<>();
        for (ResourceDefinition definition : definitions) {
            definition.initializer().ifPresent(
                    initializer -> declaringResourceByClass.putIfAbsent(initializer.className().name(), definition));
        }

        if (declaringResourceByClass.isEmpty()) {
            return;
        }

        // Run each initializer once, collect executed ones for summary log
        List<String> executedInitializers = new ArrayList<>();
        for (ResourceDefinition definition : declaringResourceByClass.values()) {
            String className = definition.initializer().orElseThrow().className().name();
            log.debug("Running resource initializer: {}", className);
            try {
                definition.runInitializer();
            } catch (ResourceBuildException e) {
                throw new PipelineStartException(e.getMessage(), e);
            }
            // Extract simple class name for readable log
            executedInitializers.add(className.substring(className.lastIndexOf('.') + 1));
        }

        log.debug("Resource initializers executed: {}", String.join(", ", executedInitializers));
    }

    /**
     * Builds every resource.
     *
     * @param definitions the definitions of the resources
     * @throws PipelineStartException if a resource cannot be built; the message names it
     */
    private void instantiateResources(List<ResourceDefinition> definitions) {
        log.debug("\u001B[34m========== Resource Initialization ==========\u001B[0m");
        for (ResourceDefinition definition : definitions) {
            try {
                resources.put(definition.name(), definition.build());
            } catch (ResourceBuildException e) {
                throw new PipelineStartException(e.getMessage(), e);
            }
            log.debug("Instantiated resource '{}' of type {}", definition.name(), definition.className().name());
        }
    }

    /**
     * Checks every service entry and builds a factory for it: its class is loaded, it has the
     * constructor a service has, and every binding names a resource that is defined. A service of
     * the startup sequence must, beyond that, bind only resources that are built; a service outside
     * it may bind an excluded resource, and a start of it through the API is then refused, see
     * {@link #startService(String)}.
     *
     * @param entries the entries of the services
     * @param defined the names of the defined resources, the excluded ones included
     * @throws PipelineStartException if an entry cannot be used, or a service of the startup sequence
     *                                binds a resource that is not built; the message names the
     *                                service
     */
    private void buildServiceFactories(List<ServiceManagerSettings.ServiceEntry> entries, Set<String> defined) {
        log.debug("\u001B[34m========== Service Initialization ==========\u001B[0m");
        for (ServiceManagerSettings.ServiceEntry entry : entries) {
            String serviceName = entry.name();
            String className = entry.className().name();
            Constructor<? extends IService> constructor;
            try {
                constructor = entry.className().load(IService.class).getConstructor(String.class, Config.class, Map.class);
            } catch (IllegalArgumentException e) {
                throw new PipelineStartException(e.getMessage(), e);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("Cannot construct the service class " + className, e);
            }

            List<PendingBinding> pendingBindings = new ArrayList<>();
            for (Map.Entry<String, String> binding : entry.bindings().entrySet()) {
                String portName = binding.getKey();
                ResourceContext context = parseResourceUri(binding.getValue(), serviceName, portName);
                if (!defined.contains(context.resourceName())) {
                    throw new PipelineStartException(String.format("%s: references unknown resource '%s' for port '%s'",
                            ServiceManagerSettings.ServiceEntry.ownerOf(serviceName), context.resourceName(), portName));
                }
                // An excluded resource is not built: the binding holds no resource, and a start of
                // the service is refused
                IResource baseResource = resources.get(context.resourceName());
                if (baseResource == null && startupSequence.contains(serviceName)) {
                    throw new PipelineStartException(notBuilt(serviceName, context));
                }
                pendingBindings.add(new PendingBinding(context, baseResource));
            }
            pendingBindingsMap.put(serviceName, pendingBindings);

            Config settings = entry.settings();
            IServiceFactory factory = () -> {
                try {
                    // Use wrapped resources from activeWrappedResources (populated by startService)
                    Map<String, List<IResource>> injectableResources = activeWrappedResources.get(serviceName);
                    if (injectableResources == null) {
                        throw new IllegalStateException("No wrapped resources prepared for service: " + serviceName);
                    }
                    return constructor.newInstance(serviceName, settings, injectableResources);
                } catch (Exception e) {
                    throw new RuntimeException("Failed to create an instance of service '" + serviceName + "'", e);
                }
            };
            serviceFactories.put(serviceName, factory);
            log.debug("Built factory for service '{}' of type {}", serviceName, className);
        }
    }

    private ResourceContext parseResourceUri(String uri, String serviceName, String portName) {
        String[] mainParts = uri.split(":", 2);

        String usageType;
        String resourceAndParamsStr;

        if (mainParts.length == 2) {
            // Format: "usageType:resourceName?params"
            usageType = mainParts[0];
            resourceAndParamsStr = mainParts[1];
        } else {
            // Format: "resourceName?params" (non-contextual resource)
            usageType = null;
            resourceAndParamsStr = uri;
        }

        String[] resourceAndParams = resourceAndParamsStr.split("\\?", 2);
        String resourceName = resourceAndParams[0];
        Map<String, String> params = new HashMap<>();
        if (resourceAndParams.length > 1) {
            Arrays.stream(resourceAndParams[1].split("&"))
                  .map(p -> p.split("=", 2))
                  .filter(p -> p.length == 2)
                  .forEach(p -> params.put(p[0], p[1]));
        }
        return new ResourceContext(serviceName, portName, usageType, resourceName, Collections.unmodifiableMap(params));
    }

    /**
     * Says that a service binds a resource this node does not build.
     *
     * @param serviceName the configured name of the service
     * @param context the binding, which names the resource and the port
     * @return the message, as one line
     */
    private static String notBuilt(String serviceName, ResourceContext context) {
        return ServiceManagerSettings.ServiceEntry.ownerOf(serviceName) + ": binds resource '" + context.resourceName() + "' for port '"
            + context.portName() + "', which this node does not build";
    }

    /**
     * A binding of a service as its entry names it.
     *
     * @param context the binding: the service, the port, the usage and the resource
     * @param baseResource the resource it binds, or {@code null} if this node does not build it
     */
    private record PendingBinding(ResourceContext context, IResource baseResource) {}

    private void applyToAllServices(Consumer<String> action, List<String> serviceNames) {
        for (String serviceName : serviceNames) {
            try {
                action.accept(serviceName);
            } catch (IllegalStateException | IllegalArgumentException e) {
                log.warn("Could not perform action on service '{}': {}", serviceName, e.getMessage());
            } catch (ServiceStartException e) {
                // A defect in the start of one service, which stops that service but not the rest
                log.error(e.getMessage(), e.getCause());
            }
        }
    }

    /**
     * Starts the services named in the configured startup sequence, in that order.
     * <p>
     * Nothing else is started: a configured service the sequence does not name stays untouched. A
     * service that is not defined, or that is already running and would have to be restarted
     * explicitly, is logged and skipped so the remaining ones still come up. Every other outcome of
     * a start is the one described for {@link #startService(String)}: a service that fails to
     * start is logged and left without an instance, and the rest of the sequence is started all
     * the same.
     */
    public synchronized void startAll() {
        log.debug("\u001B[34m========== Starting Services ==========\u001B[0m");
        applyToAllServices(this::startService, new ArrayList<>(startupSequence));
    }

    /**
     * Starts the services of the startup sequence for the constructor, in that order, and ends at
     * the first that cannot start.
     *
     * @throws PipelineStartException if a service cannot start for a cause the manager recognises;
     *                                the message is the explanation {@link #startService(String)}
     *                                logs for it
     * @throws ServiceStartException if a service cannot start for a cause the manager does not
     *                               recognise
     */
    private void startStartupSequence() {
        for (String name : startupSequence) {
            Optional<String> knownCause = startInstance(name);
            if (knownCause.isPresent()) {
                throw new PipelineStartException(knownCause.get());
            }
        }
    }

    /**
     * Stops every service that is currently running or paused and waits for all of them.
     * <p>
     * The candidates are the startup sequence in reverse, followed by any started service the
     * sequence does not name. Services that have already stopped themselves or ended in
     * {@link IService.State#ERROR} are left alone. Each of the remaining ones is stopped on a
     * thread of its own, so the reversed order decides only in which order the stops are triggered,
     * not in which order they take effect; the call returns once all those threads have finished.
     * If the calling thread is interrupted while waiting, the wait is given up and the interrupt
     * flag is restored, which can leave services still stopping in the background.
     * <p>
     * The services stay registered with the state they ended in, so they can still be inspected and
     * started again. Resources are left open; closing them is {@link #shutdown()}'s job.
     */
    public synchronized void stopAll() {
        log.debug("\u001B[34m========== Stopping Services ==========\u001B[0m");
        // Reversed only to decide which stop is triggered first. The stops themselves run at the
        // same time (see below), so this order does not sequence them: a service later in the list
        // may well finish stopping before one earlier in it.
        List<String> toStop = new ArrayList<>(startupSequence);
        Collections.reverse(toStop);
        services.keySet().stream().filter(s -> !toStop.contains(s)).forEach(toStop::add);
        // Filter to only stop services that are in a stoppable state (RUNNING or PAUSED)
        // This excludes one-shot services that have already stopped themselves
        List<String> actuallyStoppable = toStop.stream()
                .filter(name -> {
                    IService service = services.get(name);
                    if (service == null) return false;
                    IService.State state = service.getCurrentState();
                    return state == IService.State.RUNNING || state == IService.State.PAUSED;
                })
                .collect(Collectors.toList());

        // Stop all services in parallel — each service.stop() blocks until its thread
        // terminates (or times out), so parallel execution reduces total shutdown time
        // from N × timeout to ~1 × timeout.
        List<Thread> stopThreads = new ArrayList<>();
        for (String name : actuallyStoppable) {
            Thread t = new Thread(() -> {
                try {
                    stopInstance(name);
                } catch (Exception e) {
                    // A one-shot service can finish between the selection above and this stop
                    if (services.get(name).getCurrentState() == IService.State.STOPPED) {
                        log.debug("Service '{}' had stopped by itself.", name);
                    } else {
                        log.warn("Could not stop service '{}': {}", name, e.getMessage());
                    }
                }
            }, "shutdown-" + name);
            t.start();
            stopThreads.add(t);
        }
        for (Thread t : stopThreads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // NOTE: Resources are NOT closed here to allow restart via HTTP API.
        // Resources are only closed during JVM shutdown via shutdown() method.
    }
    
    /**
     * Performs a complete shutdown: stops all services and closes all resources.
     * <p>
     * This method should only be called during JVM shutdown (via shutdown hook in Node),
     * NOT during normal stop/start cycling via HTTP API.
     * <p>
     * Once resources are closed, they cannot be reopened, making restart impossible.
     */
    public synchronized void shutdown() {
        stopAll();
        closeAllResources();
    }
    
    /**
     * Closes all resources to ensure clean shutdown.
     * <p>
     * This method is called after all services have been stopped to ensure that
     * resources (especially databases) are properly closed and data is flushed.
     * With DB_CLOSE_ON_EXIT=FALSE, H2 will not close automatically, so we must
     * explicitly close all resources here.
     * <p>
     * Resources that implement {@link AutoCloseable} (H2Database, H2TopicResource)
     * will close their own wrappers before shutting down connection pools.
     * Other resources (e.g., in-memory queues) do not require explicit shutdown.
     */
    private void closeAllResources() {
        log.debug("\u001B[34m========== Closing Resource ==========\u001B[0m");
        
        for (Map.Entry<String, IResource> entry : resources.entrySet()) {
            String resourceName = entry.getKey();
            IResource resource = entry.getValue();
            
            if (resource instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) resource).close();
                    log.debug("Closed resource: {}", resourceName);
                } catch (Exception e) {
                    log.error("Failed to close resource '{}': {}", resourceName, e.getMessage());
                }
            } else {
                log.debug("Resource '{}' does not implement AutoCloseable, skipping", resourceName);
            }
        }
    }

    /**
     * Pauses every service that is currently running.
     * <p>
     * A service in any other state is left alone and says nothing about it: a one-shot service that
     * has finished its work is stopped for good, and a service that is already paused has nothing
     * to pause. Only a service whose state changes between this decision and the call refuses, and
     * that one is logged and skipped while the remaining ones are still asked.
     */
    public synchronized void pauseAll() {
        List<String> running = servicesInState(IService.State.RUNNING);
        log.info("Pausing {} running service(s)...", running.size());
        applyToAllServices(this::pauseService, running);
    }

    /**
     * Resumes every service that is currently paused, returning the pipeline to the state it was in
     * before it was paused.
     * <p>
     * A service in any other state is left alone and says nothing about it; in particular, a service
     * that was stopped before the pause stays stopped, because resuming is not starting. Only a
     * service whose state changes between this decision and the call refuses, and that one is logged
     * and skipped while the remaining ones are still asked.
     */
    public synchronized void resumeAll() {
        List<String> paused = servicesInState(IService.State.PAUSED);
        log.info("Resuming {} paused service(s)...", paused.size());
        applyToAllServices(this::resumeService, paused);
    }

    /**
     * The registered services that are currently in the given state.
     * <p>
     * A snapshot: a service may have left that state by the time the caller acts on the name.
     *
     * @param state the state to look for
     * @return the configured names of the services in that state, in no particular order
     */
    private List<String> servicesInState(IService.State state) {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, IService> entry : services.entrySet()) {
            if (entry.getValue().getCurrentState() == state) {
                names.add(entry.getKey());
            }
        }
        return names;
    }

    /**
     * Stops every service that is running or paused and starts that same set again.
     * <p>
     * The set is taken before the stop and holds every registered service in one of those states,
     * not only the ones the startup sequence names, so a service switched on outside the sequence
     * comes back as well. Services the sequence names are started in its order; the rest follow.
     * <p>
     * Every service that comes back is a new instance with newly bound resources, because a start
     * discards the stopped one — a service that was paused therefore returns running. The resources
     * themselves are neither closed nor reopened.
     */
    public synchronized void restartAll() {
        log.info("Restarting all services...");
        // Taken before the stop, because stopping is what makes this information unavailable.
        // Starting the startup sequence instead would drop every service that was switched on
        // outside it, and drop it silently: the stop reaches every running service, the sequence
        // does not. Services named in the sequence keep its order; the rest follow.
        List<String> running = services.entrySet().stream()
                .filter(e -> {
                    IService.State state = e.getValue().getCurrentState();
                    return state == IService.State.RUNNING || state == IService.State.PAUSED;
                })
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
        List<String> toRestart = startupSequence.stream()
                .filter(running::contains)
                .collect(Collectors.toCollection(ArrayList::new));
        running.stream().filter(name -> !toRestart.contains(name)).forEach(toRestart::add);

        stopAll();

        log.debug("\u001B[34m========== Starting Services ==========\u001B[0m");
        applyToAllServices(this::startService, toRestart);
    }

    /**
     * Registers a custom factory for a service, overriding the config-based factory.
     * <p>
     * This is useful for resume mode where a service needs to be created with
     * pre-existing state rather than fresh from configuration.
     * <p>
     * <strong>Important:</strong> This method must be called BEFORE {@link #startAll()}
     * or {@link #startService(String)} for the custom factory to take effect.
     *
     * @param serviceName The name of the service to override
     * @param factory The custom factory that will create the service instance
     * @throws IllegalArgumentException if the serviceName is not defined in config
     */
    public void registerCustomFactory(String serviceName, IServiceFactory factory) {
        if (!serviceFactories.containsKey(serviceName)) {
            throw new IllegalArgumentException(
                "Cannot register custom factory for unknown service: " + serviceName +
                ". The service must be defined in the pipeline configuration.");
        }
        serviceFactories.put(serviceName, factory);
        log.debug("Registered custom factory for service '{}'", serviceName);
    }

    /**
     * Creates a fresh instance of the named service, binds its resources and starts it.
     * <p>
     * An instance of that name that is still registered in {@link IService.State#STOPPED} or
     * {@link IService.State#ERROR} is discarded together with its resource bindings and replaced. A
     * running or paused instance is not replaced; {@link #restartService(String)} is the way to do
     * that.
     * <p>
     * Resources are prepared before the service is constructed. For each port its configuration
     * names, a contextual resource is asked for a wrapper made for that binding, and it is the
     * wrapper — not the resource behind it — that the service receives and that its binding records;
     * a resource that is not contextual is passed through as it is. Every start asks for new
     * wrappers and nothing here hands them back: they are released when the resource behind them is
     * closed, which happens in {@link #shutdown()}. Repeated starts of one service therefore leave
     * one set of wrappers behind per start.
     * <p>
     * A service that identifies itself as the source of the simulation run becomes the one the
     * manager reports through {@link #getActiveRunId()}.
     * <p>
     * A service whose binding names a resource this node does not build, one that
     * {@code startup.excluded-resources} names, is not started; this, insufficient memory, a program
     * that does not compile, a checkpoint that cannot be resumed from and a rejected configuration
     * are logged with an explanation and not passed on; for a program that does not compile, each of its errors is
     * logged on a line of its own before it. Any other failure, exception or {@link Error}, is a defect and
     * passed on, unlogged, to whoever handles it. In each case the service is left without an
     * instance and is reported as {@link IService.State#STOPPED} afterwards.
     *
     * @param name the configured name of the service
     * @throws IllegalArgumentException if no service of that name is defined
     * @throws IllegalStateException if an instance of that name is still running or paused
     * @throws ServiceStartException if the start failed for a cause the manager does not recognise
     */
    public synchronized void startService(String name) {
        startInstance(name).ifPresent(explanation -> log.error(explanation));
    }

    /**
     * Creates a fresh instance of the named service, binds its resources and starts it, as
     * {@link #startService(String)} describes, and decides whether a start that failed failed for a
     * cause the manager recognises. Of the failure it logs only the errors of a program that does
     * not compile, one line each, since they do not fit the one line of the explanation; the caller
     * acts on the explanation.
     *
     * @param name the configured name of the service
     * @return the explanation of a cause the manager recognises, as one message, or an empty value
     *         when the service was started
     * @throws IllegalArgumentException if no service of that name is defined
     * @throws IllegalStateException if an instance of that name is still running or paused
     * @throws ServiceStartException if the start failed for a cause the manager does not recognise
     */
    private Optional<String> startInstance(String name) {
        // VALIDATION: Check if the service already exists and its state
        IService existing = services.get(name);
        if (existing != null) {
            IService.State state = existing.getCurrentState();
            // Services that have finished (STOPPED/ERROR) can be restarted
            if (state == IService.State.STOPPED || state == IService.State.ERROR) {
                log.debug("Removing previous instance of service '{}' (state: {}) before creating new instance", name, state);
                if (existing == simulationSource) {
                    simulationSource = null;
                }
                services.remove(name);
                List<ResourceBinding> previousBindings = serviceResourceBindings.remove(name);
                if (previousBindings != null) {
                    closeBindings(name, previousBindings.stream().map(ResourceBinding::resource).toList());
                }
            } else {
                // Service is still RUNNING or PAUSED
                throw new IllegalStateException("Service '" + name + "' is already running (state: " + state + "). Use restartService() for an explicit restart.");
            }
        }

        IServiceFactory factory = serviceFactories.get(name);
        if (factory == null) {
            throw new IllegalArgumentException("Service '" + name + "' is not defined.");
        }
        for (PendingBinding pending : pendingBindingsMap.getOrDefault(name, Collections.emptyList())) {
            if (pending.baseResource() == null) {
                return Optional.of(notBuilt(name, pending.context()));
            }
        }

        // The bindings created for this start, so that a start that fails can close them again
        List<IResource> createdBindings = new ArrayList<>();
        try {
            log.debug("Creating a new instance for service '{}'.", name);

            // Step 1: Create wrapped resources ONCE and store them for both injection and bindings
            List<PendingBinding> pendingBindings = pendingBindingsMap.getOrDefault(name, Collections.emptyList());
            Map<String, List<IResource>> wrappedResourcesMap = new HashMap<>();
            Map<ResourceContext, IResource> contextToWrappedResource = new HashMap<>();

            for (PendingBinding pb : pendingBindings) {
                IResource wrappedResource = (pb.baseResource() instanceof IContextualResource)
                        ? ((IContextualResource) pb.baseResource()).getWrappedResource(pb.context())
                        : pb.baseResource();
                createdBindings.add(wrappedResource);
                wrappedResourcesMap.computeIfAbsent(pb.context().portName(), k -> new ArrayList<>()).add(wrappedResource);
                contextToWrappedResource.put(pb.context(), wrappedResource);
            }

            // Step 2: Store wrapped resources for factory to use
            activeWrappedResources.put(name, wrappedResourcesMap);

            try {
                // Step 3: Create service instance (factory will use wrapped resources from activeWrappedResources)
                IService newServiceInstance = factory.create();

                // Step 4: Create ResourceBindings using the SAME wrapped resource instances
                List<ResourceBinding> finalBindings = pendingBindings.stream()
                        .map(pb -> new ResourceBinding(pb.context(), newServiceInstance, contextToWrappedResource.get(pb.context())))
                        .collect(Collectors.toList());
                serviceResourceBindings.put(name, Collections.unmodifiableList(finalBindings));

                services.put(name, newServiceInstance);
                if (newServiceInstance instanceof ISimulationSource source) {
                    simulationSource = source;
                }

                newServiceInstance.start();
            } finally {
                // Step 5: Clean up temporary map
                activeWrappedResources.remove(name);
            }
        } catch (OutOfMemoryError e) {
            // Clean up maps in case of a startup failure.
            clearSimulationSourceIfMatch(services.get(name));
            services.remove(name);
            serviceResourceBindings.remove(name);
            activeWrappedResources.remove(name);
            closeBindings(name, createdBindings);

            // Service remains in stopped state.
            return Optional.of(outOfMemoryAtStart(name));
        } catch (RuntimeException | Error e) {
            // An Error other than running out of memory, such as a class failing to load, ends a
            // start like an exception: it is this service that failed, not the start of the others
            // Clean up maps in case of a startup failure.
            clearSimulationSourceIfMatch(services.get(name));
            services.remove(name);
            serviceResourceBindings.remove(name);
            activeWrappedResources.remove(name);
            closeBindings(name, createdBindings);

            // Unwrap reflection exceptions to find root cause
            Throwable cause = CauseChain.root(e);

            // Sought along the chain rather than taken from its end: a resume failure explains what
            // about the checkpoint is unusable, and explaining it is what gives it a cause of its
            // own — which the unwrapping above would then run past.
            ResumeException resumeFailure = CauseChain.find(e, ResumeException.class);

            // An OutOfMemoryError wrapped by the reflection that builds the service
            if (cause instanceof OutOfMemoryError) {
                return Optional.of(outOfMemoryAtStart(name));
            }

            // Check if this is a compilation error (CompilationException contains formatted error messages)
            if (cause instanceof CompilationException compilationFailure) {
                // Each error on a line of its own, so that every line of the log is one line; the
                // explanation then says what they amount to. Service remains in stopped state.
                for (String error : compilationFailure.getErrors()) {
                    log.error("Service '{}': {}", name, error.replace('\r', ' ').replace('\n', ' '));
                }
                return Optional.of("Compilation failed for service '" + name + "': its programs do not compile");
            }

            // Before the configuration check below, and not by coincidence: a checkpoint that cannot
            // be read reports the argument it could not make sense of, so its cause is often an
            // IllegalArgumentException. Left in the other order, that cause would be read as a
            // configuration error and send the operator to the configuration file.
            if (resumeFailure != null) {
                // Service remains in stopped state.
                return Optional.of("Resume failed for service '" + name + "': " + resumeFailure.getMessage());
            }

            // Check if this is a configuration error (IllegalArgumentException or ConfigException)
            if (isConfigurationError(cause)) {
                // The outermost such error of the chain, not the root: where a service passes on the
                // error of one of its parts, that error names the part. Service remains in stopped state.
                String fault = CauseChain.links(e).stream().filter(ServiceManager::isConfigurationError)
                    .findFirst().orElseThrow().getMessage();
                return Optional.of(ServiceManagerSettings.ServiceEntry.ownerOf(name) + ": " + fault);
            }

            // Any other cause is unknown to the manager: a defect, passed on for whoever handles it
            // to log with the trace that finds it
            throw new ServiceStartException(name, e);
        }
        return Optional.empty();
    }

    /** Whether a failure says that a configuration is rejected. */
    private static boolean isConfigurationError(Throwable failure) {
        return failure instanceof IllegalArgumentException || failure instanceof ConfigException;
    }

    /**
     * Explains that a service could not be started because the heap ran out, with the heap the node
     * has. The cause is known, so the line carries no stack trace.
     *
     * @param name the configured name of the service
     * @return the explanation, as one line
     */
    private static String outOfMemoryAtStart(String name) {
        return "Failed to start service '" + name + "': out of memory (heap "
            + SimulationParameters.formatBytes(Runtime.getRuntime().maxMemory()) + "): start again with a larger heap (-Xmx)";
    }

    /**
     * Stops the named service and waits for it to come to a halt.
     * <p>
     * A name with no registered instance — never started, or already discarded — is logged as a
     * warning and otherwise ignored, which is what lets a stop be asked for without knowing whether
     * anything is running. Otherwise the service's own {@code stop()} is called, which blocks until
     * the service has ended or waiting for it has been given up, and the state it ends in is
     * logged: {@link IService.State#ERROR} as a warning and any state other than that or
     * {@link IService.State#STOPPED} as an error. Neither is acted upon here.
     * <p>
     * The instance stays registered with that final state so it can still be inspected; the next
     * {@link #startService(String)} for the same name discards it. Its resource bindings stay in
     * place and the resource wrappers created for it are not released — that happens only when the
     * resources are closed in {@link #shutdown()}.
     *
     * @param name the configured name of the service
     */
    public synchronized void stopService(String name) {
        stopInstance(name);
    }

    /**
     * {@link #stopService(String)} without the manager's lock, for the threads on which
     * {@link #stopAll()} stops services in parallel while it holds the lock.
     */
    private void stopInstance(String name) {
        IService service = services.get(name);
        if (service == null) {
            log.warn("Attempted to stop service '{}', but it was not found among services.", name);
            return;
        }
        
        log.debug("Stopping service '{}'...", name);
        service.stop();  // Already blocks until thread terminates (max 5 sec)
        
        // Check final state and log
        IService.State finalState = service.getCurrentState();
        if (finalState == IService.State.STOPPED) {
            log.debug("Service '{}' stopped successfully.", name);
        } else if (finalState == IService.State.ERROR) {
            log.warn("Service '{}' stopped with ERROR state.", name);
        } else {
            log.error("Service '{}' in unexpected state after stop(): {}", name, finalState);
        }
        
        // NOTE: Service remains in 'services' map with State STOPPED for monitoring.
        // It will be removed on next startService() or during shutdown().
    }

    /**
     * Pauses the named service.
     * <p>
     * What pausing means, and whether it is allowed in the service's current state, is the service's
     * own decision; this method only forwards the call and reports nothing back.
     *
     * @param serviceName the configured name of the service
     * @throws IllegalArgumentException if no instance of that name is registered, which is also the
     *                                  case for a configured service that has never been started
     */
    public synchronized void pauseService(String serviceName) {
        getServiceOrFail(serviceName).pause();
    }

    /**
     * Resumes the named service.
     * <p>
     * What resuming means, and whether it is allowed in the service's current state, is the
     * service's own decision; this method only forwards the call and reports nothing back.
     *
     * @param serviceName the configured name of the service
     * @throws IllegalArgumentException if no instance of that name is registered, which is also the
     *                                  case for a configured service that has never been started
     */
    public synchronized void resumeService(String serviceName) {
        getServiceOrFail(serviceName).resume();
    }

    /**
     * Stops the named service and starts it again as a fresh instance.
     * <p>
     * The stop half tolerates a service that has no instance, so this also serves to start a
     * configured service for the first time. The new instance is built by the factory and bound to
     * newly wrapped resources, while the resources themselves stay as they are. Both halves behave
     * as described for {@link #stopService(String)} and {@link #startService(String)}, which
     * includes swallowing a recognised start failure and leaving the service without an instance,
     * and passing on one the manager does not recognise.
     *
     * @param serviceName the configured name of the service
     * @throws IllegalArgumentException if no service of that name is defined
     * @throws IllegalStateException if the service did not come to a halt and is still running or
     *                               paused when the start is attempted
     * @throws ServiceStartException if the start failed for a cause the manager does not recognise
     */
    public synchronized void restartService(String serviceName) {
        log.info("Restarting service '{}'...", serviceName);
        stopService(serviceName);
        startService(serviceName);
    }

    /**
     * Closes the bindings of a service instance the manager no longer holds.
     * <p>
     * A binding is what a resource hands out for one service: the manager asks for it when it
     * starts the service, so it closes it when the instance is replaced or its start has failed.
     * A binding that cannot be closed is left as it is, and so is a binding that is the resource
     * itself, which every service bound to it shares and which is closed at shutdown.
     *
     * @param serviceName the service the bindings belong to, for the log
     * @param bindings the bindings created for that service instance
     */
    private void closeBindings(String serviceName, Collection<IResource> bindings) {
        for (IResource binding : bindings) {
            if (!(binding instanceof AutoCloseable closeable) || resources.containsValue(binding)) {
                continue;
            }
            try {
                closeable.close();
            } catch (Exception e) {
                log.warn("Failed to close a binding of service '{}' to resource '{}': {}",
                    serviceName, binding.getResourceName(), e.getMessage());
            }
        }
    }

    private IService getServiceOrFail(String serviceName) {
        IService service = services.get(serviceName);
        if (service == null) {
            throw new IllegalArgumentException("Service not found: " + serviceName);
        }
        return service;
    }

    /**
     * The service instances the manager holds, in no particular order.
     * <p>
     * This is an unmodifiable view of the live registry rather than a copy, so instances started or
     * replaced later show up in it. It holds every service that has been started at least once, in
     * whatever state it has reached — stopped and failed ones included — and nothing for a
     * configured service that has never been started. {@link #getAllServiceStatus()} covers those
     * as well.
     *
     * @return an unmodifiable view of the registered service instances
     */
    public Collection<IService> getAllServices() {
        return Collections.unmodifiableCollection(services.values());
    }

    @Override
    public Map<String, Number> getMetrics() {
        Map<String, Number> metrics = new HashMap<>();
        Map<IService.State, Long> serviceStates = services.values().stream()
                .collect(Collectors.groupingBy(IService::getCurrentState, Collectors.counting()));

        long stoppedCount = serviceFactories.size() - services.size();

        metrics.put("services_total", (long) serviceFactories.size());
        metrics.put("services_running", serviceStates.getOrDefault(IService.State.RUNNING, 0L));
        metrics.put("services_paused", serviceStates.getOrDefault(IService.State.PAUSED, 0L));
        metrics.put("services_stopped", serviceStates.getOrDefault(IService.State.STOPPED, 0L) + stoppedCount);
        metrics.put("services_error", serviceStates.getOrDefault(IService.State.ERROR, 0L));

        Map<IResource.UsageState, Long> resourceStates = serviceResourceBindings.values().stream()
                .flatMap(List::stream)
                .map(binding -> binding.resource().getUsageState(binding.context().usageType()))
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));

        metrics.put("resources_total", resources.size());
        metrics.put("resources_active", resourceStates.getOrDefault(IResource.UsageState.ACTIVE, 0L));
        metrics.put("resources_waiting", resourceStates.getOrDefault(IResource.UsageState.WAITING, 0L));
        metrics.put("resources_failed", resourceStates.getOrDefault(IResource.UsageState.FAILED, 0L));

        return Collections.unmodifiableMap(metrics);
    }

    @Override
    public List<OperationalError> getErrors() {
        return services.values().stream()
                .filter(s -> s instanceof IMonitorable)
                .flatMap(s -> ((IMonitorable) s).getErrors().stream())
                .collect(Collectors.toList());
    }

    @Override
    public void clearErrors() {
        services.values().stream()
                .filter(s -> s instanceof IMonitorable)
                .forEach(s -> ((IMonitorable) s).clearErrors());
        log.info("Cleared errors for all monitorable services.");
    }

    @Override
    public boolean isHealthy() {
        boolean servicesOk = services.values().stream().noneMatch(s -> s.getCurrentState() == IService.State.ERROR);
        boolean resourcesOk = serviceResourceBindings.values().stream()
                .flatMap(List::stream)
                .noneMatch(b -> b.resource().getUsageState(b.context().usageType()) == IResource.UsageState.FAILED);
        return servicesOk && resourcesOk;
    }

    /**
     * The operational errors reported by the registered services, keyed by service name.
     * <p>
     * Only services that can be monitored and that actually have errors appear: a service with an
     * empty error list is left out, as is one that has never been started. The errors are the ones
     * accumulated since the service last had them cleared, which {@link #clearErrors()} does for
     * all of them at once.
     *
     * @return a map from service name to that service's errors, holding no empty lists
     */
    public Map<String, List<OperationalError>> getServiceErrors() {
        return services.entrySet().stream()
                .filter(e -> e.getValue() instanceof IMonitorable)
                .map(e -> new AbstractMap.SimpleEntry<>(e.getKey(), ((IMonitorable) e.getValue()).getErrors()))
                .filter(e -> e.getValue() != null && !e.getValue().isEmpty())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /**
     * The operational errors reported by one service.
     * <p>
     * A service that cannot be monitored has no errors to report and is not distinguished here from
     * one that reports none.
     *
     * @param serviceName the configured name of the service
     * @return that service's errors, or an empty list if it has none or cannot be monitored
     * @throws IllegalArgumentException if no instance of that name is registered, which is also the
     *                                  case for a configured service that has never been started
     */
    public List<OperationalError> getServiceErrors(String serviceName) {
        IService service = getServiceOrFail(serviceName);
        if (service instanceof IMonitorable) {
            return ((IMonitorable) service).getErrors();
        }
        return Collections.emptyList();
    }

    /**
     * A status for every configured service, whether or not it is running.
     * <p>
     * A service without an instance — never started, or discarded after a failed start — is reported
     * as {@link IService.State#STOPPED} with no metrics, errors or resource bindings. The statuses
     * are taken one after another, so they need not describe the same instant.
     *
     * @return a map from service name to that service's current status
     */
    public Map<String, ServiceStatus> getAllServiceStatus() {
        return serviceFactories.keySet().stream()
                .collect(Collectors.toMap(Function.identity(), this::getServiceStatus, (v1, v2) -> v1, LinkedHashMap::new));
    }

    /**
     * The resources the manager instantiated, keyed by their configured name.
     * <p>
     * It holds every configured resource, since a manager whose resources cannot all be built is not
     * built at all, and it is fixed once the manager is built. The map is an unmodifiable view
     * holding the shared instances the services work with, not copies, so a caller may read their
     * state but must not close them — their life cycle belongs to the manager.
     *
     * @return an unmodifiable view of the instantiated resources
     */
    public Map<String, IResource> getAllResourceStatus() {
        return Collections.unmodifiableMap(resources);
    }

    /**
     * Gets a resource with type-safe access.
     * <p>
     * Allows cross-process resource access (e.g., HttpServerProcess accessing
     * database resources created for pipeline services).
     * 
     * @param name Resource name from configuration
     * @param expectedType Expected type of the resource
     * @param <T> Resource type
     * @return The resource instance, cast to expected type
     * @throws IllegalArgumentException if the resource is not defined, is not built in this node
     *                                  because {@code startup.excluded-resources} names it, or has
     *                                  the wrong type; the message says which
     */
    public <T> T getResource(String name, Class<T> expectedType) {
        IResource resource = resources.get(name);

        if (resource == null && excludedResources.contains(name)) {
            throw new IllegalArgumentException(
                "Resource '" + name + "' is not built in this node: startup.excluded-resources names it");
        }
        if (resource == null) {
            throw new IllegalArgumentException(
                "Resource '" + name + "' not found. Available resources: " + resources.keySet()
            );
        }

        if (!expectedType.isInstance(resource)) {
            throw new IllegalArgumentException(
                "Resource '" + name + "' is " + resource.getClass().getName() +
                " but expected " + expectedType.getName()
            );
        }

        return expectedType.cast(resource);
    }

    /**
     * The current status of one configured service.
     * <p>
     * A configured service without an instance — never started, or discarded after a failed start —
     * is reported as {@link IService.State#STOPPED} with no metrics, errors or resource bindings.
     * For an existing instance, health is what the service reports about itself if it can be
     * monitored, and otherwise follows from its state alone: anything but
     * {@link IService.State#ERROR} counts as healthy.
     *
     * @param serviceName the configured name of the service
     * @return a snapshot of the service's state, health, metrics, errors and resource bindings
     * @throws IllegalArgumentException if no service of that name is defined in the configuration,
     *                                  which unlike the life-cycle methods is decided by the
     *                                  configuration and not by whether an instance exists
     */
    public ServiceStatus getServiceStatus(String serviceName) {
        if (!serviceFactories.containsKey(serviceName)) {
            throw new IllegalArgumentException("Service not found: " + serviceName);
        }

        IService service = services.get(serviceName);
        if (service == null) {
            return new ServiceStatus(IService.State.STOPPED, true, Collections.emptyMap(), Collections.emptyList(), Collections.emptyList());
        }

        List<ResourceBinding> resourceBindings = serviceResourceBindings.getOrDefault(serviceName, Collections.emptyList());
        Map<String, Number> serviceMetrics = (service instanceof IMonitorable) ? ((IMonitorable) service).getMetrics() : Collections.emptyMap();
        List<OperationalError> errors = (service instanceof IMonitorable) ? ((IMonitorable) service).getErrors() : Collections.emptyList();
        boolean healthy = (service instanceof IMonitorable) ? ((IMonitorable) service).isHealthy() : (service.getCurrentState() != IService.State.ERROR);

        return new ServiceStatus(
                service.getCurrentState(),
                healthy,
                serviceMetrics,
                errors,
                resourceBindings
        );
    }
    
    // ==================== Memory Estimation ====================
    
    /**
     * Performs worst-case memory estimation for all configured components.
     * <p>
     * Collects estimates from all resources AND services that implement
     * {@link IMemoryEstimatable} and compares the total against available heap.
     * Estimates of category {@link MemoryEstimate.Category#OUTSIDE_HEAP} are memory that
     * {@code -Xmx} does not bound: they are listed in the breakdown and summed into a figure of
     * their own, but neither counted into the totals compared with the heap nor named among the
     * largest components of the heap.
     * <p>
     * <strong>IMPORTANT:</strong> This method must be called AFTER services are
     * instantiated (after the startup sequence was started) to access service instances.
     * <p>
     * Nothing is estimated when no simulation runs in this process: the parameters every estimate
     * is built on are the running simulation's.
     * <p>
     * <strong>Output:</strong>
     * <ul>
     *   <li>INFO log with the estimate, the heap and the memory outside the heap</li>
     *   <li>WARN log if the estimate exceeds -Xmx</li>
     *   <li>WARN log if the JVM does not report its object layout and its heap is larger than
     *       the compressed layout the estimate then takes allows</li>
     *   <li>DEBUG log with per-component breakdown</li>
     * </ul>
     * <p>
     * <strong>Assumptions:</strong> the occupancy, organisms, changes and stack depths of the
     * simulation engine's {@link EstimateAssumptions}; all queues and buffers at full capacity.
     */
    private void performMemoryEstimation() {
        // Only a simulation running in this process knows the environment and the recording it
        // estimates for
        ISimulationSource source = simulationSource;
        if (source == null) {
            log.debug("Memory estimation skipped: no simulation runs in this process");
            return;
        }
        SimulationParameters params = source.getMemoryEstimationParameters();

        long maxHeapBytes = Runtime.getRuntime().maxMemory();

        // Fixed overhead (independent of simulation parameters)
        // - HttpServerProcess: Jetty thread pool (mostly idle, stack-only) + request buffers = ~100 MB
        // - H2ConsoleProcess: Small embedded HTTP server = ~20 MB
        // - H2TcpServerProcess: TCP server for DB connections = ~30 MB
        long nodeProcessOverhead = 150L * 1024 * 1024;

        // The JVM's own memory: a fixed part for its classes, compiled code and threads, and the
        // structures of the garbage collector, which grow with the heap
        long jvmFixedBytes = 250L * 1024 * 1024;
        long jvmHeapShareBytes = maxHeapBytes / 50;

        List<MemoryEstimate> estimates = collectEstimates(params);
        // Memory of the JVM itself lies outside the heap that -Xmx bounds
        estimates.add(new MemoryEstimate(
            "JVM-overhead", jvmFixedBytes + jvmHeapShareBytes,
            String.format("%s (class metadata, compiled code, thread stacks) + 2%% of the heap %s (garbage collector)",
                SimulationParameters.formatBytes(jvmFixedBytes), SimulationParameters.formatBytes(maxHeapBytes)),
            MemoryEstimate.Category.OUTSIDE_HEAP
        ));
        long heapTotal = estimates.stream().filter(ServiceManager::isOnHeap)
                            .mapToLong(MemoryEstimate::estimatedBytes).sum()
                            + nodeProcessOverhead;
        long outsideHeapTotal = estimates.stream().filter(estimate -> !isOnHeap(estimate))
            .mapToLong(MemoryEstimate::estimatedBytes).sum();

        // Log detailed breakdown at DEBUG level
        Map<MemoryEstimate.Category, Long> categoryTotals = new EnumMap<>(MemoryEstimate.Category.class);
        log.debug("Memory estimation breakdown ({} occupied of {} cells, {} max organisms, {} layout):",
            params.occupiedCells(), params.totalCells(), params.maxOrganisms(), params.objectLayout());
        for (MemoryEstimate estimate : estimates) {
            log.debug("  {} -> {}: {}", estimate.componentName(), estimate.formattedBytes(), estimate.explanation());
            categoryTotals.merge(estimate.category(), estimate.estimatedBytes(), Long::sum);
        }
        log.debug("  Node processes (fixed overhead) -> {}", SimulationParameters.formatBytes(nodeProcessOverhead));

        log.debug("Category totals:");
        for (Map.Entry<MemoryEstimate.Category, Long> entry : categoryTotals.entrySet()) {
            log.debug("  {}: {}", entry.getKey().getDisplayName(), SimulationParameters.formatBytes(entry.getValue()));
        }
        log.debug("  Node processes: {}", SimulationParameters.formatBytes(nodeProcessOverhead));

        log.info("Memory estimate: {}, heap: {} (-Xmx), outside the heap: {}",
            SimulationParameters.formatBytes(heapTotal),
            SimulationParameters.formatBytes(maxHeapBytes),
            SimulationParameters.formatBytes(outsideHeapTotal));

        if (heapTotal > maxHeapBytes) {
            log.warn("Memory estimate {} exceeds heap {}: start again with a larger heap (-Xmx{}) or use a smaller environment",
                SimulationParameters.formatBytes(heapTotal),
                SimulationParameters.formatBytes(maxHeapBytes),
                wholeGigabytes(heapTotal));
        }

        // The estimate takes the compressed layout when the JVM does not report its own, which a
        // heap of this size most likely does not use
        if (ObjectLayout.reportedByRunningJvm().isEmpty() && maxHeapBytes > ObjectLayout.COMPRESSED_REFERENCES_HEAP_LIMIT) {
            log.warn("Memory estimate may be too low: this JVM does not report its object layout above 32 GB heap");
        }
    }

    /**
     * Tells whether an estimate is memory of the Java heap, the memory {@code -Xmx} bounds.
     *
     * @param estimate The estimate
     * @return {@code false} for an estimate of category
     *         {@link MemoryEstimate.Category#OUTSIDE_HEAP}, {@code true} for every other
     */
    private static boolean isOnHeap(MemoryEstimate estimate) {
        return estimate.category() != MemoryEstimate.Category.OUTSIDE_HEAP;
    }

    /**
     * Collects memory estimates from all {@link IMemoryEstimatable} resources and services.
     *
     * @param params Simulation parameters for estimation (may use reduced occupancy).
     * @return Mutable list of estimates from all components.
     */
    private List<MemoryEstimate> collectEstimates(SimulationParameters params) {
        List<MemoryEstimate> estimates = new ArrayList<>();
        for (IResource resource : resources.values()) {
            if (resource instanceof IMemoryEstimatable estimatable) {
                estimates.addAll(estimatable.estimateWorstCaseMemory(params));
            }
        }
        for (IService service : services.values()) {
            if (service instanceof IMemoryEstimatable estimatable) {
                estimates.addAll(estimatable.estimateWorstCaseMemory(params));
            }
        }
        return estimates;
    }
    
    /**
     * Returns the run ID of the currently active simulation, or {@code null} if no
     * simulation source service is running.
     *
     * @return the active run ID, or null
     */
    public String getActiveRunId() {
        ISimulationSource source = simulationSource;
        return source != null ? source.getRunId() : null;
    }

    private void clearSimulationSourceIfMatch(IService service) {
        if (service != null && service == simulationSource) {
            simulationSource = null;
        }
    }

    /**
     * Formats a byte count as a heap size for {@code -Xmx}, rounded up to whole gigabytes.
     *
     * @param bytes The heap size in bytes
     * @return the size in gigabytes with the unit letter, such as {@code 3g}
     */
    private static String wholeGigabytes(long bytes) {
        return Math.ceilDiv(bytes, 1024L * 1024 * 1024) + "g";
    }
}