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

## Configuration

Every setting has its default and its explanation in `src/main/resources/reference.conf`.
`config/evochora.conf` is the template for an experiment and sets only what it changes. Where
Evochora looks for its configuration, how the project directory is found and how a configuration
file is built is described in [`docs/CLI_USAGE.md`](docs/CLI_USAGE.md#3-configuration). The full
order of the sources, system properties among them, and how an environment variable reaches the
configuration stand in the JavaDoc of `ConfigLoader`.

## Agent Guidelines

The project's [AI Policy](AI_POLICY.md) binds the people who work with agents; the following rules make an agent's work comply with it:

- **Act only on instruction.** An agent does what a person has asked for in this session and nothing beyond it; it opens no issue or pull request, posts no comment and makes no change that was not asked for. A decision about a contribution or a review is made by a person; the agent prepares it and does not take it.
- **Disclose the work.** Everything an agent writes as a contribution, a commit, a pull request, an issue, a comment, ends with the trailer line `Assisted-by: <agent>:<model>`, for example `Assisted-by: Claude:claude-opus-5-5`. An agent never names itself in a `Co-Authored-By` line: an author is a person. A research output an agent helps to produce carries the disclosure the policy requires of it.
- **Leave the work explainable.** An agent writes so that the person who contributes the work can read, understand and explain it.

There is a central document for AI agent guidelines that defines architectural principles and review standards. All agents, automated workflows, and human developers should adhere to these rules.

- **Single Source of Truth:** [`.agents/architecture-guidelines.md`](.agents/architecture-guidelines.md)

### General Principles
- **Avoid without explicit request**: Core configuration changes, architectural modifications, breaking changes
- **Code quality**: Prefer minimal diffs, write comprehensive tests, maintain existing code style. There is no "cosmetic" or "low" finding: a flaw found is a flaw fixed. After a change, every consequence is checked against the code by an explicit checklist — each mirrored definition (Java enum, JS constants, proto schema, DTO) by name
- **Communication**: Explain reasoning for changes, ask when uncertain about architectural decisions
- **No Fallbacks**: Never hide problematic states or errors with fallback behavior — always fail early! A second behavior the system falls back to is a heuristic that hides what went wrong
- **Verify before claiming**: read the code before answering about its behaviour; re-check remembered facts and subagent results against the code; a claim about dependency direction, dead code or consumers is backed by a grep, never by the diff alone; a claim about the code names where it stands — file and line, or the method that shows it — unasked
- **Verify the goal**: a change is done when the stated goal is demonstrably achieved in the code paths, not when the build is green
- **Complete the check first**: a finding, analysis or recommendation is presented with its check complete — never with "still to verify" attached
- **Observation before interpretation**: state what the data shows, then what it might mean, then what would falsify that reading; a correlation is reported as a correlation, with the reverse direction and confounders considered before naming a cause
- **Scientific claims**: a statement about the simulation's behaviour is either verified or marked as an assumption; scientific terms only where their meaning and applicability are understood
- **Persisted runs bind nothing**: compatibility with persisted runs is never a criterion; opcode ids, encodings and formats change freely, and a run is read with the build that wrote it
- **Performance**: a performance change never trades away understandability or flexibility; no stopgaps — solve it centrally or discuss it first

### Decisions

- **A clean way or no way.** When no option can be implemented cleanly within the existing
  architecture, the idea is dropped or parked as an idea (see `docs/proposals/README.md`), not built in a
  reduced form. Half of a feature is worse than none, because it fixes the design before the
  design is understood. A flaw does not become clean by moving to another layer, and a flaw
  the proposer names is the objection, not a footnote.
- **Decisions are recorded, not implied.** A decision with scope becomes a proposal
  (see `docs/proposals/README.md`); a small decision made along
  the way is stated in the commit message. Code never carries a decision that nothing recorded.

# Architectural Principles

## Package Dependencies (all of `src/main/java/org/evochora/`)

Which top-level package may reference which other top-level package:

```text
cli          →  node, datapipeline, compiler, runtime
node         →  datapipeline, runtime
datapipeline →  compiler, runtime
compiler     →  runtime
runtime      →  (nothing but util)
util         →  (nothing)
```

- **Authority**: `PackageDependencyRulesTest` enforces this graph and is the single source of truth. The graph is repeated here for orientation only — when the two disagree, the test is right.
- **Every package may use `util`**: it holds the helpers that belong to no part of Evochora, such as walking the causes of an exception, and depends on nothing. A helper that knows about runs, organisms, the pipeline or the node belongs to that part instead.
- **`runtime` depends on nothing but `util`**: every part around the simulation core can be replaced without touching it.
- **`compiler → runtime` is intended**: the instruction set is what the compiler targets. The compiler sees it through `IInstructionSet`; only the adapter in `compiler.isa` reads the runtime's declarations, and `EnvironmentProperties`, the world a program is laid out for, is the one other runtime type the compiler takes.
- **Process wrappers belong to `node`, domain logic to `datapipeline`**: node owns process lifecycles, not what runs inside them. An adapter joining the two lives on node's side, which is the permitted direction.
- **Adding an edge**: a new dependency the graph does not permit fails the test, which names the classes involved. Withdraw the import, or change the rule and let the change be reviewed. Editing the rule is legitimate — doing it by reflex is what destroys its value.
- **Inside `datapipeline`**, the same test keeps a service apart from the resource it uses: `datapipeline.api` references neither `datapipeline.resources` nor `datapipeline.services`; a resource references no service; a service and the HTTP process of the node reference no class under `datapipeline.resources`, only the interfaces under `datapipeline.api`. A resource that stores what analytics plugins compute takes the description of a table as data and references no plugin.
- **`datapipeline.backends`** holds what the implementations of one technology share across kinds of resources, one package per technology: `backends.h2` for the database and the topic kept in H2, `backends.artemis` for the queue and the topic on an Artemis broker. A backend uses only the classes directly in `datapipeline.resources`, such as `Disturbance`, and `util`; it uses no concrete resource, no service, nothing of `datapipeline.api` and no other backend. Only the concrete resources under `datapipeline.resources` use a backend, and the node process that runs a backend's server, which is `node.processes.broker` for Artemis.

## Rules for Parts of the Code

The rules that hold for one part of the code stand in a file each under `.claude/rules/`. Claude
Code loads such a file when it reads or changes a file of that part; any other agent reads it
before it works there.

- `.claude/rules/compiler.md` – the compiler under `org.evochora.compiler` and how it is invoked
- `.claude/rules/runtime.md` – the runtime under `org.evochora.runtime`
- `.claude/rules/datapipeline.md` – services, resources, error handling and metrics under `org.evochora.datapipeline`
- `.claude/rules/node-cli.md` – processes, the HTTP API and the commands under `org.evochora.node` and `org.evochora.cli`
- `.claude/rules/configuration.md` – how a class reads its configuration: settings classes and definitions
- `.claude/rules/testing.md` – tests, log assertions, coverage and benchmarks
- `.claude/rules/logging.md` – log levels, format and stack traces
- `.claude/rules/javadoc.md` – JavaDoc of classes and methods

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

## Source Code Comments

- Comments in the source code must never be a reaction to a previous conversation
- All comments need to be understandable without the context of previous conversations
- Never comment what changed, but only explain the current code
- A comment states no number, size or measure that the code or the configuration holds, unless it
  is part of a contract, such as the extent a module's header declares: such a figure goes stale
  with the next change of the code, and nothing reports it

## Documentation

**References to proposals:**
- No document outside `docs/proposals/`, no skill and no comment refers to a proposal: a proposal moves with its status, and a reference to it goes stale

**Flagship documents:**
- `README.md` and `docs/SCIENTIFIC_OVERVIEW.md` are the project's public face. Edits derive from the document's structure and purpose, never from "a place where it fits"; links point to durable targets only; index entries are timeless; claims stay scientifically restrained

## CI & PR Expectations

- CI: GitHub Actions that run `./gradlew check` on Ubuntu, Windows and macOS (includes the PMD gate), and start each platform distribution on its platform with `tools/ci/start_test.py`: every relative link in the archive's documents must lead to a file the archive holds and, where it names a place in a document, to a heading or an anchor there, and the standard configuration, with a plugin added that the start test builds against the archive's `lib/` and puts into its `plugins/`, must run until every indexer has processed ticks and the plugin has run, and shut down, with no WARN or ERROR logged and no JVM warning. Archives and image are published only when all of that passes.
- PR must include: a summary of what changed and why, the verification that was performed, green CI.
- Branch naming: short and purpose-describing, e.g. `feature/<topic>`.
- Whether a change goes through a PR or is pushed directly is the maintainer's call.
- Merging happens only after the maintainer's approval.
