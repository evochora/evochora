---
paths:
  - "src/main/java/org/evochora/datapipeline/**"
  - "src/test/java/org/evochora/datapipeline/**"
---

# Data Pipeline

## Data Pipeline (`src/main/java/org/evochora/datapipeline/`)

**Architecture**: Services use Resources to communicate with each other. Resources abstract away the underlying transport (queues, storage, databases), allowing services to focus on business logic.

**Core Concepts**:
- **Services**: Long-running components that process data (e.g., SimulationEngine, PersistenceService)
- **Resources**: Abstractions for I/O (queues, databases, storage) with consistent lifecycle management
- **ServiceManager**: Orchestrates service lifecycle, creates resources, manages bindings
- **Definitions**: `ResourceDefinition`, `ServiceDefinition` and `AnalyticsPluginDefinition` build a resource, a service and an analytics plugin whose class the configuration names; their nested `Settings` read the entry
- **Flow**: SimulationEngine → Queue → PersistenceService → Storage → IndexerService → Database

**Design Principles**:
- **Dual-Mode Deployment**: Services share nothing but resources, and which implementation stands behind a resource is configuration: in the process of the node, or reached over the network
- **Service Lifecycle**: All services implement `IService` with states: STOPPED, RUNNING, PAUSED, ERROR
- **Resource Abstraction**: Resources implement `IResource` with usage-specific states (ACTIVE, WAITING, FAILED)
- **Constructor DI**: Services receive `(String serviceName, Config settings, Map<String, List<IResource>> resources)`, called by `ServiceDefinition`
- **Abstract Base**: Services extend `AbstractService` for common lifecycle, thread management, error tracking
- **Resource Helpers**: Use `getRequiredResource()` and `getOptionalResource()` from AbstractService
- **Config Validation**: Validate all config parameters in constructor with clear error messages
- **Bindings**: A resource that implements `IContextualResource` hands each service one object for its binding (`getWrappedResource`); the status API shows that object. It is a general wrapper when it needs only the resource's interface, and a class of the implementation under a shared base class when it has to call the implementation itself. It is never placed in front of another object made for the same service
- **Monitoring**: All services and resources expose operational state via `IMonitorable`
- **Competing Consumers**: All services except SimulationEngine must have the capability to operate as competing consumers
- **Atomic Artifacts**: All created artifacts must be created atomically to ensure resume functionality can always start from final artifacts
- **No Migrations**: Persisted data is read or resumed only by the build that wrote it. Formats carry no version and are never migrated; a run written by an older build is analysed with that build
- **The engine emits, the pipeline aggregates**: the counters the runtime keeps today (deaths, genomes) stay; a new counter or observation field in the engine for an indexer's sake needs the maintainer's approval. What an indexer or chart needs is derived in the pipeline from the recorded data

**Error Handling & Logging**:
- **Transient Errors** (service/resource continues): `log.warn("msg", args)` + `recordError(code, msg, details)` - throw only if the caller must handle the failed operation
- **Fatal Errors** (service/resource cannot serve any caller): a resource: `log.error("msg", args)` - `recordError(code, msg, details)` + THROW exception. Recording is required: a resource does not stop itself, so its state is invisible unless it is recorded. A service only throws: the failure ends it, and `AbstractService` logs it once and records it as `SERVICE_FAILED`
- **A failure while an entry is built or started** — a resource, a service — only throws, with a short message that says what is wrong; the class neither logs nor records it. Whoever builds the entry, `ResourceDefinition` or the `ServiceManager`, puts the kind and the name of the entry before the message, and it is reported as one line: `Resource 'tick-storage': setting 'root-directory' is missing`. So in its constructor and its start a class does not name itself, and it reads its settings with `ConfigReader.ofEntry`, whose messages name nothing. A part within an entry does say what it is, and among several of a kind which one: `Resource 'index-database': environment strategy: setting 'chunk-directory' is missing`. The part reads its settings with `ConfigReader.named`. `ofEntryWithoutKeyCheck` and `namedWithoutKeyCheck` are for classes that do not reject unknown keys yet. In running operation no building place stands above a failure, and a class names itself in its messages
- **A Class Name Is a Setting**: whoever reads an entry takes the name of a class with `ConfigReader.requiredClassName`, and the definition that builds the entry loads it with `ClassName.load`. A class that is not found or is of the wrong kind is a fault of the setting, `Resource 'x': setting 'class-name' names 'org.x.Storage', which is not found (<file>: <line>)`, and the message is complete. `ResourceDefinition`, `ProcessDefinition`, `ControllerDefinition` and `CommandDefinition` report it as the exception of their kind, so that it is told apart from what a constructor throws. A class without the constructor its building place calls is a defect of the class and goes on as an unknown cause, with its stack trace
- **A Settings Class Creates No Exception**: a value that breaks a rule of the class is reported through `ConfigReader.invalid`, which gives the message its form and its place; `ConfigSettingsRulesTest` enforces it
- **A Fault of the Configuration Has a Type of Its Own**: `ConfigReader` reports every fault as an `InvalidConfigurationException` with a complete message. Whoever reads settings through it and treats the fault as a known cause catches exactly this type, never `IllegalArgumentException`, which may as well come from a defect. Only the place behind which classes read their settings without the reader, `ServiceManager.isConfigurationError`, recognises `IllegalArgumentException` and `ConfigException` as well
- **Normal Shutdown** (InterruptedException): `log.debug("msg", args)` - re-throw exception - NO recordError()
- **Retry Logic**: Use `log.debug()` during retries, then follow transient/fatal rules after exhaustion
- **Stack Traces**: pass the exception ONLY when the cause is a bug or unknown (see the logging rules) - never when the message can say what went wrong
- **Health Status**: Services/Resources are unhealthy if `errors.isEmpty() == false` or state == ERROR

**Monitoring & Metrics**:
- **O(1) Recording**: All metric recording MUST be O(1) - no lists, no sorting, no iteration
- **Use utils.monitoring**: `SlidingWindowCounter` for throughput/counts, `PercentileTracker` for latencies
- **AtomicLong Counters**: For simple counts (messages processed, bytes transferred, errors)
- **No Overhead**: Metric collection must not impact critical path performance
- **Reading Does Not Wait**: `getMetrics()`, `getErrors()` and `isHealthy()` run in the thread of the status API, and `getUsageState()` in the thread of whoever asks; none of them waits for anything outside the JVM; a figure only a broker or a database knows is sampled in the background
