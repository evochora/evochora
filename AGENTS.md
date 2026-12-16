# AGENTS.md

## Project Overview

Evochora is an artificial life simulator for research into digital evolution. It features:
- Custom n-dimensional simulation environment with thermodynamic constraints
- Multi-pass EvoASM compiler converting assembly to VM machine code
- High-performance runtime with embodied virtual organisms
- Modular data pipeline separating hot execution from cold data processing
- Web-based visualization and analysis frontends

## Repository Layout

- `src/main/java/` – Application code (compiler, runtime, datapipeline, CLI, node)
- `src/main/proto/` – Protobuf definitions for data pipeline communication
- `src/main/resources/` – Configuration files, compiler messages, reference.conf
- `src/main/web/` – Web frontend (HTML, CSS, JavaScript); goes into the jar under `web/`
- `src/test/java/` – Unit and integration tests
- `src/test/resources/` – Test resources and configurations
- `src/test/web/` – Web frontend tests (vitest), laid out like `src/main/web/`
- `src/testFixtures/` – JUnit extensions and test utilities
- `docs/` – Documentation (EVOASM_SPEC.md, CLI_USAGE.md, proposals)
- `assembly/` – EvoASM programs: the ancestors (`ancestors/`), the library of behaviors they are built from (`lib/`), examples and test programs
- `config/` – User-facing configuration (evochora.conf)
- `notebooks/` – The analysis notebook and its requirements
- `extensions/` – The VS Code extension for EvoASM
- `tools/` – Tools for development: the trace recorder (`trace/`), scripts of the CI (`ci/`), the benchmarks that run on the benchmark host (`bench-server/`)
- `infrastructure/` – The image of the node (`image/`), the demo system at evochora.org (`demo/`) and load tests for it (`load-tests/`)
- `build.gradle.kts` – Gradle build configuration
- `package.json`, `package-lock.json` – The web frontend's npm packages; Gradle installs them
- `gradlew`, `gradlew.bat`, `gradle/wrapper/` – Gradle wrapper
- `gradle/pmd/ruleset.xml` – PMD rules for the static check of dead code and known defect patterns

## Build & Run (Java/Gradle)

**Java 25 required.** Configure in IDE or use `JAVA_HOME`.

```bash
./gradlew build              # Full build with tests
./gradlew clean assemble     # Assemble without tests
./gradlew test               # All tests
./gradlew unit               # Fast unit tests only (@Tag("unit"))
./gradlew integration        # Integration tests only (@Tag("integration"))
./gradlew webTest            # Web frontend tests (vitest, src/test/web)
./gradlew run --args="node run"  # Run simulation node
./gradlew run --args="--help"    # Show CLI help
./gradlew installDist        # Distribution for development under build/install/evochora, run on JAVA_HOME
./gradlew installLocalPlatformDist  # This machine's platform distribution, with its Java runtime, under build/install
./gradlew platformDistributions     # Every published archive, one per platform and one without Java, under build/distributions
./gradlew jmhJar             # Build the JMH benchmark jar (see docs/dev/BENCHMARKING.md)
./gradlew newCodeCoverage    # Coverage of the lines changed against origin/main (needs a test run first)
```

## Running the Application

**Start the simulation node:**
```bash
./gradlew run --args="node run"
```

**With custom configuration:**
```bash
./gradlew run --args="--config my-config.conf node run"
```

**Show available commands:**
```bash
./gradlew run --args="--help"
```

**Get help for specific command:**
```bash
./gradlew run --args="help compile"
./gradlew run --args="help node"
```

### HTTP API for Pipeline Control

When the node is running, it exposes a REST API for controlling and monitoring the data pipeline:

The base path is `/pipeline/api`, formed by the route nesting in the HTTP process's `routes` block.

**Pipeline-wide control:**
- `GET /pipeline/api/status` - Get overall pipeline status
- `POST /pipeline/api/start` - Start all services
- `POST /pipeline/api/stop` - Stop all services
- `POST /pipeline/api/restart` - Restart all services
- `POST /pipeline/api/pause` - Pause all services
- `POST /pipeline/api/resume` - Resume all services

**Individual service control:**
- `GET /pipeline/api/service/{serviceName}/status` - Get service status
- `POST /pipeline/api/service/{serviceName}/start` - Start specific service
- `POST /pipeline/api/service/{serviceName}/stop` - Stop specific service
- `POST /pipeline/api/service/{serviceName}/restart` - Restart specific service
- `POST /pipeline/api/service/{serviceName}/pause` - Pause specific service
- `POST /pipeline/api/service/{serviceName}/resume` - Resume specific service

## Assembly Compile System
The compiler is invoked through the CLI. For details and examples, see the **Compile** section in `docs/CLI_USAGE.md`.

- Primary user-facing entry point: `bin/evochora compile --source-root <root> --file=<path> [--env=<dimensions>:<torus|bound>]`

Source roots define base directories (or HTTP URLs) from which module paths are resolved. Use `--source-root path:PREFIX` for named roots and `PREFIX:path` in directives to target them.

The compiler produces a JSON `ProgramArtifact` with machine code layout, labels, registers, procedures, environment properties, and source/ token maps that can be used for debugging and analysis.

## Configuration

Every setting has its default and its explanation in `src/main/resources/reference.conf`.
`config/evochora.conf` is the template for an experiment and sets only what it changes. Where
Evochora looks for its configuration, how the project directory is found and how a configuration
file is built is described in [`docs/CLI_USAGE.md`](docs/CLI_USAGE.md#3-configuration). The full
order of the sources, system properties and environment variables among them, stands in the JavaDoc
of `ConfigLoader`.

## Agent Guidelines

The project's [AI Policy](AI_POLICY.md) binds the people who work with agents; the following rules make an agent's work comply with it:

- **Act only on instruction.** An agent does what a person has asked for in this session and nothing beyond it; it opens no issue or pull request, posts no comment and makes no change that was not asked for. A decision about a contribution or a review is made by a person; the agent prepares it and does not take it.
- **Disclose the work.** Everything an agent writes as a contribution, a commit, a pull request, an issue, a comment, ends with the trailer line `Assisted-by: <agent>:<model>`, for example `Assisted-by: Claude:claude-opus-5-5`. An agent never names itself in a `Co-Authored-By` line: an author is a person. A research output an agent helps to produce carries the disclosure the policy requires of it.
- **Leave the work explainable.** An agent writes so that the person who contributes the work can read, understand and explain it.

There is a central document for AI agent guidelines that defines architectural principles and review standards. All agents, automated workflows, and human developers should adhere to these rules.

- **Single Source of Truth:** [`.agents/architecture-guidelines.md`](.agents/architecture-guidelines.md)

### General Principles
- **Allowed changes**: Refactors, bug fixes, unit tests, documentation improvements, safe dependency updates (patch/minor versions)
- **Avoid without explicit request**: Core configuration changes, architectural modifications, breaking changes
- **Code quality**: Prefer minimal diffs, write comprehensive tests, maintain existing code style. There is no "cosmetic" or "low" finding: a flaw found is a flaw fixed. After a change, every consequence is checked against the code by an explicit checklist — each mirrored definition (Java enum, JS constants, proto schema, DTO) by name
- **Communication**: Explain reasoning for changes, ask when uncertain about architectural decisions
- **No Fallbacks**: Never hide problematic states or errors with fallback behavior — always fail early! A second behavior the system falls back to is a heuristic that hides what went wrong
- **Verify before claiming**: read the code before answering about its behaviour; re-check remembered facts and subagent results against the code; a claim about dependency direction, dead code or consumers is backed by a grep, never by the diff alone; a claim about the code names where it stands — file and line, or the method that shows it — unasked
- **Verify the goal**: a change is done when the stated goal is demonstrably achieved in the code paths, not when the build is green
- **Complete the check first**: a finding, analysis or recommendation is presented with its check complete — never with "still to verify" attached
- **Observation before interpretation**: state what the data shows, then what it might mean, then what would falsify that reading; a correlation is reported as a correlation, with the reverse direction and confounders considered before naming a cause
- **Scientific claims**: a statement about the simulation's behaviour is either verified or marked as an assumption; scientific terms only where their meaning and applicability are understood

### How decisions are made

Nothing goes from idea to code directly. Every change, however clear it looks, passes through the
same path: the problem is stated, the space of options is laid out, each option is examined from
all sides, one is chosen with the maintainer, and only then is it built. This is how open-source
projects that last make their decisions; everything built has to be carried for years.

- **Options before a solution.** A proposal names the alternatives it was chosen against — at
  least "do nothing" and "drop the idea" — and says for each what it costs: in performance,
  in strictness, in complexity, in what lands on the maintainer's desk. The first workable
  option is never the proposal; it is one row in the comparison.
- **Every side, before the decision.** Each option is examined for its pitfalls before it is
  presented: what it breaks, which call sites, formats and invariants it touches, which edge
  case or interaction defeats it, what it costs on the hot path, what it makes harder later.
  The search is for the case in which the option fails, not for confirmation that it works.
  The proposal names only the pitfalls that can become a problem, each with the case in which
  it does; checks that came back clean are not listed. A concern found later restarts the
  comparison; it does not get patched in.
- **A clean way or no way.** When no option can be implemented cleanly within the existing
  architecture, the idea is dropped or parked as an idea (see `docs/proposals/README.md`), not built in a
  reduced form. Half of a feature is worse than none, because it fixes the design before the
  design is understood. A flaw does not become clean by moving to another layer, and a flaw
  the proposer names is the objection, not a footnote.
- **Decisions are recorded, not implied.** A decision with scope becomes a proposal
  (see `docs/proposals/README.md`); a small decision made along
  the way is stated in the commit message. Code never carries a decision that nothing recorded.
- **The path never shortens; the depth scales.** A typo fix and a runtime change walk the same
  path, but the comparison for the typo fix is one sentence. What is never skipped is naming
  what else could have been done and why it was not.

# Architectural Principles

## Package Dependencies (all of `src/main/java/org/evochora/`)

Which top-level package may reference which other top-level package:

```text
cli          →  node, datapipeline, compiler, runtime
node         →  datapipeline, runtime
datapipeline →  compiler, runtime
compiler     →  runtime
runtime      →  (nothing)
util         →  (nothing)
```

- **Authority**: `PackageDependencyRulesTest` enforces this graph and is the single source of truth. The graph is repeated here for orientation only — when the two disagree, the test is right.
- **Every package but `runtime` may use `util`**: it holds the helpers that belong to no part of Evochora, such as walking the causes of an exception, and depends on nothing. A helper that knows about runs, organisms, the pipeline or the node belongs to that part instead.
- **`runtime` depends on nothing**: every part around the simulation core can be replaced without touching it.
- **`compiler → runtime` is intended**: the instruction set is what the compiler targets. The compiler sees it through `IInstructionSet`; only the adapter in `compiler.isa` reads the runtime's declarations, and `EnvironmentProperties`, the world a program is laid out for, is the one other runtime type the compiler takes.
- **Process wrappers belong to `node`, domain logic to `datapipeline`**: node owns process lifecycles, not what runs inside them. An adapter joining the two lives on node's side, which is the permitted direction.
- **Adding an edge**: a new dependency the graph does not permit fails the test, which names the classes involved. Withdraw the import, or change the rule and let the change be reviewed. Editing the rule is legitimate — doing it by reflex is what destroys its value.
- **Inside `datapipeline`**, the same test keeps a service apart from the resource it uses: `datapipeline.api` references neither `datapipeline.resources` nor `datapipeline.services`; a resource references no service; a service and the HTTP process of the node reference no class under `datapipeline.resources`, only the interfaces under `datapipeline.api`. A resource that stores what analytics plugins compute takes the description of a table as data and references no plugin.
- **`datapipeline.backends`** holds what the implementations of one technology share across kinds of resources, one package per technology: `backends.h2` for the database and the topic kept in H2, `backends.artemis` for the queue and the topic on an Artemis broker. A backend uses only the classes directly in `datapipeline.resources`, such as `Disturbance`, and `util`; it uses no concrete resource, no service, nothing of `datapipeline.api` and no other backend. Only the concrete resources under `datapipeline.resources` use a backend, and the node process that runs a backend's server, which is `node.processes.broker` for Artemis.

## Compiler (`src/main/java/org/evochora/compiler/`)

- **Eleven-Phase Pipeline**: Lexer (1) → PreProcessor (2) → Parser (3) → Semantic Analyzer (4) → Token Map Generator (5) → AST Post-Processor (6) → IR Generator (7) → IR Rewriting (8) → Layout Engine (9) → Linker (10) → Emitter (11). `Compiler.java` is the only class that knows this order.
- **Package Layout**: `frontend/` and `backend/` are siblings under `compiler/`, each holding its phase orchestrators, registries and handler interfaces; `features/` holds one package per feature, `model/` the three data formats and `model/expression`, the values they share and the vocabulary of computations: the fixed names of index, vector and typing, and the names no program may define (`ReservedNames`). A handler interface lives in the package of the phase it serves - there is no separate `spi` package. Handler and registration interfaces carry the `I` prefix (`IPreProcessorHandler`, `ILinkingRule`); the sealed roots of data, which `CompilerArchitectureRulesTest` lists, do not
- **Immutability**: Compiler phases are immutable - each phase creates an immutable object and passes it to the next
- **Single Execution**: Every phase runs exactly once for all modules of a compilation - there is no per-module loop, and no phase may access a previous phase
- **No Direct Calls**: Phases never call other phases, and handlers never call other handlers. A handler that needs another feature's work reads it from the phase's input data, never from the other handler
- **Phases Share Only Data**: A phase uses only its own logic. From an earlier phase it takes results, which are data: records and interfaces, never a class with behaviour. Logic that phases share lives outside the phases, in the `frontend` root (`TreeWalker`, `ModuleContextTracker`, `ScopeTracker`, `DirectiveLine`) or in a phase-free package (`isa`, `diagnostics`, `expression`); a handler of a feature uses the logic of its own phase only, takes from earlier phases their data only, and references nothing of a later phase; the `frontend` root and the phase-free packages reference no phase
- **Results, Not Side Channels**: A phase returns its result to the Compiler; it never exposes results through getters for a later phase to pull. From phase 7 on, the IR is the single source of truth - what is not in the IR does not exist for the backend
- **Thin Orchestrators**: A phase class walks its input and dispatches. Logic lives in the handlers features register, or for the kinds the core fixes, in a class next to the phase. `Compiler.java` runs the phases in order and does nothing else
- **Registry-Based Dispatch**: What features extend goes through the phase's registry; what the core fixes is `sealed` and handled by an exhaustive `switch`; what a node can do is asked through a capability interface, never by feature type. One registry per phase: the lexer symbols (`lexerSymbol`; a set held in `FeatureRegistry` and handed to the `Tokenizer`, without a registry class of its own), the scan handlers of the Lexer phase (`dependencyScanHandler`, a map by directive word held in `FeatureRegistry`), `PreProcessorHandlerRegistry` (which also holds the block kinds with their handlers and the top-level-only directives, `preprocessorBlock` and `preprocessorTopLevelOnly`), `ParserStatementRegistry` (which also holds the block kinds of the parser with their handlers, `parserBlock`), `ModuleSetupRegistry` and `AnalysisHandlerRegistry`, `TokenMapContributorRegistry`, `PostProcessHandlerRegistry`, `IrConverterRegistry`, `RewriteRegistry`, `LayoutDirectiveRegistry`, `LinkingRegistry` and `LinkingDirectiveRegistry`, `EmissionContributorRegistry`; besides them the `OperationRegistry` (`operation`), which every phase that computes reads. Features fill them through `IFeatureRegistrationContext`
- **Feature-Slicing**: Features (not phases) are the unit of code organization. Each feature is a self-contained package with all its components (parser handler, AST node, semantics handler, IR converter, etc.). Features register themselves into phase registries. Reason: a feature is the unit of change ("add procedures", "add imports"), so its components belong together even though they run in different phases; organized by phase, every change would spread across the whole pipeline. A feature that builds on another declares it in `requires()`, the one place where it names another feature; the compiler refuses a feature list that lacks a requirement, and `CompilerArchitectureRulesTest` allows no other reference between features
- **Feature-Agnostic Core**: Core infrastructure (phases, SymbolTable, data formats) must never reference specific features. Features depend on phases, not vice versa. The only place that knows which features exist is `StandardFeatures.java`
- **Three Pure Data Formats**: Token (`model/token/`), AST (`model/ast/`), IR (`model/ir/`) are strictly separated. No cross-dependencies between them. `SourceInfo`, `Value` (`model/expression`, the one value of the compiler: a number, a typed value, a vector, a molecule type or a position, the first three of which a program can write as a literal) and the tree of a computation, `Expression` (`model/expression`), are the only shared types: an AST node never holds a `Token`, it carries the token's `SourceInfo`
- **Fixed Kinds**: The core fixes the three IR item kinds, the four operand forms (a register, a literal, a name, a computation) and the three IR operand forms (a register, a literal, a label reference). A feature extends the IR through directives and their handlers, or by subtyping `IrInstruction`; it never adds a kind. Computations are fixed the same way: the kinds of value (`Kind`, `Value`), the nodes of a computation (`Expression`) and the notations and levels of an operation (`Notation`, `Level`); a feature adds operations, never one of these
- **Stateless Features**: Features and their handlers hold no compilation state. Compilation data flows through phase contexts (e.g., PreProcessorContext, IrGenContext), not through features. Phase-internal state (register alias scopes while parsing, the macro table while preprocessing) lives in that phase's context and dies with the phase; data that crosses a phase boundary is returned to the Compiler and handed to the next phase as input. Within phase 4 a feature keeps what it needs per placement in the symbol table's store (`ModuleScope.record`/`update`), as an immutable record of its own type that the core never reads and that a change replaces by its copy; `freeze()` ends the replacing with the scope, and no later phase reads the store
- **Pure Data Records**: Core data types (Symbol, AstNode subtypes, IR items) are pure records. Placement/scoping knowledge lives in the SymbolTable and phase contexts, not in the data records themselves.
- **Output Equivalence**: A compiler change that must not alter generated code passes `CompilerOutputEquivalenceTest` unchanged: it compiles the reference program under `src/test/resources` and compares the artifact with the checked-in one. An intended change regenerates the reference artifact and says so in the pull request. Passing tests alone do not prove identical output

## Runtime (`src/main/java/org/evochora/runtime/`)

- **Snapshot Tick Semantics**: All organisms act against the environment as it was at the start of the tick. Wave 1 (plan + organism-local instructions) runs on the worker pool or inline; wave 2 (environment-modifying instructions) runs sequentially after conflict resolution. The thread count (`runtime.parallelism`, `parallelism-scaling`) changes speed only, never the result.
- **Conflict Resolution**: Contenders for one cell are ranked by a per-tick priority computed from seed, tick and organism ID (`OrganismRandom.tickStreamSeed()`); the loser is booked as a failed instruction (`"Lost write conflict"`, error penalty) and retries with its instruction pointer held.
- **Two Kinds of Randomness**: The root `IRandomProvider` serves the sequential parts of a tick (tick plugins, birth/death handlers) and is checkpointed. Anything executing for an organism inside the parallel wave — instructions, interceptors, label matching — uses `Organism.getRandom()`, whose values are computed from seed, tick, organism ID and draw index and need no persistence. Drawing from the root provider inside the wave throws; `ParallelWave.isActive()` is the guard.
- **Organism Autonomy**: Each Organism is a self-contained VM with own registers, stacks, and energy
- **Self-Contained Machine Code**: Execution reads nothing from the program artifact. Everything a `CALL`, a jump or a parameter binding needs is in the molecules the compiler placed, so code that arose by mutation runs by the same rules as compiled code. The artifact serves the compiler's consumers, the visualizer and the data pipeline, never the runtime.
- **Embodied Organisms**: Organisms have an instruction pointer (IP) and data pointers (DPs) navigating the n-D grid
- **Instruction Registry**: All instructions register via `Instruction.init()` with unique IDs and planners
- **Immutable Environment**: Environment is read-only during conflict resolution
- **Opaque Cell Index**: The environment stores its grid in 32-cell tiles, and every world dimension must be a multiple of 32. Outside `org.evochora.runtime.model` no method takes or returns a layout index: code and plugins see cells through coordinates, the `CellView` handed to owned-cell visitors, and the flat-index visits used for serialization. Every order that can influence a result — mutation operators, label candidates, seeding, death handlers, persisted cells — is defined over the flat index, the row-major numbering of `EnvironmentProperties` in which cells are persisted, so results and persisted bytes do not depend on the memory layout; `DeterministicExecutionTest` and `ResumeForkNeutralityTest` prove this by running scenarios under tile sides 1 and 32
- **Energy-First**: Every action costs energy; zero energy = organism death
- **An Organism's Failure Is Never an Exception**: Whatever an organism can do wrong — an operand of the wrong type, an empty stack, a cell it may not touch, a step across the edge of a bounded world — is detected by an explicit check and reported through `organism.instructionFailed(reason)`; no instruction, helper or accessor throws for it, and no `catch` turns an exception into a failure. Every exception that escapes a tick is therefore a defect in the runtime or in a plugin: it ends the run (the engine goes to `ERROR`, the run is continued with the corrected build through `node resume`), and it is logged once, with its stack trace and the tick, organism and instruction it happened in
- **Bounded Worlds**: In a world with topology `BOUND`, the instruction pointer, the data pointers and the birth position lie inside the world at every moment. A step that would leave it is the organism's failure: the instruction fails and the stall recovery moves the instruction pointer on, as it does when the skip budget is exhausted. A return address beyond the edge is a legitimate frame content; the `RET` to it is the step that fails
- **Molecule Types**: Adding a molecule type touches four places and no more: its constant in `Config`, its registration in `MoleculeTypeRegistry` (name and value format), its colour in `MoleculeTypeColors`, and its entry in the visualizer's `MoleculeTypePalette.js`. Tests fail when the registration or the colour is missing; the visualizer's table has no test yet. Code may react to a particular type, but it must not enumerate types so that every new type forces an edit: no exhaustive `switch`, no "every type except …" list, no further per-type table. How a value is read and written follows the value format the type declares (`MoleculeValueFormat`), never the type itself. A central class such as `Molecule` carries no type-specific method in its public interface

## Data Pipeline (`src/main/java/org/evochora/datapipeline/`)

**Architecture**: Services use Resources to communicate with each other. Resources abstract away the underlying transport (queues, storage, databases), allowing services to focus on business logic.

**Core Concepts**:
- **Services**: Long-running components that process data (e.g., SimulationEngine, PersistenceService)
- **Resources**: Abstractions for I/O (queues, databases, storage) with consistent lifecycle management
- **ServiceManager**: Orchestrates service lifecycle, creates resources, manages bindings
- **Flow**: SimulationEngine → Queue → PersistenceService → Storage → IndexerService → Database

**Design Principles**:
- **Dual-Mode Deployment**: Services share nothing but resources, and which implementation stands behind a resource is configuration: in the process of the node, or reached over the network
- **Service Lifecycle**: All services implement `IService` with states: STOPPED, RUNNING, PAUSED, ERROR
- **Resource Abstraction**: Resources implement `IResource` with usage-specific states (ACTIVE, WAITING, FAILED)
- **Constructor DI**: Services receive `(String serviceName, Map<String, List<IResource>> resources, Config options)`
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
- **A resource that cannot be built** only throws, with a short message that says what is wrong: it never came to exist, so it has no state to record. Whoever builds it writes the one line, as the service manager does with `Failed to instantiate resource`
- **Normal Shutdown** (InterruptedException): `log.debug("msg", args)` - re-throw exception - NO recordError()
- **Retry Logic**: Use `log.debug()` during retries, then follow transient/fatal rules after exhaustion
- **Stack Traces**: pass the exception ONLY when the cause is a bug or unknown (see below) - never when the message can say what went wrong
- **Health Status**: Services/Resources are unhealthy if `errors.isEmpty() == false` or state == ERROR

**Monitoring & Metrics**:
- **O(1) Recording**: All metric recording MUST be O(1) - no lists, no sorting, no iteration
- **Use utils.monitoring**: `SlidingWindowCounter` for throughput/counts, `PercentileTracker` for latencies
- **AtomicLong Counters**: For simple counts (messages processed, bytes transferred, errors)
- **No Overhead**: Metric collection must not impact critical path performance
- **Reading Does Not Wait**: `getMetrics()`, `getErrors()` and `isHealthy()` run in the thread of the status API, and `getUsageState()` in the thread of whoever asks; none of them waits for anything outside the JVM; a figure only a broker or a database knows is sampled in the background

## Node (`src/main/java/org/evochora/node/`)

- **Process Pattern**: All long-running components implement `IProcess` (start/stop methods)
- **Dependency Injection**: Node resolves process dependencies via topological sort and constructor injection
- **Constructor Signature**: Processes receive `(String processName, Map<String, Object> dependencies, Config options)`
- **Lifecycle Order**: Start in dependency order, stop in reverse order (LIFO)
- **Graceful Shutdown**: Shutdown hook ensures all processes stop cleanly
- **Service Registry**: Use ServiceRegistry for sharing services between processes
- **Abstract Base**: Processes extend `AbstractProcess` for common dependency resolution
- **HTTP Controllers**: Controllers extend `AbstractController`, register routes via `registerRoutes(RoutesConfig, String basePath)`
- **HTTP API**: Endpoints at `/visualizer/api/*`, `/analyzer/api/*`, `/pipeline/api/*` — the route nesting in the HTTP process's `routes` block puts `api` under the area, not the other way round

## CLI (`src/main/java/org/evochora/cli/`)

- **Entry Point**: `CommandLineInterface.main()`. Before it, the start scripts run `JavaVersionGuard` (source set `launcher`, compiled for the oldest Java the compiler targets) on any Java other than the runtime a distribution brings, so that an older Java stops with a message naming the Java Evochora needs
- **PicoCLI**: Use PicoCLI annotations for commands and options
- **Command Pattern**: Each command implements `Callable<Integer>` with exit codes (0=success, 1=error, 2=system error)
- **Subcommands**: `node run`, `node resume`, `node fork`, `node show`, `compile`, `inspect`, `video`, `cleanup`
- **Help System**: Support `--help`, `help [command]` for all commands

## Architectural Review

For significant changes, an architecture review agent is available. Key principles enforced:
- Dual-mode deployment compatibility (in-process and cloud)
- Services communicate through abstract resource interfaces only
- All data-consuming services must be idempotent
- Serialization happens at resource layer, not in services

See `.agents/architecture-guidelines.md` for full review criteria.

## Key Libraries

- **Typesafe Config**: Application configuration (`Config` objects); system properties override a setting, environment variables are available to substitutions
- **SLF4J + Logback**: Structured logging (`LoggerFactory.getLogger()` instead of `System.out.println`)
- **PicoCLI**: CLI framework with annotations (`@Command`, `@Option`, `@Parameters`)
- **Javalin**: HTTP server for REST APIs; the node creates every instance through `JavalinFactory`
- **Protobuf**: Data pipeline communication (binary serialization)
- **JUnit**: Testing with tags (`@Tag("unit")` or `@Tag("integration")`)

## Testing Guidelines

**Framework & Tagging:**
- Use JUnit with `@Tag("unit")` or `@Tag("integration")`
- **Unit tests**: <0.2s runtime, no I/O (filesystem, network, database)
- **Integration tests**: Everything else, but MUST still be fast (target: <1s per test)
- The name of a test class ends in `Test` or `Tests`; the build runs no other class as a test
- A test of a JUnit extension runs small test cases through the JUnit Platform Test Kit and checks whether they pass or fail. They are static classes nested in that test, and their names end in `TestCase`, so that the suite does not run them as tests

**A test that fails:**
- Before the tests are run again, copy the reports of the failed run (`build/test-results/test` and `build/reports/tests/test`) to a place the next run does not overwrite. This holds most of all for a test that fails once and passes when repeated: its report is the only record of what went wrong.

**Cleanup & Artifacts:**
- Tests MUST NOT leave any artifacts (files, directories, processes)
- Use `@AfterEach` with proper cleanup logic
- If database needed: use in-memory (e.g., in-memory H2)

**Isolation:**
- The suite runs in two JVMs. Gradle distributes classes, never methods, so every class must pass in whichever JVM and order it lands in; nothing may depend on another class having run first
- No fixed ports, directories or database names: bind port 0 or ask the OS for a free port, use `@TempDir` or `Files.createTempDirectory`, give in-memory databases a UUID name
- No wall-clock assertions ("finished within 10 ms"): assert behaviour and let Awaitility bound the wait

**Production code serves the program, not the tests:**
- Tests adapt to the production code, never the other way round: no constructor, factory, parameter or widened visibility that exists only so that a test can call it more conveniently
- A test that needs an object builds it the way the program does, from its configuration or its public API; a helper for that lives in the test sources

**Assertions & Timing:**
- Use Awaitility for async conditions: `await().atMost(...).until(...)`
- **NEVER use `Thread.sleep()` in tests**

**Test Data:**
- A test brings everything it runs on: its configuration and its programs. It never reads `config/evochora.conf` or a program under `assembly/`, so that a change to what the project ships does not turn it red
- Assembly code: inline in the test. A program too large for that, or one that imports others, lies under `src/test/resources` beside the test's package; a copy of a shipped program says in its header that it is deliberately not kept in step with the original
- Protobuf messages: construct inline using builders
- Instruction set: Call `Instruction.init()` before compiler/runtime tests

**Log Assertions (LogWatchExtension):**
- **CRITICAL**: LogWatchExtension fails tests automatically on any WARN/ERROR logs
- DEBUG/INFO logs: allowed by default (can optionally assert with `@ExpectLog`)
- WARN/ERROR logs: MUST use `@ExpectLog(level=WARN/ERROR, messagePattern="...")` if explicitly provoked
- **NEVER use `@AllowLog(level=WARN/ERROR)` without patterns** - this defeats the purpose of LogWatchExtension
- Only use `@ExpectLog` for logs you explicitly provoked in the test
- The level of `@ExpectLog` and `@AllowLog` means that level only: an ERROR neither meets an expectation of a WARN nor is allowed by an allowance for one

**Defect tests:**
- **Test first**: a bugfix starts with a test that reproduces the defect and fails; the fix makes it pass. No fix without the red test before it

**Coverage:**
- `jacocoTestCoverageVerification` fails the build below 50% line coverage (JaCoCo); the goal remains 60%+
- Raising the bound is a deliberate change, made once the suite has grown past it
- `newCodeCoverage` asks the other question: of the lines a branch changes, how many the tests
  reach. It measures nothing of its own — it intersects the JaCoCo report with `git diff` against
  the merge base — and covers the same code as the gate above, the source sets `main` and
  `launcher` that `build.gradle.kts` names once for both
- On a pull request the figure appears as a comment — from a fork, in the job log only, because
  its token may not write. There is no bound yet: the task reports and passes; setting
  `newCodeCoverage.minimum` turns it into a gate that fails the build — a share between 0 and 1,
  the same form the bound above takes
- JaCoCo is the only measure of coverage. What an automated review reports under that name —
  CodeRabbit's docstring coverage, its test coverage — measures something else against a bound
  of its own and is ignored; it is no review finding

**Benchmarks:**
- JMH benchmarks live in `src/jmh/`; they are relative before/after measurements, never absolute references
- Procedure, required environment conditions, and validity criteria: [docs/dev/BENCHMARKING.md](docs/dev/BENCHMARKING.md)

## Logging Guidelines

**Framework:**
- Use SLF4J + Logback: `LoggerFactory.getLogger(this.getClass())`
- Code that runs inside the node (`node`, `datapipeline`, `runtime`, `compiler`) NEVER writes to `System.out` or `System.err`: a running node's console is watched by nobody, and only its log is read. `ConsoleOutputRulesTest` enforces this
- The console belongs to the command line interface in `cli`, before a node runs or instead of one: the commands that run once for a user (`compile`, `inspect`, `video`, `cleanup`, help and version) write their results, progress and errors there, and the node commands `node resume` and `node fork` an error in their arguments or checkpoint before the node starts; so do the launcher's Java check, which runs before logging exists, and the welcome banner, not shown with `JSON` logging

**Log Levels:**

`INFO` is for the person who started the node. It says what that person has to know and nothing else:
- where Evochora works and what it runs: the project directory and the configuration file, the run the simulation engine started, resumed or forked, the memory estimate
- how to reach the node: the address of the web interface and of the database
- that the node is up, that it is shutting down and that it has stopped
- an event that person caused or that concerns the run: services paused, resumed or restarted through the API (one line for the action, not one per service), an automatic pause, a limit that was reached, messages of an earlier run that were discarded, a write to the dead letter queue

`DEBUG` is the bookkeeping of the parts: every service, resource and process that is instantiated, started, paused, resumed, stopped or closed, the configuration a service started with, and all operational detail (batch processing, retries, interrupts, shutdown and drain steps, connection pools, schema setup, message claim and ack). Whoever needs it sets the level of that one class in `logging.levels`.

`WARN` and `ERROR` by component:
- **ServiceManager & Node**: `WARN`: an operation that failed (a service that did not stop in time, a resource that could not be closed)
- **Services**: `WARN`: transient errors, always with a `recordError()` call (duplicate detection, retries exhausted, resource unavailable, DLQ full, configuration warnings). `ERROR`: none of its own: a fatal error is thrown, and `AbstractService` logs it once
- **Resources**: `WARN`: transient operational errors (query failed, parse error, rollback failed, claim conflict reassignment, sampler errors), always with `recordError()`. `ERROR`: fatal errors (connection pool failed, delegate creation failed, schema setup failed, connection acquisition failed), always with `recordError()`
- **A disturbance is reported once, by the resource it belongs to.** A resource whose backend is away (a broker that cannot be reached, a lost connection) sits that out: it tries again and hands no failure to the service. It writes one `WARN` with `recordError()` when the disturbance begins and one `INFO` when it is over, through `Disturbance`; the attempts in between are `DEBUG`. A service does not report the resource's disturbance again. It reports the consequence it draws itself, such as a batch that is written a second time

**Format:**
- Single-line logs only (no multi-line output). This is strict for every message without a stack trace; a stack trace is multi-line by nature and is the one exception
- No phase/version prefixes in log messages
- Include context: service name, resource name, consumer group, relevant parameters

**Stack Traces:**
A stack trace exists to find out what went wrong. When the system already knows, it is noise: it hides
the message that tells the operator what to do and makes a system that reacted exactly as intended look
unstable. So the one question is whether the cause is known.
- **Known cause** (configuration, user input, a resource that is gone, a broker that does not answer — everything the system anticipated and handles): NO stack trace
  - `log.warn("msg", args)` or `log.error("msg", args)` without exception parameter
  - The message says what went wrong and what to change. Where the cause reached the catch site as an exception — a pool that cannot connect, a file that cannot be read — the message carries the messages of the cause chain (`e.getMessage()` and the causes below it), because that is where the diagnosis is; the frames add nothing to it
- **Bug** (invariant violation, should-never-happen condition) or **unknown cause** (a broad `catch` at a boundary that cannot tell a bug from anything else): WITH stack trace
  - `log.error("msg", args, exception)` or `log.error("msg", args, new IllegalStateException("Invariant violation"))`
  - The trace is for the developer: it is what finds the defect
  - At ERROR, not DEBUG: production runs at INFO, and a cause that is only visible at DEBUG is not visible when it matters
- For transient errors: `log.warn("msg", args)` without exception parameter
- For fatal errors: `log.error("msg", args)` then throw exception
- For interruption/shutdown: `log.debug("msg", args)` then re-throw

**Examples:**
```java
// Good - what the person who started the node has to know (INFO)
log.info("Pausing {} running service(s)...", running.size());
log.info("Simulation started: run={}, environment=[{}, {}], seed={}, sampling={}", runId, shape, topology, seed, samplingInterval);

// Good - lifecycle of one part (DEBUG)
log.debug("Closed resource: {}", resourceName);
log.debug("PersistenceService started: batch=[size={}, timeout={}s], idempotency={}",
    maxBatchSize, batchTimeoutSeconds, idempotencyTracker != null ? "enabled" : "disabled");

// Good - Service operation (DEBUG)
log.debug("Successfully wrote batch {} with {} ticks", storageKey, batch.size());

// Good - Resource operation (DEBUG)
log.debug("H2 database '{}' connection pool started (max={}, minIdle={})", name, maxPoolSize, minIdle);

// Good - Transient error (WARN)
log.warn("Failed to send message to queue '{}'", queueName);
recordError("SEND_FAILED", "Queue full", "Queue: " + queueName);

// Good - Fatal error (ERROR) - expected, no stack trace
log.error("Cannot initialize database connection pool for '{}'", dbName);
throw new RuntimeException("Database initialization failed");

// Good - Bug detection (ERROR) - unexpected, WITH stack trace
if (type == TYPE_CODE && value == 0 && marker != 0) {
    log.error("CODE:0 with marker={} - fixing to marker=0", marker,
              new IllegalStateException("Invariant violation: CODE:0 must have marker=0"));
    marker = 0;
}

// Good - Interruption (DEBUG)
log.debug("Service '{}' interrupted during queue.take()", serviceName);
throw new InterruptedException();
```

## Documentation Guidelines

**JavaDoc Requirements:**
- ALL non-private members (public, protected, package-private) of production code — everything under `src/main` — MUST have complete JavaDoc in **English**
- Test code: a test class and its helpers are documented. A test method follows what is customary in the class it stands in — JavaDoc where its name and its body do not already say what is set up and what has to come out, none where they do
- Private members: JavaDoc optional but recommended for complex logic
- JavaDoc MUST be self-contained: never reference proposals, plan steps, ticket numbers, or conversation context (e.g., "will be added in step C4", "created in ticket #123"). A reader must understand the comment without any external context. Describe what the code *is* and *does*, not what *changed* or *will change*.

**Class-Level Documentation:**
- Purpose and responsibility
- Key features (bullet list with `<ul><li>`)
- Architectural notes (patterns used, design decisions)
- Thread safety guarantees
- Relationship to parent/child classes

**Method-Level Documentation:**
- Purpose (what the method does, not how)
- All parameters with validation rules (`@param`)
- Return value semantics (`@return`)
- All exceptions with conditions (`@throws`)
- Thread safety if method-specific
- For interface methods: which capability/interface it belongs to

**References to proposals:**
- No document outside `docs/proposals/`, no skill and no comment refers to a proposal: a proposal moves with its status, and a reference to it goes stale

**Flagship documents:**
- `README.md` and `docs/SCIENTIFIC_OVERVIEW.md` are the project's public face. Edits derive from the document's structure and purpose, never from "a place where it fits"; exact wording is proposed before editing and approved hunk by hunk; links point to durable targets only; index entries are timeless; claims stay scientifically restrained

**Template Methods:**
- Document subclass responsibilities clearly
- Specify contract (what must be implemented/extended)
- Provide examples for complex patterns

**Example:**
```java
/**
 * Sends a message to the topic.
 * <p>
 * This method may block while the topic cannot take the message, and returns once
 * it has taken it.
 * <p>
 * <strong>Thread Safety:</strong> This method is thread-safe and can be called
 * concurrently by multiple threads.
 *
 * @param message The message to send (must not be null).
 * @throws InterruptedException if interrupted while waiting for internal resources.
 * @throws NullPointerException if message is null.
 */
void send(T message) throws InterruptedException;
```

## CI & PR Expectations

- CI: GitHub Actions that run `./gradlew check` on Ubuntu, Windows and macOS (includes the PMD gate), and start each platform distribution on its platform with `tools/ci/start_test.py`: every relative link in the archive's documents must lead to a file the archive holds and, where it names a place in a document, to a heading or an anchor there, and the standard configuration, with a plugin added that the start test builds against the archive's `lib/` and puts into its `plugins/`, must run until every indexer has processed ticks and the plugin has run, and shut down, with no WARN or ERROR logged and no JVM warning. Archives and image are published only when all of that passes.
- PR must include: a summary of what changed and why, the verification that was performed, green CI.
- Branch naming: short and purpose-describing, e.g. `feature/<topic>`.

### Pull Request Workflow

**Nothing is pushed without the maintainer's explicit approval** — not the first push, not a
follow-up, not a one-line fix, however obvious the change looks. Approval for one push is never
approval for the next; each one is asked for separately.

1. Before every push: fetch and merge `origin/main` (parallel work happens on this repository);
   when new commits arrived, merge and test first — never push unmerged.
2. Before every push: run `./gradlew check`, not just `test` — the CI has a PMD gate.
3. After every push: wait for CI **and** for all configured automated reviews before
   anything else happens.
4. Verify every review finding against the code yourself (reviews can contradict each other),
   then put **every** finding to the maintainer, one at a time and none left out. How much a
   finding matters is the maintainer's judgement: calling one negligible, or bundling several so
   that some disappear into a summary, takes that decision away from them.
5. A round ends only when every one of its points has been settled. Until then the branch stays
   untouched; then all agreed changes are applied together, approval to push is asked for, and
   the push happens once. Pushing in the middle of a round restarts every automated review on an
   unfinished state and spends a round for nothing — CodeRabbit grants one review per hour, so
   the second reviewer is simply absent from the round that follows.
6. Small findings — from a review or noticed in passing — are fixed on the branch in their own
   commit, never deferred to other PRs. Only a finding with real scope or risk is raised for a
   decision instead.
7. Whether a change goes through a PR or is pushed directly is the maintainer's call.
8. Merging happens only after the maintainer's approval.
