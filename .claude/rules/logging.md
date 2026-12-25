---
paths:
  - "src/main/java/**"
---

# Logging Guidelines

**Framework:**
- Use SLF4J + Logback: `LoggerFactory.getLogger(this.getClass())`
- Code that runs inside the node (`node`, `datapipeline`, `runtime`, `compiler`) NEVER writes to `System.out` or `System.err`: a running node's console is watched by nobody, and only its log is read. `ConsoleOutputRulesTest` enforces this
- The console belongs to the command line interface in `cli`, before a node runs or instead of one: the commands that run once for a user (`compile`, `inspect`, `video`, `cleanup`, help and version) write their results, progress and errors there, and the node commands `node resume` and `node fork` an error in their arguments or checkpoint before the node starts; so do the launcher's Java check, which runs before logging exists, and the welcome banner, not shown with `JSON` logging

**Log Levels:**

`INFO` is for the person who started the node. It says what that person has to know and nothing else:
- where Evochora works and what it runs: the project directory and the configuration file, the run the simulation engine started, resumed or forked, the memory estimate
- how to reach the node: the address of the web interface and of the database
- that the node is up, that it is shutting down and that it has stopped
- an event that person caused or that concerns the run: services paused, resumed or restarted through the API (one line for the action, not one per service), an automatic pause, a limit that was reached, messages of an earlier run that were discarded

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
- A fault that ends the building or the start of an entry of the configuration — a resource, a service, a process, a controller, a command — is one line: `<Kind> '<name>': <part>: <what is wrong> (<file>: <line>)`, the part and the place only where there are any. The place that builds the entry writes the kind and the name, the class of the entry only the rest: in its constructor a class does not name itself. No piece describes an inner step, such as `cannot be built`. The interface a class named in the configuration has to implement is the one case in which such a line names a class of Evochora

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
