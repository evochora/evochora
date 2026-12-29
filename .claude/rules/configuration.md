---
paths:
  - "src/main/java/**"
  - "src/test/java/**"
  - "src/main/resources/reference.conf"
---

# Configuration: Settings and Definitions

How a class comes by its configuration. `ConfigSettingsRulesTest` enforces the form of the classes
described here and is the authority for it; this file says which form belongs where.

## Who reads a block

- **A Block Has One Owner**: every block of the configuration belongs to exactly one class, and only that class reads it. A class reads its block once, when it is built, through a settings class; afterwards it works with the values and never with a `Config`
- **A Foreign Block Is Handed On**: a block that lies inside a class's block and belongs to someone else is held unread, as a `Config` taken with `ConfigReader.freeBlock`, and handed to its owner. The settings of an entry are the standard case: whoever reads the entry holds its `settings` block unread, and the class that is built from the entry reads it
- **A Block Inside the Block of Another Class**: where a class works with a helper that has a block of its own inside the class's block, the settings class of the enclosing block takes the reader of that block with `ConfigReader.block` and builds the helper's `Settings` with it; the helper is given its finished `Settings`. The reader then names a setting by its whole path, `setting 'network.enabled'`, and a message never carries more than the names of the objects around it. `ThermodynamicPolicyManager` builds the `Settings` of a `ThermodynamicPolicyDefinition` this way
- **The Top Level Belongs to No Class**: beside the blocks, the top level of the configuration holds the system properties of the JVM, and nothing checks its keys. `LoadedConfiguration` hands out one block of it at a time, by its name, to `CommandLineInterface`, which gives `commandline` to `CommandLoader` and `logging` to `LoggingConfigurator`. Every other class gets a block of the top level through a setting of its own block that refers to it, as the command `node` gets the block `node`
- **A Block Without Settings Has No Settings Class**: a class whose block holds no setting declares no `Settings`. It builds the reader with no keys, `ConfigReader.ofEntry(settings, new ConfigReader.Keys())`, so that any key in the block is rejected: `OpenApiController`, `PipelineController`
- **A Class Without a Block Reads Nothing**: a helper that works for another class and has no block of its own takes values as parameters. It gets a settings class only when a block is its own

## Which form of settings class

| The situation | The form | Examples |
|---|---|---|
| A block belongs to one class | A nested type `Settings` in that class, with the one constructor `Settings(ConfigReader)`. The class builds the reader of its block with `ConfigReader.ofEntry(settings, Settings.KEYS)` | `PersistenceService`, `FileSystemStorageResource`, `DeathsPlugin`, `UniversalThermodynamicPolicy` |
| Several classes of one component work with the values of one block | A class in a file of its own beside the component, named after it and ending in `Settings`, built by a static `fromConfig(Config)` | `EmbeddedBrokerSettings`, `NodeCommandSettings` |
| Classes derived from one base class share the keys the base class reads | The nested `Settings` of the base class. A derived class takes its keys over with `new ConfigReader.Keys(Base.Settings.KEYS)` and builds it with its own reader, `base = new Base.Settings(reader)` | `AbstractService.Settings`, `AbstractAnalyticsPlugin.Settings`, `AbstractQueueResource.Settings` |
| An entry names the class that is to be built from it, with `class-name` | A definition, see below | `ServiceDefinition`, `ControllerDefinition` |

- **A Nested Block Is a Nested Type**: a block inside the block of a settings class is read by a type nested in that settings class and named after the block, with keys of its own and the reader `ConfigReader.block` gives. `Runtime` and `Environment` in the settings of `SimulationEngine`, `Network` and `JournalRetention` in `EmbeddedBrokerSettings`
- **As Narrow as the Production Code Needs**: a nested `Settings`, its constructor and its fields are private. They are wider only where another class of the production code uses them: the `Settings` of a definition is public, because every class whose block holds such entries reads them through it; the `Settings` of a base class is visible to the classes derived from it; the `Settings` of a helper is visible to the settings class that builds it. A test is no reason for a visibility: it builds the class the way the program does
- **Keys**: a settings class declares each key it knows once, as `KEYS.add("the-key")`, and reads it by that constant. The reader rejects a key that is not among them

## Definitions

A **definition** is the one place that builds an object whose class the configuration names: a
resource, a service, a process, a controller, a command, an analytics plugin, a plugin of the
simulation, a thermodynamic policy, the label matching strategy. Its form is the same for every kind:

- **Where It Lies**: a final class `<Kind>Definition` in the `api` or `spi` package, beside the interface of what it builds
- **Its `Settings` Read the Entry**: `class-name`, taken with `ConfigReader.requiredClassName`; the block `settings`, held unread; a block of the entry that belongs to another class, held unread as well, as `resources` of a service, which `ServiceBindings` read; and whatever the building place has to know of the entry before the object exists, such as `require` of a process, `path` of a controller, `card` of an analytics plugin. The definition itself reads no configuration
- **Entries Under Names**: for a block of named entries the `Settings` offer `readAll(ConfigReader, String key)`, which returns the settings of every entry by its name. The class that owns the block calls it from its own settings class and makes a definition of each, `new <Kind>Definition(name, settings)`. Where the order of the entries matters, a list beside the block gives it, and the owner of the block reads that list: `help-order` beside `commands`, `page-order` beside `pages`. Where the list also selects the entries, as `plugin-order` beside `plugins` does, the owner reads it with `ConfigReader.requiredEntrySelection`
- **Building**: `build(...)` loads the class with `ClassName.load`, which checks that it is of the kind, and calls the one constructor the kind fixes, with the `settings` block of the entry among its arguments. The class that is built reads that block through its own nested `Settings`
- **Faults**: a class name that cannot be used is a fault of the setting. A class without the constructor is a defect of the class and an `IllegalStateException`. An `InvalidConfigurationException` from the constructor says that the object rejects its settings. How a definition reports that, and what it does with anything else the constructor throws, stands in its JavaDoc; `ServiceDefinition` passes everything on as a cause and leaves the judgement to `ServiceManager`
- **One Entry Instead of Many**: where the configuration holds exactly one entry of a kind, the definition offers a static `read(Config)` in place of `readAll`: `LabelMatchingStrategyDefinition`
- **Entries With Keys of Their Owner**: where an entry holds more keys than the definition knows, the owner of the block reads the entries itself, with keys that take over those of the definition's `Settings`, and builds those `Settings` with the reader of the entry: `ThermodynamicPolicyManager` and `ThermodynamicPolicyDefinition`

## What holds for every setting

- **Sizes**: a size is read with `ConfigReader.requiredBytes` and written with a unit, `256MB` or `20MiB`; its key names no unit. A number without a unit is a number of bytes
- **Times**: a time is read with `ConfigReader.requiredDuration` and written as a whole number with a unit, `30s` or `500ms`; its key names no unit. Only `0` stands without a unit. A class holds a time as a `long` of milliseconds and hands it on as such; where a value reaches something that works in whole seconds only, the class reads it with `TimeUnit.SECONDS`
- **Names**: keys are written in kebab-case. A key that begins with `x-` belongs to whoever writes the configuration and passes every check; it holds a value of theirs that other settings refer to
- **A Block of Settings May Be Absent**: the `settings` of an entry that sets nothing need not be written, and neither does `resources` of a service that binds nothing. Whoever reads the entry takes the block with `reader.optional(SETTINGS, reader::freeBlock)` and hands an empty one on. Every setting inside stays required: a class that needs one reports that setting as missing. The same holds for a block whose keys are freely chosen names, such as `logging.levels`: without the block there is no entry, and it is read with `reader.optionalEntryNames(KEY).orElse(List.of())`
- **No Default in the Code**: every setting is required and has its default and its explanation in `reference.conf`. A setting is optional only where its absence means something, and then it is read with `ConfigReader.optional`
- **Checked When Read**: a settings class checks the type and the range of every value where it reads it, so that a wrong value ends the start and not a run. A value is never corrected silently
- **A Settings Class Creates No Exception**: a value that breaks a rule of the class is reported through `ConfigReader.invalid`, which gives the message its form and its place
- **A Fault of the Configuration Has a Type of Its Own**: `ConfigReader` reports every fault as an `InvalidConfigurationException` with a complete message. Whoever reads settings through it and treats the fault as a known cause catches exactly this type, never `IllegalArgumentException`, which may as well come from a defect. Only `ServiceManager.isConfigurationError` recognises `IllegalArgumentException` and `ConfigException` as well, for what a service or a resource refuses without the reader, such as a JDBC URL that names `CACHE_SIZE`
- **A Class Name Is a Setting**: whoever reads an entry takes the name of a class with `ConfigReader.requiredClassName`, and the definition that builds the entry loads it with `ClassName.load`. A class that is not found or is of the wrong kind is a fault of the setting, `Resource 'x': setting 'class-name' names 'org.x.Storage', which is not found (<file>: <line>)`, and the message is complete. `ResourceDefinition`, `ProcessDefinition`, `ControllerDefinition` and `CommandDefinition` report it as the exception of their kind, so that it is told apart from what a constructor throws
