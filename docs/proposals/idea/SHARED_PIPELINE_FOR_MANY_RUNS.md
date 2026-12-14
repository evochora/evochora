# A Shared Pipeline for Many Runs

**Status: IDEA — not decided.**

Today a pipeline belongs to one run. A node starts a simulation engine together with the
persistence services and the indexers that process its data, and when the run is over all of them
stop. This idea is the opposite arrangement: the brokers, the persistence services and the
indexers run all the time and take the data of whatever simulation comes. A campaign of many
simulations then needs nothing but containers with simulation engines.

It goes further than [Simulation Campaigns](SIMULATION_CAMPAIGNS.md), which gives every run a
worker with the whole pipeline because that can be reached with the pipeline as it is.

## What it would look like

- The brokers run permanently on a node of their own.
- Every new simulation creates a new run. A simulation that is resumed writes into the run it
  began.
- Runs take place one after another or at the same time.
- The persistence services and the indexers serve several runs. How many of them run is decided
  by the load, not by the number of runs.

## How the resources relate to a run today

| Resource | Relation to a run |
|---|---|
| Storage | One storage for all runs. Every run has a folder named after its run id, and a chunk carries the run id it is filed under. |
| Database | One database for all runs, with a schema per run. A service sets the schema once, for the run it works on. |
| Topic | One topic per run. Its name in the broker carries the run id, and a topic resource is bound to one run for its lifetime. |
| Queue | One queue, with a fixed name and no notion of a run. It is emptied whenever a node that uses it starts. |
| Analytics store | One store for all runs, with the run id as part of what it stores. |

The queue is the odd one out: it is the only resource that can hold one run at a time.

## Two ways to carry several runs

**One queue and one topic for all runs.** A chunk and a notification carry their run id, and
whoever takes one acts on it for that run. The queue and the simulation engine stay as they are,
and nothing has to be discovered. Backpressure arises in one place: when the running persistence
services cannot work the queue off fast enough, every engine waits. A run that records densely
then slows the sparse ones down with it. This is the arrangement the storage and the database
already have.

**One queue and one topic per run.** Runs do not slow each other down, and each has its own
limit. A service that serves several runs has to find the queues and topics of new runs while it
runs, keep a consumer for each and decide in which order it serves them. What the broker has to
hold grows with the number of runs.

The first fits the rule that backpressure should arise when the persistence services cannot keep
up, and needs less machinery. Neither is decided.

## What has to be thought through

The question concerns the whole pipeline, not the queue and the persistence service alone.

- **Persistence service.** A batch may hold chunks of several runs, and the storage takes a batch
  of one run. The service has to split a batch by run and send each notification for the right
  run.
- **Topic.** A topic resource is bound to one run. With one topic for all runs, a reader needs a
  way to receive the notifications of its run or of all runs, and the replay for a consumer group
  that joins later has to work per run.
- **Indexers.** An indexer discovers one run and prepares its tables once. Serving several runs,
  it would switch the schema with every batch it reads, or there would be one indexer per run
  after all.
- **Metadata.** The metadata of a run is persisted and indexed once, by services that end
  afterwards. Permanent services would do this for every run that appears.
- **Resuming a run.** Today the queue is emptied when the engine starts, because the engine
  begins again from the storage. With a shared queue only the chunks of that run may be removed,
  or they stay and are written while the engine produces the same chunks again. Whether that is
  harmless has not been examined.
- **Emptying the queue.** The queue resource empties its queue when it is created, which is
  right while one process holds the only resource of that queue. As soon as a second process
  uses the same queue, such as further persistence services for the same run, its start deletes
  chunks that nobody has written yet. What is stale is decided by the engine that starts, so the
  emptying belongs to the side that sends.
- **The end of a run.** Services that run all the time need to know when a run is complete, for
  example to release what they hold for it.
- **Fairness.** Whether a dense run may slow the others down, or whether the services serve the
  runs in turn.

## Open choices

- One queue and topic for all runs, or one per run.
- Whether an indexer serves several runs or a run gets its own indexers.
- How a permanent service learns of a new run: from the data it receives, or by asking the
  broker and the storage.
