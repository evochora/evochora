---
paths:
  - "src/test/**"
  - "src/testFixtures/**"
  - "src/jmh/**"
---

# Testing Guidelines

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
- `MinimalVisibilityRulesTest` enforces this for every class: a type or a member that no other class of the production code uses is private, and what no other package uses is not public. A place that fails it is narrowed. Nobody adds a line to `known-visibility-violations.txt`, the places that broke the rule when it was introduced; a test run only takes lines out of it, and the changed file is committed with the change. An entry of `intended-visibility-exceptions.txt`, a place that stays visible for tests, is added only on the maintainer's decision

**Assertions & Timing:**
- Use Awaitility for async conditions: `await().atMost(...).until(...)`
- No `Thread.sleep()` in tests; wait with Awaitility

**Test Data:**
- A test brings everything it runs on: its configuration and its programs. It never reads `config/evochora.conf` or a program under `assembly/`, so that a change to what the project ships does not turn it red
- Assembly code: inline in the test. A program too large for that, or one that imports others, lies under `src/test/resources` beside the test's package; a copy of a shipped program says in its header that it is deliberately not kept in step with the original
- Protobuf messages: construct inline using builders
- Instruction set: Call `Instruction.init()` before compiler/runtime tests

**Log Assertions (LogWatchExtension):**
- LogWatchExtension fails a test automatically on any WARN/ERROR log
- DEBUG/INFO logs: allowed by default (can optionally assert with `@ExpectLog`)
- WARN/ERROR logs: MUST use `@ExpectLog(level=WARN/ERROR, messagePattern="...")` if explicitly provoked
- **NEVER use `@AllowLog(level=WARN/ERROR)` without patterns** - this defeats the purpose of LogWatchExtension
- Only use `@ExpectLog` for logs you explicitly provoked in the test
- The level of `@ExpectLog` and `@AllowLog` means that level only: an ERROR neither meets an expectation of a WARN nor is allowed by an allowance for one
- A test that fails carries its log in the test report: `LogWatchExtension` keeps what the test logged, from DEBUG on for Evochora's own loggers, and attaches it to the failure. A green test leaves no log behind
- A test writes nothing to `System.out` or `System.err`. A command under test is given an output of the test, which the test can read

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
