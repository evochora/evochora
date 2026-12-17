# Simulation Campaigns

**Status: IDEA. The setup is chosen; nothing of it is built, and its pieces are not specified.**

A campaign runs many simulations at once, each from its own configuration, and collects all of
them in one place where the visualizer and the analyzer show every run of the campaign. The most
common case is a set of replicates: one configuration, run several times with different seeds, so
that a finding can be told apart from chance. A campaign is more general than that: the runs may
differ in any part of their configuration, such as the ancestor they start from, the world, the
mutation rates or the sampling, and a different seed is only one such difference.

The setup is built for a cloud first, with interruptible ("spot", "preemptible") machines for
the simulations. A compute cluster is to need small changes at most. During development the setup
runs on a single machine.

## The setup

```
                 ┌──────────────────────────── Hub (permanent) ──────────────────────────┐
                 │  database (index of all runs)                                         │
                 │  storage (raw data of all runs)                                       │
                 │  analytics store (metrics of all runs)                                │
                 │  topic broker (batch and metadata notifications)                      │
                 │  web server: visualizer and analyzer over every run of the campaign   │
                 └───────────────────────────────▲───────────────────────────────────────┘
                                                 │ writes
   ┌──────────── Worker (interruptible) ─────────┴────── one per run ────────────────────┐
   │  simulation engine → persistence service, metadata persistence service              │
   │  metadata indexer, organism indexer, environment indexer, analytics indexer         │
   │  queue broker stays local                                                           │
   └─────────────────────────────────────────────────────────────────────────────────────┘
```

**Workers** run the whole pipeline for exactly one run, unchanged: the engine, both persistence
services and the whole indexer family. Nothing a worker produces stays on it. Everything goes to
the hub: the raw data to the storage, the index to the database, the metrics to the analytics
store, the notifications to the topic broker. The queue between engine and persistence service
stays in the worker's local broker; what is lost with it is simulated again on resume.

A fork is a run like any other: it gets a worker of its own and writes to the hub as every run
does.

**The hub** is everything that is central and outlasts the workers: the database, the storage, the
analytics store, the topic broker and the web server that shows every run of the campaign
(`node show`). It need not be one machine or one process, as long as every worker reaches it.

The visualizer and the analyzer read the database through `IDatabaseReaderProvider` and the
analytics store through `IAnalyticsDataReader`. The raw data is read only by `node resume`,
`node fork` and video rendering, not by `node show`; where it lies does not affect viewing.

**The storage is an S3 resource.** Whether it points to an S3 service of the hub or to a cloud
object store is a line of configuration. Google Cloud Storage and OCI Object Storage offer
S3-compatible APIs, so the same resource serves every provider.

**Workers are laid out for interruptible machines from the start.** A cloud may take such a
machine back at any time. For a node that is one case: a signal, a short time to stop in order,
and a later start on another machine that continues the run. The time limit of a job on a cluster
is the same case.

## Starting a campaign

Every user starts the workers with the batch service of the platform they use. A batch service
takes jobs, starts a machine and a container for each of them, records how the container ended,
and starts a job again whose machine was taken away. AWS Batch, Google Cloud Batch and Kubernetes
Jobs are such services, and on a cluster the scheduler is one. Evochora drives no batch service
and ships no tool that does.

A batch service starts a job again with the command it started it with, and it tells a finished
job from an interrupted one by the way the container ended. A worker therefore has to end by
itself when its run is complete, and a worker that is started again has to continue the run it
began.

## Configuration of the runs

Every worker gets the same image, and with it the same code and every ancestor under `assembly/`.
A run differs from the others only in its configuration file: which ancestor it starts from,
which seed, which world, which parameters. A campaign is a base configuration and one small file
per run that includes the base and states only what differs, the way the configurations of the
demo system include `evochora.conf`.

The part of the configuration that connects a run to the hub is not the run's to choose: the
storage, database, analytics store and broker resources, `pipeline.autoStart`, and the tick at
which the run ends. Whoever starts the workers sets these as Java system properties, which lie
above every configuration file, so that a run file cannot send a run past the hub.

Telling the runs apart afterwards needs no bookkeeping of its own: every run records its resolved
configuration in its metadata (`resolvedConfigJson`).

Runs with different configurations need different resources: the world size, `parallelism` and
the sampling interval decide CPU, heap and write rate. The job a user hands to the batch service
asks for them per run.

## Interruptions

A cloud announces the interruption of a spot machine before it takes it back. The worker's node
then shuts down in order, which takes seconds:

- A service is not interrupted while it is in `ShutdownPhase.PROCESSING`. For the persistence
  service, writing a batch, sending its notification and committing lie in that phase, so a batch
  that was started is always announced.
- The environment, organism and analytics indexers make a final commit on stop.
- An indexer does not work off its backlog on stop. What it has not read yet stays in the topic,
  which is why the topic broker lives on the hub and not on the worker.

The batch service starts the interrupted worker again on a new machine. The engine continues from
the last batch in storage; the indexers subscribe to the same run on the hub's broker and receive
the notifications that were still open.

Where a platform does not stop the node itself before it takes the machine back, one idea is a
small, provider-specific piece in the worker that reads the interruption notice from the instance
metadata and sends SIGTERM to the node.

## The pieces

1. **Run end.** A node ends by itself when its run is complete and everything behind the engine
   is processed, and its exit code says so, so that a finished container means a finished run.
   Today `pauseTicks` only pauses the engine and the node keeps running. Open.
2. **Run identity.** The indexers of a worker work on the run of their own engine, and a worker
   that is started again continues the run it began. Today an indexer without a configured run
   takes the earliest run in the storage that started after it, which in a shared storage can be
   the run of another worker, and `node resume` without `--run` takes the newest run in the
   storage. Open.
3. **A database for many workers.** All workers write into one database: either a Postgres
   implementation of the database interfaces, or the existing H2 implementation reached over TCP
   and served by a node that starts only the H2 server. The second needs three changes: a remote
   client must not send `SHUTDOWN` on close, since over TCP that shuts the database down for
   every other worker and for `node show`; the address of the database must not be treated as a
   local path when the connection pool opens; and the environment chunk files that
   `RowPerChunkStrategy` writes to a local directory must land on the hub.
4. **An analytics store for many workers.** All workers write into one analytics store. Planned
   is DuckDB's remote protocol Quack: a process of the hub serves the database, and the resource
   of a worker connects to it.
5. **Storage on S3.** An S3 implementation of the storage resource, with a configurable endpoint.
   On one machine a shared directory serves in its place.
6. **Topic broker and web server of the hub.** A worker has to reach the hub's topic broker over
   the network. The embedded broker can serve as that broker: with `network` enabled in
   `pipeline.broker.topic` it accepts connections from other machines and keeps Evochora's
   settings, and a topic resource has its broker replay the retained notifications over the
   connection. Left to do is the hub's node itself, which starts the broker and the web server and
   none of the pipeline.
7. **Interruptions.** Nothing is lost when a machine disappears, and a resource waits through an
   outage of the hub. Orderly shutdown and `node resume` exist. Open are a batch that was written
   and not announced when its machine disappeared
   ([#184](https://github.com/evochora/evochora/issues/184)), and storage, database and analytics
   store, which do not wait through an outage yet
   ([#241](https://github.com/evochora/evochora/issues/241)).
8. **Start by a batch service.** Needs pieces 1 and 2 and nothing else of Evochora.
9. **Cluster.** A place for the services of the hub, and the number of files a campaign writes,
   which the file systems of clusters limit. `node resume` is needed there only for a run that
   outlasts the time limit of its job, or whose job is displaced.

## The stages

Each stage ends in something that runs.

1. **Hub and workers on one machine**, in containers, with a shared directory in place of S3, for
   example as a Docker Compose file with the hub and several workers sharing a volume. Needs
   pieces 1, 2, 3, 4 and 6.
2. **Workers on interruptible machines of a cloud.** Adds pieces 5, 7 and 8.
3. **The same on a cluster.** Adds piece 9.

## What a measurement indicated

One measurement on one machine, a laptop with eight cores, with one run per recording and no
repeat. It gives orders of magnitude and no more.

A node with the whole pipeline simulated an environment of 4096 × 2304 cells with about 400
organisms, built from `main` in December 2026. A run recorded every 25,000th tick, four
recordings to a chunk. A fork of one chunk of that run recorded every tick, 25 ticks to a chunk.
The fork was stopped after ten minutes with a fifth of the chunk done, and it ran on a heap
smaller than an environment of that size is meant for.

Share of the node's CPU time:

| Part | Run | Fork |
|---|---|---|
| simulation engine | 91 % | 16 % |
| persistence service, indexers, broker, database | 3 % | 49 % |
| garbage collection and JIT compiler | 6 % | 34 % |

Data for one chunk of the run, 100,000 ticks. The column of the fork is projected from the fifth
that was recorded:

| Station | Run | The same chunk as a fork |
|---|---|---|
| queue, unpacked | 21.5 MB | 79 GB |
| storage | 8.8 MB in one file | 15.6 GB in 4,000 files |
| database | 13.5 MB | 73.5 GB |
| analytics store | 0.16 MB | 0.02 GB |

What it indicates:

- In a run, everything behind the engine is a small share of the work. A worker that runs the
  whole pipeline gives little of its machine to anything but the simulation.
- In a fork, the work behind the engine is about three times the engine's own. A fork needs a
  strong worker.
- A worker moves more data to and from the hub than its run takes in the storage: every batch is
  read back from the storage once per indexer, and the index is larger than the raw data.

## Open choices

- **Database:** Postgres implementation, or H2 over TCP until it reaches its limits. Runs indexed
  into H2 stay there: the indexers receive batches only through the topic, which keeps them only
  for its journal retention period, so they cannot be indexed again into Postgres later.
- **The copy of the environment:** the environment indexer stores every chunk a second time, as a
  file in a local directory of the database, so that showing a run needs no storage. In this
  setup the copy needs another place: the object store, the database, or none, with the index
  pointing into the storage and the web server reading the storage.
- **Raw data:** on an S3 service of the hub, or in a cloud object store.
- **Run identity:** how the services of a worker, and a worker that is started again, know their
  run.
- **The services of the hub on a cluster:** on a platform or a server beside the cluster, or as a
  job of their own.

## Ideas kept for later

These belong neither to the setup nor to its pieces. They stand here so that they are not lost.

- **A campaign tool of Evochora's own.** It would take the base configuration and the run files,
  start one worker per run, set the hub-facing configuration, keep the mapping from run to
  `runId`, and decide on every start between `node run` and `node resume --run <id>`. It would
  need one small adapter per provider that starts machines with a cloud-init script and the
  container on them.
- **Kubernetes as the batch service.** An indexed job per campaign, the hub as a stateful
  workload, and a per-provider overlay for the cluster, the storage class and the labels of the
  spot node pools. Locally the same manifests run in kind or k3d.

## Pitfalls

- **Interruption without notice.** Clouds issue interruption notices on a best-effort basis, and
  under Kubernetes a pod on a spot node may be killed without a signal, notably when several
  nodes are reclaimed at once. A batch that was written but not yet announced is then taken as
  the checkpoint on resume, which continues behind it, so it is never indexed. Remedy: resume
  sends the notification for the last batch again; the indexers write with `MERGE`, so a repeated
  batch does no harm.
- **Notice periods differ by provider.** AWS announces two minutes ahead. A Google Cloud spot VM
  gets no dedicated notice by default; it can be set to 120 seconds when the VM is created, and
  after the notice the soft-off shutdown period is up to 30 seconds. OCI announces through instance
  metadata. The container runtime has to give the node enough time on stop.
- **The hub is a single point.** While a campaign runs, the workers can deliver nothing without
  it. Its disk is the campaign's data and needs snapshots.
- **One zone.** Workers and hub belong in the same availability zone: traffic between zones is
  charged, and the hub receives every write of the campaign. Binding the workers to one zone
  narrows the spot capacity they can draw on.
- **Write load on the hub.** The write rate of a run follows from its sampling interval and stays
  small for ordinary runs. Forks that record a stretch densely are the case in which the hub's
  disk and network become the limit.
