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
- **Dependency Injection**: Node resolves process dependencies via topological sort and constructor injection
- **Constructor Signature**: Processes receive `(String processName, Map<String, Object> dependencies, Config settings)`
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
