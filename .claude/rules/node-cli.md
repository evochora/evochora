---
paths:
  - "src/main/java/org/evochora/node/**"
  - "src/main/java/org/evochora/cli/**"
  - "src/test/java/org/evochora/node/**"
  - "src/test/java/org/evochora/cli/**"
---

# Node and CLI

## Node (`src/main/java/org/evochora/node/`)

- **Process Pattern**: All long-running components implement `IProcess` (start/stop methods)
- **Dependency Injection**: Node builds and starts the processes in the order of `startup-sequence` and hands each one the services its `require` names through the constructor; a required process stands before it in the sequence
- **Constructor Signature**: Processes receive `(String processName, Map<String, Object> dependencies, Config settings)`, called by `ProcessDefinition`, whose nested `Settings` read the entry
- **A Process That Cannot Be Built or Started**: For a known cause it throws a `ProcessStartException` from its constructor or its `start()`, with a message that says what is wrong and does not name the process; `Node` writes the one line `Process '<name>': <message>`. A fault `ConfigReader` reports while the constructor reads the settings, an `InvalidConfigurationException`, goes through: `ProcessDefinition` turns it into the `ProcessStartException`. Where the cause lies in an entry the process itself builds, as in the pipeline, the message already names that entry, and `ProcessStartException.ofNamedEntry` passes it on without the process before it. The node is built completely or not at all: static files that cannot be set up or a controller that cannot be built end the start as well, with the line `Process 'http': controller '<name>': <message>` for a controller
- **Lifecycle Order**: Start in the order of `startup-sequence`, stop in reverse order (LIFO)
- **Graceful Shutdown**: Shutdown hook ensures all processes stop cleanly
- **Abstract Base**: Processes extend `AbstractProcess` for common dependency resolution
- **HTTP Controllers**: A controller is an entry of `controllers` in the settings of the HTTP process, with `class-name`, `path` and `settings`. `ControllerDefinition` builds it through the constructor `(ControllerDependencies dependencies, Config settings)`; its nested `Settings` read the entry. The controller takes the service manager, the resources `resource-bindings` names and the `ControllerRoutes` from the `ControllerDependencies`, and registers its routes via `registerRoutes(RoutesConfig, String basePath)`. The controllers are built in the alphabetical order of their names. A controller answers its failures in its own routes and registers no handler for an exception with the server, where it would hold for the routes of every controller
- **HTTP API**: Endpoints at `/visualizer/api/*`, `/analyzer/api/*`, `/pipeline/api/*` — the `path` of a controller puts `api` under the area, not the other way round

## CLI (`src/main/java/org/evochora/cli/`)

- **Entry Point**: `CommandLineInterface.main()`. Before it, the start scripts run `JavaVersionGuard` (source set `launcher`, compiled for the oldest Java the compiler targets) on any Java other than the runtime a distribution brings, so that an older Java stops with a message naming the Java Evochora needs
- **Building the Commands**: `CommandLoader` builds each command through its `CommandDefinition`, whose nested `Settings` read the entry, and registers it
- **PicoCLI**: Use PicoCLI annotations for commands and options
- **Command Pattern**: Each command implements `Callable<Integer>` and returns the exit code of the call: 0 when it was carried out, 1 when it failed, 2 when it was called with arguments the command line does not accept
- **Faults in a Command's Settings**: `AbstractCommand` gives the settings class the owner `Command '<name>'`, and the fault is reported as the one line `Command '<name>': <what is wrong>`. Where a command builds the resource it uses, it puts before a failure where the name came from: `Command '<name>', setting 'storage': Resource 'x': …` or `--storage: Resource 'x': …`
- **Commands**: A command is an entry of `commands` in the configuration: `node`, `compile`, `inspect`, `video`, `cleanup`. The commands of `node` that only start a node with other settings, such as `run` and `show`, are entries of its setting `commands`, each with the `switches` it takes and the `overrides` it applies; `resume` and `fork` are classes
- **Help System**: Support `--help`, `help [command]` for all commands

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

The base path is `/pipeline/api`, the `path` of the controller `pipeline` in the settings of the HTTP process.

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
