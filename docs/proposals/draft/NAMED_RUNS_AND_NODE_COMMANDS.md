# Named Runs, Their Configuration and the Node Commands

**Status: DRAFT. The design is decided; it is built in the stages at the end.**

A run gets a name, and the configuration says which run a node works on, where that run comes from
and how far it goes. Starting a node with the same configuration twice continues the run the first
start began. The commands that start a node, their switches, the recording a run is written with
and the size of its environment become configuration. The configuration is ordered so that every part of
Evochora reads only its own block.

This proposal covers the piece "Run identity" of [Simulation Campaigns](../idea/SIMULATION_CAMPAIGNS.md)
and prepares its piece "Run end": it defines the tick at which a run is complete, and leaves the
ending of the node to that piece.

## Why

Three things do not fit together today.

A batch service starts an interrupted worker again with the command it started it with. Today that
command either creates a run (`node run`) or continues one (`node resume`), so the same command
cannot do both. A fork started again forks a second time.

A fork records far more than was asked for. Its end is rounded to a chunk of the run it was taken
from: with chunks of 100,000 ticks, `node fork --from 150000 --to 200000` records up to tick
299,999, at the density of the fork, where 50,000 ticks were meant. A pause set with `pauseTicks` stops in
the middle of a chunk, and since only whole chunks are written, the recording does not reach the
tick that was named.

What a command does is spread over code and configuration. `node fork` knows the tuning profiles,
`cleanup`, `compile`, `inspect` and the video rendering read the settings of other parts directly,
and the tuning profiles mix the recording of the engine with settings of other services.

## What a user sees

```
evochora node run                                   # a new run with a generated name
evochora node run --name trial-a --until 1000000    # creates trial-a and records ticks 0 to 999,999
evochora node run --name trial-a --until 1000000    # again: continues trial-a, or nothing is left to do
evochora node run --name trial-a --until 2000000    # goes on to tick 1,999,999
evochora node run --latest                          # continues the newest run
evochora node run --name dense-a --from-run trial-a --from-tick 1042500 --until 1045000 \
                  --recording full --pipeline no-analytics
evochora node show                                  # shows the recorded runs, simulates nothing
```

`node resume` and `node fork` no longer exist. Whether a run is created, continued or made from
another run follows from the switches.

## The run

### Coming into being and running

A run has two parts. It comes into being once, and that fixes what it is made of: its organisms,
programs, plugins, physics, seed, environment and recording. After that it runs, from wherever it stands
up to its target, and running can be repeated any number of times.

Continuing a run never changes its result. The run keeps what it was created with, whatever the
configuration says by then and on whichever machine it continues. The current configuration counts
for the target and for what does not change the trajectory, such as the number of threads.
Anything that would give another result is a new run.

Every way of making a run from another one is a kind of coming into being: recording a stretch
again, continuing under other settings, intervening in the state, starting from an evolved
organism ([#208](https://github.com/evochora/evochora/issues/208)). This proposal builds the first
of them and leaves room for the others.

### The four settings

| Setting | Empty means | Set means |
|---|---|---|
| `name` | a new run; the start of the node generates a name for it | this run: it is created if it does not exist and continued if it does |
| `until` | the run goes on until it is stopped | the run covers the ticks before this tick |
| `from-run` | the run starts from the organisms of the configuration | the run starts from the state of this run |
| `from-tick` | from the last state of `from-run` | from this tick of `from-run` |

`from-run` and `from-tick` are read only when a run is created. For a run that exists they are not
regarded, like everything else that was fixed when it was created. The line the engine logs at its
start names the run and the sampling interval it records with.

### The name

The id of a run keeps its form: the time of its start followed by a hyphen and a name. The time is
UTC, so that an id means the same moment on every machine and no hour occurs twice when the clocks
go back. The name is what the user gives, or a UUID that the start of the node generates and
enters as the name when none is given. The engine and the indexers therefore always have a name. It consists of lower-case letters, digits and hyphens,
so that the name of the run's database schema and of its topics can be turned back into the id.
A name that uses another character, or is longer than 40 characters, is rejected at the start
with the rule in the message. With that length a run id stays short enough to serve as an
identifier wherever a resource may want to use it, a database that cuts identifiers after 63
characters included; a generated UUID fits. A name is never changed to make it fit: two names that
differ would otherwise become one, and the second start would continue the run of the first.

A name occurs once in a storage. The storage assigns it: "enter this run id for this name unless
one is entered, and return the id that is entered" is one indivisible step of the storage
resource. Whoever takes that step first fixes the id, and every later caller receives it. Two
nodes that start with the same new name at the same moment therefore get the same run. With the
same configuration they also build the same run: where the configuration names no seed, the
engine derives it from the run id and no longer from the clock.

On a file system the step is the exclusive creation of the entry's file, which every file system
offers. The file exists a moment before its content does. A start that finds an entry empty waits
and reads again; an entry that is still empty after the time the storage's setting gives was left
by a start that died there, so it is removed and the name is entered anew, and the log says so.
Whoever wrote an entry reads it once more and takes the id it finds, so that a start that was
suspended at that moment continues the run of the one that entered the name meanwhile. An entry
that is gone at that read is entered again, for as long as the same setting gives.

The storage warns where it knows that something is wrong: another process enters the same name at
the same moment, or an entry was missing for a moment, the one the start wrote or one that
existed. An entry that is complete when a start first looks at it is not reported. A run that is
continued looks exactly like that, and whether another engine still works on it is what the lease
answers.

The storage is the place for this because it is the one resource that every setup shares and that
the engine reaches anyway, to read the state it continues from. A setup in which every worker has
a storage of its own stays possible: names are then unique per storage, and a run is continued
where its storage is.

What a start with a name does depends on what the storage holds for that name:

| The storage holds | The engine |
|---|---|
| nothing | has the name assigned and creates the run from the configuration |
| an id, no metadata | creates the run from the configuration under that id |
| an id and metadata, no chunk | starts the run from its beginning, from its metadata |
| an id, metadata and chunks | continues the run from the start of its last chunk |

The third row exists because the metadata of a run reach the storage seconds after its start and
its first chunk only when that chunk is complete. In between, other services already work with the
run: the schema is created and the indexers have read the metadata. A second attempt therefore
gives the same run, with the same seed and the same organisms, and that is possible only from the
metadata.

A generated name is entered in the storage like any other, so that the run can be continued by
it. An engine that is bound to no storage builds the id from the name and the time and asks
nobody; it cannot continue a run.

### Metadata that describe a run completely

The metadata of a run hold its configuration and its compiled programs. One thing is missing for a
run to be built from them alone: which compiled program belongs to which entry of the list of
organisms. That link is made when the programs are compiled and is not written down. It is added
to the metadata, and the engine learns to build the initial state of a run from metadata.

With that, the metadata of a run are enough to compute the run again, tick for tick.

The settings `name`, `until`, `from-run` and `from-tick` are not part of the configuration the
metadata carry. The name is in the id, the origin has a field in the metadata, and the target is no
property of the run, since it may differ with every start.

### The lease

Two engines could work on the same run at once, for example when a batch service starts a second
attempt while the first is still alive. Both would compute the same thing. The data would be
right, since the simulation is deterministic and the pipeline takes the same chunk twice, and the
computing time would be wasted.

A lease prevents this. Its key is the identifier of the storage together with the name of the
run. The engine takes the lease before it has the name entered, so that entering a name happens
under the lease as well, and gives it back when it ends. An engine that finds the lease taken does
not start and names the run. The engine asks whether it still holds the lease once the name is
entered and before it sends a chunk, and ends if it does not.

The lease is an addition to the storage and replaces none of its guarantees: the assignment of a
name is safe without it. An engine that is bound to no storage enters no name and shares its run
with nobody, so it takes no lease; a configuration that binds the lease and no storage does not
start.

The lease is a separate resource, bound by the engine through a port. Its interface for a
service has three operations: try to take the lease for a key, ask whether it is still held, give
it back. Taking answers at once. The interface promises:

- At most one holder has a lease. After a disturbance two may believe for a short time that they
  hold it, so a service relies on a lease only where such an overlap does no harm.
- The holder keeps the lease as long as it lives and does not give it back. Keeping it is the
  business of the resource.
- When the holder dies, the lease becomes free by itself. When, is a setting of the implementation.
- A holder can lose the lease, for example after a long outage. The second operation then answers
  no.

The interface names no duration, no renewal and no other holder. An implementation takes, renews
and gives back; the wrapper of a binding is general, renews at the interval the implementation
states and carries what the implementation needs for a held lease without looking into it, as the
wrapper of a database binding carries its connection.

The first implementation uses the Artemis broker: a small queue per key that admits one consumer.
Holding the lease is being that consumer, and the open connection keeps it. It runs in the process
of the node and over the network alike, and it uses the classes that already wait through an
outage of the broker. Which broker holds the leases is a setting of the resource. Implementations
on a file system, an object store or a database would keep an expiry time that renewing rewrites.

A use in which correctness depends on the lease needs a fencing token, a number that grows with
every grant and that the protected resource checks. It can be added to the interface later and is
not built here.

### The target

`until` is a boundary: the run covers the ticks before it, and the tick named is the first one
that no longer belongs to it. With `from-tick` it forms the interval `[from-tick, until[`.

The engine stops only at the end of a complete chunk that it has sent. It stops at the end of the
chunk that holds the tick before `until`. With chunks of 100,000 ticks, `until = 1000000` stops
after the tenth chunk and `until = 1050000` after the eleventh. The last recording of a run lies
one sampling interval before the end of its last chunk, as at every chunk boundary.

When a run has reached its target, the engine pauses. A start that finds the target reached
already pauses at once. Whoever wants to go on gives another target or none.

That the node ends when its run is complete, and everything behind the engine is processed, is the
piece "Run end" of Simulation Campaigns and not part of this proposal.

### A run made from another run

The engine restores the state at the first tick of the chunk of `from-run` that holds `from-tick`,
simulates from there without recording up to the first tick of its own chunk that holds
`from-tick`, and records from there on. Because the simulation is deterministic, it arrives in
exactly the state the source run had. A stretch in the middle of a chunk can therefore be recorded
again without recording the chunk from its start. Without `from-tick` the run starts at the last
state of the source run. The source run may lie in another storage than the new run: the engine
reads it through a separate port.

Its end is the target, as for every run. The rule that the chunks of a fork must divide those of
its source run goes: the run ends on its own chunk. `ForkOrigin.last_tick` goes with it.

What defines the trajectory comes from the source run: organisms, programs, plugins, physics, seed
and environment. The recording is chosen for the new run from the current configuration, since it does
not change the trajectory.

Later, a block `changes` beside the origin will state what is to differ from the source run, as a
part of the engine's configuration that is laid over the source run's. It may come from a file.
Interventions in the state, such as a knockout, get a place of their own. Neither is built here.

### The indexers

An indexer finds its run through the name: it asks the storage for the id of that name and waits
until there is one. The search for the first run that starts after the indexer goes. With it goes
the case that an indexer in a shared storage takes the run of another worker, and the run that
starts in the repeated hour of a clock change and is never found
([#220](https://github.com/evochora/evochora/issues/220)).

The start page of the node and the run switchers of the visualizer and the analyzer show the label
that the web server's API gives a run; they do not compute it themselves. For a run with a given name the label is the name; a name longer than the
label of today is shortened in the middle, so that its beginning and its end stay readable. For a
run with a generated name the label stays what it is today: the date and the time as the id
states them, which is UTC now, and the last characters of the UUID.

## Recording and environment

The tuning profiles go. What they held is split in three.

An **environment** is where a run takes place: its `shape` and its `topology`. The entries S, M, L, XL and XXL
give a shape each, and the heap each needs is stated beside them. An environment entry also holds
the values of a recording that depend on the size of the environment.

| Environment | Shape | Heap |
|---|---|---|
| S | 2048 × 1152 | 4 GB |
| M | 4096 × 2304 | 8 GB |
| L | 7680 × 4320 | 16 GB |
| XL | 15360 × 8640 | 32 GB |
| XXL | 20480 × 11520 | 64 GB |

All five have the same proportions, and every dimension is a multiple of 32, as the engine
requires. The engine and `compile` refer to the `shape` and the `topology` of the chosen
environment and to nothing else of its entry.

A **recording profile** is a named set of the values a run is recorded with: `sparse` for long
runs, `dense` to follow a population over a stretch, `full` for every tick. Where a value depends
on that size, the profile refers to the chosen environment. The three are made to fit
each other: the length of a chunk of the coarser profile is the stretch one records again with the
finer one. A new run records with `sparse` unless another profile is chosen.

| Profile | sampling-interval | accumulated-delta-interval | snapshot-interval | chunk-interval | Ticks per chunk | analysis-interval |
|---|---|---|---|---|---|---|
| `sparse`, S and M | 25,000 | 4 | 1 | 1 | 100,000 | 1 |
| `sparse`, L, XL and XXL | 100,000 | 1 | 1 | 1 | 100,000 | 1 |
| `dense` | 250 | 5 | 2 | 1 | 2,500 | 4 |
| `full`, S | 1 | 5 | 10 | 1 | 50 | 100 |
| `full`, M and L | 1 | 5 | 5 | 1 | 25 | 100 |
| `full`, XL and XXL | 1 | 5 | 2 | 1 | 10 | 100 |

`analysis-interval` says how many recorded ticks lie between two that the analytics plugins
analyze. It belongs to the recording profile because it counts recorded ticks: a sparse run
analyzes every recorded tick, and the denser profiles, which record short stretches slowly,
analyze as often as the profiles they replace did, every 1,000 and every 100 ticks. A run that
needs no analytics chooses the pipeline `no-analytics`.

These are the values the structure is filled with first. Whether every environment fits its heap
with every profile, how fast it records and how much it stores is examined once the structure is
built, and the values are adjusted then.

The settings of other services that stood in a tuning profile become plain defaults of those
services: `flushTimeoutMs` of the indexers, `maxBatchSize` and `batchTimeoutSeconds` of the
persistence service. `insertBatchSize` of the indexers refers to `insert-batch-size` of the chosen
recording, which every profile names. How often the analytics plugins analyze a
recorded tick is one setting, `shared.analytics.analysis-interval`, which takes the value of the
chosen recording and to which every plugin refers.

Every profile holds the same keys, and so does every environment entry. The configuration language
lays a block that is set for a setting over the block that is set for it below. A profile chosen
over another one therefore has to name every value, or a value of the other would remain. A test of
the shipped configuration checks the keys.

A run that is continued keeps its recording: the engine takes the intervals from the metadata of
the run, whatever profile the configuration names by then. `insertBatchSize` and
`analysis-interval` are settings of the indexers and follow the current configuration. The analytics
of a continued run may therefore be written at another density from there on; the recorded data
are not affected.

An entry of the plugin list has a part for each of its two readers: `settings` is what the plugin
reads, `card` is where its card stands in the analyzer, which the HTTP server reads, and
`metric-id` stands at the entry because both need it. Each reader checks its part and knows no key
of the other. A plugin that does not fix its analysis interval must be given one, and the name of
another metric a plugin builds on must be given as well; no such value stands in the code.

For a run made from another run, the values that depend on the size must fit the environment of the
source run, whatever environment the configuration names by then. The start of the node sees to
it: it reads the shape of the source run from its metadata, takes the smallest environment entry
of the current configuration that shape fits into, and sets it as the environment before the
configuration is resolved. The largest entry holds for every larger shape. The memory estimate,
which computes with the shape the run really has, warns where the heap does not suffice.

## The configuration

### Who reads what

Every part of Evochora reads only its own block. The blocks that are read:

| Block | Read by |
|---|---|
| `commandline` | the command line, which builds its commands from it and hands each command its settings |
| `logging` | the set-up of the logging |
| `node` | the node, which starts the processes of its startup sequence and hands each its settings |
| `pipeline` | the service manager, which hands each service and resource its settings |

The block `shared` holds what several of them refer to. No code reads it.

Two rules follow, and each is enforced by a test.

A reference in `reference.conf` points into `shared`, or it stays inside the service, resource,
process or command it stands in, or an entry is as a whole the copy of the entry beside it, as a
second indexer is the copy of the first. Nothing else is allowed, so that no service, resource,
process or command depends on the settings of another one. Three references hand a block as a whole
to the part that reads it, and the test names exactly these: `pipeline` to the pipeline process of
the node, the resources of the pipeline to a command that uses resources, in its setting
`resources`, and the block `node` to the command `node`, in its setting `node`.

No code reads outside the block it is given. `CommandLineInterface` loads the configuration and
keeps it to itself. A command receives its settings and nothing else; the command `node` hands the
block `node` it finds there to the node. Whoever holds a block cannot read beside or above it. The
test checks that nothing else loads the configuration.

### The structure

```
shared {
  project-directory
  data-directory

  run {
    name, latest, until, from-run, from-tick
    environment = ${shared.presets.environments.S} { topology = "TORUS" }
    recording   = ${shared.presets.recordings.sparse}
    pipeline    = ${shared.presets.pipelines.standard}
    processes   = [topic-broker, queue-broker, h2-console, h2-tcp-server, pipeline, http]
    excluded-resources = []
  }

  presets {
    environments { S, M, L, XL, XXL }
    recordings   { sparse, dense, full }
    pipelines    { standard, no-analytics, redundant, none }
  }

  storage
  database, broker { queue, topic }
  analytics { analysis-interval, plugins }
}

commandline {
  commands {
    node {
      class-name = ...
      settings {
        resources = ${pipeline.resources}
        node      = ${node}
        storage   = ${shared.storage}
        switches { name, latest, until, from-run, from-tick, recording, pipeline }
        commands { run, show }
        lookup   { name, latest, from-run, and the two settings its results are written to }
      }
    }
    compile { class-name = ..., settings { environment = ${shared.run.environment} } }
    inspect { class-name = ..., settings { resources = ${pipeline.resources}, storage = ${shared.storage} } }
    video   { class-name = ..., settings { resources = ${pipeline.resources}, storage = ${shared.storage} } }
    cleanup { class-name = ..., settings { resources = ${pipeline.resources}, storage = ${shared.storage}, data-directory, database } }
  }
  help-order = [node, compile, inspect, video, cleanup]
}

logging  { format, default-level, levels }

pipeline {
  startup   { auto-start, sequence = ${shared.run.pipeline}, excluded-resources = ${shared.run.excluded-resources} }
  resources { ... }
  services  { ... }
}

node {
  startup-sequence = ${shared.run.processes}
  processes { ... }
}
```

The database and the brokers stand in `shared` because several parts need them. The resources
stay where they are, under `pipeline.resources`: a command that works with a resource gets the
definitions of the resources as a whole, names the one it needs as a service does in its bindings,
and uses it through its interface, so that it works with another implementation of that resource
as well. `shared.storage` is the name of the storage resource that holds the runs. The bindings of
the services and the commands that read runs refer to it, so that the storage of a node is chosen
in one place. `pipeline` stays at the top level: it is the largest block, and every experiment
configuration uses its paths.

`config/evochora.conf` sets the project directory, the data directory and the environment under
`shared`, and below them the settings of the simulation engine as today, without the `compiler`
block, whose values are defaults of `reference.conf`. The comments that exist in both files are
kept; a comment changes only where it becomes wrong.

### Settings classes

A service, a resource or another part that gets a settings class has its keys in kebab-case, and
the class rejects a key it does not know. The check stands once in `ConfigReader`: a class names
the keys of its block, and every other key is reported by name. It holds for one level. A block
with freely chosen names, such as the flags of an organism or the overrides of a command, is read as
it stands and is not checked against a list.

A block of entries under freely chosen names, such as the services of the pipeline or the switches
of a command, is read through `ConfigReader` as well: it hands out each entry with its name and a
reader that knows the keys of an entry. Every part that has a settings class reads such a block
this way, the service manager and the command line included.

A setting is optional only where its absence has a meaning of its own, as a card without an upper
bound of its points has. A value that would otherwise stand in the code is no reason: it stands in
`reference.conf`, and the setting is required.

A key that begins with `x-` is the writer's: no code reads it, and the check lets it pass in every
block. It is the place for a value that several entries of one block refer to, such as the weights
the mutation plugins of the engine share. Docker Compose does the same with its extension fields.

A block that a settings class reads refers to single values in `shared` and does not inherit a
whole block from there: the block of a broker, for example, holds values for the broker process
and for the resources that connect to it, and each of the two would otherwise receive the keys of
the other.

A class does not read its block itself: it receives its settings as a checked object. That object
is a type named `Settings` inside the class that reads it, a base class and a class derived from
it alike. The `Settings` of a derived class hold its own settings and, as one part, those of its
base class; it starts its keys from the keys of its base class, lets the base class read its part
and hands that part on in its constructor. A level therefore knows only the level directly above
it. The constructor the service manager calls for every resource and service stays as it is and
only builds the `Settings`; behind it no class holds the unread block. The classes of a broker
share their settings, which therefore stand in a file beside them. The stages of this proposal
bring the storage, the queue and the topic to this form, and then every other settings class; the
services follow with the engine.

Settings classes are new for the simulation engine, the service manager, the base class of the
analytics plugins, the file system storage, the database, the topic kept in H2, the analytics
stores, the two trackers, the lease resource and the block `commandline`. The
six that exist adopt the check and kebab-case: those of the embedded broker, the Artemis queue,
the Artemis topic, the in-memory queue, the null queue and the memory monitor. The engine reads
all its settings before it compiles anything and has no default left in its code. The key that
names the class of an entry is `class-name` everywhere. A size is written with a unit, such as
`256MB` or `20MiB`, and its key names none. A time is written as a whole number with a unit, such as
`30s` or `500ms`, and its key names none; only `0` stands without a unit.

For the blocks it covers, this is a part of
[#228](https://github.com/evochora/evochora/issues/228).

## Architecture

### Storage

The storage keeps its layout to itself, and it learns the assignment of names and nothing about
leases.

- A storage holds its runs in a folder `runs`, one folder per run id, and beside it the names in a
  folder `names` and its identifier. Nothing outside the storage knows this layout. A method that
  concerns a run takes the run id: the lookups of batch files take it in place of the beginning of
  a key, and `writeMessage` with a key becomes `writeMetadata`, which reads the run id from the
  metadata as the write of a batch reads it from a chunk. A path that travels in a notification
  is handed back to the storage as it came.
- The folder `raw` in the folder of a run goes. It kept the batches apart from the files of the
  Parquet analytics store, which wrote into the same folder. That store moves to a directory of
  its own, so that the directory of a storage is the storage's alone.
- `IBatchStorageRead` gets one question: which run id is entered for a name. The indexers ask it
  through the binding they have, and the command `node` asks the storage it builds to look a run
  up before the node starts.
- A third interface, `IBatchStorageRun`, extends `IBatchStorageRead` by two operations: enter a
  run id for a name unless one is entered, and return the id that is entered; and name the
  identifier of the storage. A service gets it at a port that asks for it. It extends the read interface
  because whoever enters a name reads next what the storage holds for the id, and both then come
  from one storage.
- `AbstractBatchStorageResource` implements it and creates the wrapper for a port that asks for it. The
  wrapper is general and holds no state of a service, like the two wrappers that exist.
- The base class fixes where the entries lie, as it fixes the rest of the layout, and gets three
  abstract methods for the technology: write under a key unless the key exists, after which the
  key holds a complete content, the caller's or another's; remove one key; remove everything
  under a folder. A read of a key that does not exist says so, apart from a read that fails.
  `FileSystemStorageResource` implements the first by creating the file exclusively, and it is
  the one that waits for and removes an entry left without content, since only a file system has
  such an entry.
- Every name has an entry in the folder `names` that holds the run id. The folder of a run cannot
  serve for this: it is named after the run id, which begins with the start time, so two starts
  with the same name at different times would create two folders and both would succeed. The
  indivisible step has to aim at something that depends on the name alone.
- A storage has an identifier it keeps in itself: a random id, entered with the same step as a
  name when the storage is opened for writing, which the first binding that writes does. A
  storage that is only read gets none and stays as it was found. A copy of a storage carries the
  identifier of the original.
- A storage is created at most once, when it is opened, and only where its setting
  `create-if-missing` allows it. With `false` a location without an identifier holds no storage,
  and the start ends there. That is the setting for a location on a drive or a volume: where it
  is not mounted, an empty directory stands in its place, and a new storage in it would look like
  the real one.
- The folders `runs` and `names` are created when the storage is opened, and a write creates
  folders only below them. A write to a location that is lost while the node runs therefore fails
  by itself and leaves the place empty, and it succeeds again once the storage is back. Nothing
  is checked before the write: between a check and the write the location could still be lost.
- The storage removes a run itself: it offers `IRunCleanup`, as the analytics store does. It lists
  every run id it knows, one that has only the entry of its name included, and removes the folder
  of a run and the entry of its name, the entry only if it names that run. The command `cleanup`
  builds the storage its setting `storage` names and asks it, and no longer deletes folders beside
  it.
- `RunIds` holds the rule for a name, builds an id from a start time and a name, and reads the name
  of an id. Its two patterns that expect a UUID follow.

The engine has two storage ports. `runStorage`, today `resumeStorage`, asks for `IBatchStorageRun`
in place of `IBatchStorageRead`: through it the engine has the name of its run assigned and continues
the run. `sourceStorage` asks for `IBatchStorageRead`: through it the engine reads the run that
`from-run` names. The shipped configuration binds both to the same storage. Both are optional.
Without `runStorage` the engine starts a new run and builds its id itself, as the benchmark needs.
With `from-run` set and `sourceStorage` not bound it does not start and says so; it never reads
the source run through the other port. The trace recorder binds `sourceStorage` alone: it reads a
recorded run and stores nothing.

### Lease

- `datapipeline.api.resources.lease` holds the interface for services, `ILeaseResource`. Its three
  operations take the key: try to take the lease, ask whether it is still held, give it back. A
  service keeps nothing but its key, which for the engine is the identifier of its storage and
  the name of its run.
- `AbstractLeaseResource` extends `AbstractResource`, is contextual and closeable, and has one
  interface for a port, `ILeaseResource`. Its wrapper is `LeaseWrapper`. It creates the wrapper of a binding in a final method and closes the
  wrappers it created when it is closed. It demands four things of an implementation: take a lease
  and return a handle for it, renew the lease of a handle and say whether it is still held, give
  the lease of a handle back, and state the interval at which a lease is renewed.
- The wrapper is general. It holds the leases its service took, with the handle of each as an
  untyped object, renews them from a thread of its own, and gives them back when it is closed. It
  extends `AbstractResource`, so that a lost lease is recorded as an error of the binding.
- `ArtemisLeaseResource` with its `Settings` is the first implementation, in
  `datapipeline.resources.lease`. It uses the classes of `datapipeline.backends.artemis`. Its
  settings are `broker-url`, `username`, `password`, `renew-interval` and `holder-timeout`,
  the time after which the lease of a holder that died is free. The shipped configuration defines
  it as the resource `run-lease`.

The engine binds the lease through a port `runLease`, which is optional and needs the port
`runStorage` to be bound. A lease is
given back at three moments: by the engine when its run ends, which is the ordinary way; by the
service manager, which closes the wrapper when it replaces the instance of the engine on a
restart; and by the resource, which closes its wrappers when the node shuts down, as the
database, the topics and the queues do. Nobody closes a wrapper from outside when the engine is
stopped.

### Reading the configuration

- `ConfigReader` takes the keys a block may hold and reports every other key by name. Every
  settings class reads through it.
- `CommandLineInterface` loads the configuration, sets up the logging and reports errors. A
  class beside it builds the commands from the block `commandline` and takes nothing else, as the
  service manager takes `pipeline`. `Node` takes the block `node`.
- The service manager takes the block `pipeline`; the pipeline process no longer wraps it into a
  configuration of its own making.
- A start gives a complete node or none. When an entry of the resources or the services is faulty,
  a resource cannot be built, or a service of the startup sequence cannot start, the start ends at
  that first fault: the node stops what it has started, writes one line that names the fault, and
  the call ends with exit code 1. No entry is skipped. The warning of the memory estimate ends
  nothing. A pipeline that is to run in part is chosen as such, with a named pipeline. During
  operation nothing changes: a resource waits through a disturbance, a service that ends leaves
  the others running, and a service started through the API that cannot start is reported while
  the node goes on.
- An entry of a resource holds `class-name`, `settings` and, where the resource has something to set
  before its class is loaded, `init`; an entry of a service holds `class-name`, `settings` and
  `resources`. A block `settings` that sets nothing need not be written. One class reads the entry of a resource and builds the resource, for the service
  manager and for the commands alike. A command reads and builds only the resource it names.
- A service class names its ports, each with the interface it works with there, and whether a port
  has to be bound stands where the service asks for it. An entry of `resources` binds one port: it
  names the `resource` and holds, in `settings`, what applies to this one use, such as the consumer
  group of a service that reads from a topic. The resource builds the object that has the interface
  the port asks for, and that object reads the settings of its binding. A binding to a port the
  service does not have, a required port that is not bound and a resource that does not offer the
  interface each end the start of the service with one line that names the setting.
- An architecture test checks that only `CommandLineInterface` uses `ConfigLoader`. A test of the
  shipped configuration checks the rule for references.

### The processes of the node

- The node starts the processes its setting `startup-sequence` names, in that order, as the service
  manager starts the services of its sequence. A process that is defined and not named is not
  started.
- `require` is left for what one process hands to another, as the pipeline process hands the
  service manager to the HTTP server. Before the first process starts, the node checks that a
  required process stands in the sequence before the one that requires it, and names both where it
  does not.
- The requirement of the pipeline process on the brokers, which only fixed the order, goes, and the
  node no longer orders the processes itself.
- The setting `enabled` of the brokers and of the two H2 processes goes: whether a process runs is
  said in one place.
- The two H2 processes stand before the pipeline process in the shipped sequence: the database
  of the pipeline loads H2, and H2 reads where it listens when it is loaded.
- A start ends with one line where it waited, was skipped or came with a stack trace before: a
  port that cannot be opened, of the HTTP server, the H2 console or the H2 TCP server, with the
  reason the library gives; the data directory of an embedded broker that another node holds,
  after the time its setting `data-directory-lock-timeout` says; a fault in the settings of a
  process; a resource the HTTP server cannot bind.

### The resources a node builds

- The service manager builds every defined resource, except those `startup.excluded-resources`
  names. The empty list builds everything defined; a role names only what it leaves out.
- Every binding of every defined service names a defined resource. A service of the startup
  sequence that binds an excluded resource ends the start; one that is started later through the
  API is reported, and the node goes on.
- What a node holds for others is a process of the node, the brokers and the H2 TCP server; a
  resource is the way on which a service, the web server or a command reaches something. A node
  that hosts only brokers therefore starts the broker processes and builds no resource.

### Queue, topic and the order of the chunks

- The rules of an address on a broker belong to the resource that owns the address, and a broker
  holds none of its own beyond never giving a message up. What is part of a resource's contract
  stands in its code: a queue makes its sender wait when it is full, admits one consumer at a
  time and hands a message back without a delay. What tunes a resource is a setting of it: a
  topic sets after which time it delivers a message again and how much memory an address takes.
- The queue hands a message back without a delay because the order of the chunks depends on it.
  With a delay, the chunks after one that could not be written overtake it; a node that is
  stopped in that time loses them, since the next start empties the queue and a resumed run
  continues after the last chunk in the storage. A topic keeps its delay: an indexer needs no
  order, and a topic is never emptied.
- The persistence service waits after a batch it could not write, with a time that doubles up to
  a limit and starts anew after a batch that was written. Without the queue's delay it would
  otherwise try again at once and fill the log.

### Engine, indexers and metadata

- The engine reads its settings through its type `Settings`. The four
  settings of the run form a block `run` in the engine's settings, each referring to `shared.run`.
- `AbstractIndexer.discoverRunId` asks the storage with the name.
- `SimulationMetadata` gets the field `organism_program_ids`: the id of the program of every
  entry of the list of organisms, in the order of the list. `ForkOrigin.last_tick` is removed. A run is read with the build that wrote it.

## The command line

### How a command is built

The command line builds its commands from the configuration, as the service manager builds services
and the node its processes. An entry under `commandline.commands` names the class of a command and
its settings; the name of the entry is the name the command is called by. A jar in `plugins/` can
bring a command in the same way.

| Type | Package | What it is |
|---|---|---|
| `ICommand` | `cli.spi` | the contract of a command: carry it out and return the exit code. Its class has a public constructor that takes an `ICommandContext`, and describes its switches and its help with the annotations of PicoCLI |
| `ICommandContext` | `cli.spi` | what a command receives: the name of its entry, its settings, its settings once more with overrides laid over the configuration, and whether the console is read by people or by a machine |
| `AbstractCommand` | `cli.commands` | reads the settings with the settings class the command names, when the command is built, and gives the command its output for results and for errors |
| `AbstractCommandGroup` | `cli.commands` | a command that has only subcommands; called without one it answers with the help and exit code 2 |
| `AbstractSubcommand` | `cli.commands` | a part of a command that PicoCLI builds with it, such as `inspect storage`; it gets its command and the output, and reads no configuration |

Each command has a package under `cli.commands` with everything that belongs to it. Three rules
hold between the packages, each enforced by a test: `cli.spi` uses nothing else of `cli`; a command
uses `cli.spi` and `cli.commands`, and neither the start nor the package of another command; the
start names no class of a command.

The settings of every command are read when the command line starts, whichever command is called:
the keys, the values, and that a named resource exists. A fault is one line that names the command
and the setting, without a stack trace, and ends the call with exit code 1; this holds for
`--help` too, and `--version` alone answers without a configuration. A faulty entry of a resource
is such a fault and ends every call, because `cleanup` reads every entry; a resource that is
entered rightly and cannot be built or reached stops only the command that uses it. The exit codes
are the same for every command: 0 carried out, 1 failed, 2 called wrongly.

The help of a command that has a class stands in the class. `evochora --help` lists the commands
in the order of `commandline.help-order`; a command the list does not name follows the named ones
in alphabetical order.

The welcome message is the command `node`'s: its setting stands in that command's settings, and it
is shown only when the console is read by people.

A test builds what it tests itself: a settings class from a text, a command through its constructor
with a context of the test, the building of commands from a block `commandline` of the test. Only
the tests of the start load a file, which is theirs and replaces the shipped commands, and only the
tests whose subject is the shipped configuration read `reference.conf`.

### Commands and switches

A command names a role of the node: what it hosts. `run` hosts everything, `show` the web server
and what it needs to show the recorded runs. The switches describe the run. Both stand in the
settings of the command `node`.

A command is an entry with a `description`, the list of the `switches` it takes and a block
`overrides`: configuration that is laid over the rest, written as in a configuration file. A role
says three things there: which processes the node starts, in `shared.run.processes`, which
services the pipeline starts, in `shared.run.pipeline`, and which of the defined resources the
node does not build, in `shared.run.excluded-resources`. `show` starts no brokers and leaves out
the resources that connect to them. A command without `overrides` sets nothing.
The overrides of a command are resolved together with everything else of the call, so an override that
refers to the environment takes the environment the call chooses.

A switch is `--set` with a name and a help text: an entry with a `description` and `sets`, the
setting it sets. It is of one of three kinds. With nothing else, the value comes from the call and
is read as `--set` reads what stands behind its equals sign: a number, a boolean, a list, a
reference or a text. With
`value`, the switch takes no value and sets that one. With `choices`, a reference to a block of
named entries, the call names one of them, and that entry is laid over the setting as a line of a
configuration file would lay it. What works with `--set` works as a switch and the other way
round, and a test checks that.

Each command lists the switches it takes. A switch a command does not list, a name that
`choices` does not hold, and a value that is no value of a configuration file are rejected with a reference to the help and exit code 2. The help is
built from the same entries: `evochora node --help` lists the commands with their descriptions,
`evochora node <command> --help` the switches of that command with the names a switch chooses
from.

| Switch | Sets |
|---|---|
| `--name <name>` | the run |
| `--latest` | that the newest run is continued; it cannot be given together with a name |
| `--until <tick>` | the target |
| `--from-run <run>`, `--from-tick <tick>` | the origin |
| `--recording <profile>` | the recording profile |
| `--pipeline <name>` | which services run, such as `no-analytics` |

`--set key=value` belongs to `evochora`, before the command, and sets any value of the configuration for one
call. It ranks above everything else. The sources of the configuration rank in this order, the
strongest first: `--set`; what the start looks up; the switches; the overrides of the command; the
Java system properties; the configuration file; `reference.conf`.

The ordinary command sets nothing: what holds for a normal run are defaults of `reference.conf`,
which a configuration file can change. A command that sets something ranks above the file. Whoever
wants such a command to do something else changes its definition.

There is no default command. Commands for a hub and for a worker of a campaign are added when
those setups exist; a short explanation at the block says how a command is added.

### What the start looks up

After the call is laid over the configuration, the start fills in what nobody wrote and what has
to be fixed before a service starts: a generated name where none is given, the name of the newest
run for `--latest`, and the environment for a run made from another run. The last two it looks up
in the storage. The configuration is therefore resolved three times: as it stands, to know the
commands; with the call laid over it; and with what the start filled in.

The start reads only the block `lookup` of the command's settings and the setting `storage`, the
storage it looks in. The block refers to `name`, `latest` and `from-run` of the run, so the start
reads these settings wherever they were set: by a switch, by `--set` or in a file. That `--latest`
and a name exclude each other is a rule over these two settings. Two further entries say where the
results are written, in the form of a switch: one sets the name, the other sets the environment
and chooses it from the environment entries.

What the start fills in ranks below `--set`. The environment it enters for a run made from another
run selects the values of the recording that depend on the size. The shape and the topology of
such a run always come from the metadata of the source run.

### Logging

The logging is set up after the first load, from the configuration file, `--set` and the system
properties, so that every later fault of the call is reported in the format that is set. It is set
up again only when the command or a switch changed the block `logging`, right after the second
load and before the start looks anything up. Before the first load the start takes
`logging.format` from the Java system properties if it is given there, so that a node in a
container reports a configuration file it cannot load in its format too. The flag in
`LoggingConfigurator` that guards the levels for the whole process goes, together with `reset()`,
which only tests use.

## What goes

- `node resume`, `node fork` and their switches
- the engine's settings `resume` and `pauseTicks`, and `pipeline.runId`
- the indexers' search for a run by its start time, and local time in the run id
- the tuning profiles and `pipeline.tuning`
- the defaults of the recording in the code, and the fallback to a sampling interval of 1 where the
  metadata state none
- the rule that the chunks of a fork divide those of its source run, and `ForkOrigin.last_tick`
- the place in the service manager that reads the shape of the environment from the engine's settings
- the binding of a port as one text with a usage type and parameters, and the usage type itself
- the setting `enabled` of the broker processes and of the two H2 processes, the requirement of the
  pipeline process on the brokers, and the ordering of the processes by the node
- the default of `insertBatchSize` beside its reference to the recording
- the skipping of a resource or a service that cannot be built when the node starts, of a process
  the node cannot build, of the H2 TCP server whose port is taken, and of a resource the HTTP
  server cannot bind
- the wait without end for the data directory of an embedded broker that another node holds
- the part of `cleanup` that deletes the folders of runs beside the storage
- the folder `raw` in the folder of a run, the place of the Parquet analytics store in the
  directory of the storage, and `writeMessage` with a key

## Not part of this proposal

- That a node ends when its run is complete.
- Waiting through an outage of the storage, the database or the analytics store
  ([#241](https://github.com/evochora/evochora/issues/241)). The lease resource waits through an
  outage of its broker from the start; the assignment of a name behaves like the rest of the
  storage.
- The history of a run made from another run
  ([#245](https://github.com/evochora/evochora/issues/245)).
- Recording into the run a stretch was taken from
  ([#175](https://github.com/evochora/evochora/issues/175)). Where that is built, the chunks of
  the denser recording have to divide those of the run.
- Starting from a recording inside a chunk, which needs the state of the random numbers and of the
  plugins there and the set of all genomes
  ([#123](https://github.com/evochora/evochora/issues/123)).
- The logging of the tests, and what the demo shows. The configurations of the demo express what
  they express today in the new settings.
- Settings classes for the set-up of the logging and for the parts of `cleanup` that open the
  database and start a broker beside the resources.
- The database and the topics removing a run themselves, as the storage and the analytics store
  do ([#237](https://github.com/evochora/evochora/issues/237)).
- Separating, for the database and the brokers, where they are reached from how the embedded ones
  are set up. It belongs to the design of hub and worker.

## Stages

After each stage the system compiles, every test is green and a node starts. Each stage adapts the
configurations of the repository it touches.

1. The check for unknown keys in `ConfigReader`; the six existing settings classes adopt it and
   kebab-case.
2. The structure of the configuration: `shared`, `pipeline` as the part of the service manager
   with its settings class, the named pipelines, the two tests; the commands of the command line as
   entries of the configuration with their contract, their base classes and their packages; the
   environment under `shared.run`.
3. Recording profiles and environments in place of the tuning profiles; the defaults of the other
   services; the settings class of the analytics plugins.
4. In three parts.
   - 4a. The command line from the configuration: the commands `run` and `show` of `node` and their
     switches as entries, the overrides of a command, `--set`, the help, the logging, and
     `shared.storage`. The switches of this stage are `--recording` and `--pipeline`, whose
     settings exist. `resume` and `fork` stay the classes they are.
   - 4b. The entries of the service manager: resources and services read through `ConfigReader`,
     and a start that ends on a faulty entry or a resource that cannot be built. The commands that
     build a resource follow.
   - 4c. The processes of the node: the startup sequence, `require` for what is handed over, no
     `enabled`, the resources a node leaves out, and the starts that end with one line. `show`
     starts no brokers.
5. In three parts.
   - 5a. The storage keeps its layout to itself: the runs in a folder `runs` without `raw`, the
     methods that take a run id, and the Parquet analytics store in a directory of its own. The
     file system storage reads its settings through a settings class.
   - 5b. The assignment of names in the storage, the identifier of a storage, the name in the
     run id, and the storage removing a run itself.
   - 5c. The lease resource.

   Between 5b and 5c: the queue and the topic take over the rules of their addresses, and the
   persistence service waits after a batch it could not write; the block of an entry is renamed
   to `settings` and that of a command to `overrides`; the settings classes of the storage, the
   queue and the topic take the form described under "Settings classes", and then every other
   one.
6. Complete metadata: the link between organisms and programs, and the initial state built from
   metadata.
7. The run: the `Settings` of the engine and of every other service, the four settings, the seed
   derived from the run id, the two storage ports, the states of a name, the lease taken before
   the name is entered, the stop at a complete chunk, the indexers finding their run by its name,
   the switches of the run and what the start looks up. The commands `resume` and `fork` go.
8. Tools and documentation: the trace recorder, the benchmark scripts, the configurations of the
   demo, `docs/CLI_USAGE.md`, `docs/USER_GUIDE.md`, `README.md`, the rule files.
9. The examination of every environment with every recording profile, and the adjustment of the
   values. It also answers whether `analysis-interval` matters for `dense` and `full` at all: how
   much slower a recording gets with every recorded tick analyzed, and which share of the data
   written the analytics then are.

Stages 1 to 3 change no behaviour. Stage 4a adds switches, stage 4b ends a start that today
skips a faulty entry, and stage 4c changes what `node show` starts. Stage 5a changes where a
storage keeps its runs, so a storage written before it is not read. The renaming to `settings`
changes a key in every entry of a configuration file. Stage 7 changes how a run is created and
continued.

## Verification

- Stage 4a: every shipped switch sets what `--set` with the same setting and value sets, and a
  command's override that refers to the environment takes the environment the call chooses.
- Stage 6: a run built from the configuration and one built from the metadata of that run give
  the same first tick.
- Stage 7: a run interrupted at any point and started again with the same configuration records
  the same chunks as one that was not interrupted; the same for a run made from another run.
- The logging is compared before and after in every mode, with the same configuration: a start
  from the command line in each format, with the default level and with single levels; the node in
  its container; the tests; the start test of the CI; the commands that start no node; the lines
  written before the configuration is loaded. Only the time stamps may differ, and a level given
  with `--set` has to hold.
- Tests whose subject is the shipped configuration read `reference.conf`: every pipeline, every
  recording profile in every environment and every command gives a configuration that starts,
  every profile and every environment entry holds the same keys, and every reference obeys the
  rule above.
