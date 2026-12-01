# Analytics Store

**Status: ACCOMPLISHED — steps 1 to 4 implemented on branch `analytics/store`, 2026-12-01; steps 5
and 6 follow.**

## Purpose

The analytics indexer turns the recording of a run into tables: one per analytics plugin, read by
the analyzer and by notebooks. Today it writes each table as Parquet files into the storage
resource, one file per commit, plugin and level of detail, and the node puts the files of a request
together again. Five things are wrong with that, and they have one root: a Parquet file can only be
written as a whole, so an indexer that works chunk by chunk can only ever add small files.

- **The same ticks can stand in a table twice.** A file is named after the tick range of whatever
  the indexer happened to write together. A chunk that arrives a second time, in other company,
  gets another name and replaces nothing, and the node reads both files. This happens after a
  failed commit (#227) and after every resume: a resumed run records its last chunk again by
  design, so that a batch left without its notification by a crash is announced after all. On a
  run of 250,000 ticks that was resumed once, 50 ticks stood twice in a table after it was indexed
  again.
- **A run is tens of thousands of small files** (#234). A run of 1.08 billion ticks, recorded
  every 50,000th tick, holds 66,568 analytics files with 180 MB in them. Half of the files are
  smaller than 1.5 KB; a file with one row is about 1 KB, nearly all of it the frame Parquet puts
  around a file.
- **What a run holds is found by listing its files** (#234): which tables it has, how far it has
  come, which tick range a table covers.
- **A coarser level of detail is wrong for columns that count events.** No indexer sees more than
  its own chunks, so the sum over a tick range longer than a chunk cannot be written by anyone. A
  coarse level of such a table holds one row per chunk instead of one per tick range, and the
  boundary of a tick range lies one recorded tick too late, because the indexer closes it on the
  round tick instead of before it.
- **The interfaces describe a file system.** `IAnalyticsStorageWrite` takes a folder path and a
  file name, `IAnalyticsStorageRead` returns file paths, and the indexer computes its folder paths
  itself (#178). No second implementation could honour them without pretending to be one.

The analytics tables are small and are queried by tick range and summed up. That is what a
database for analysis is built for, and what a store of immutable files is not.

## Decisions

- **Analytics become a kind of resource of their own**, beside queue, topic, storage and database,
  with two interfaces that say what is stored and asked, never how: `IAnalyticsDataWriter` and
  `IAnalyticsDataReader`. The storage resource loses its analytics methods.
- **The default implementation is a DuckDB database file.** DuckDB stores by column and compresses
  like Parquet, answers a sum over ten million rows in a fraction of a second, writes Parquet,
  and is already part of the node, the indexer and the analyzer. H2 was rejected: it stores
  by row and serves the project as an index of few, large entries; nothing in its documentation
  forbids eleven million analytics rows, and nothing in the project has shown that it carries them.
  A table format over Parquet files (DuckLake, Iceberg) was rejected: it needs a second database as
  catalog and a maintenance run that merges small files, for data that fits into one file of such a
  format many times over.
- **The implementation on Parquet files stays beside it**, as a separate class, until the DuckDB
  resource has proven reliable; then it is removed. Until then it is built and tested, and it shows
  that the interfaces carry a second implementation.
- **A repeated chunk replaces its rows.** The indexer hands over rows together with the tick range
  of every chunk they come from, and the resource removes what the table holds for these ranges
  and adds the rows, in one step. The tick range of a chunk runs from its first tick to the tick
  before the next chunk begins. Grouping several chunks into one write is then a matter of speed
  only and leaves no trace. `MERGE` was rejected: it needs the columns that identify a row, which
  every plugin would have to name, and it leaves rows standing that the repeated chunk no longer
  produces.
- **What the interface promises is the replacement of each tick range as a whole**, and that
  repeating a write leaves every row once. A write with several ranges may be seen with some of
  them replaced, and a failed one may leave some replaced. A store of files cannot replace several
  files in one step, and the indexer needs no more: a failed write leaves the batch unacknowledged
  and is repeated. The DuckDB resource does more, the whole write in one transaction, and tests of
  its own hold it to that.
- **Two writers of the same chunk are ordered by the database, not by the process.** DuckDB lets
  two transactions that fill the same empty tick range both commit, which leaves the rows twice. A
  small table per run, `catalog/chunks`, holds one row per written chunk of each table with the
  table and the chunk's first tick as its primary key; every write enters its chunks there in its
  transaction. Of two writers of one chunk one fails on that key and repeats. A lock in the process
  was rejected because it does not exist between two processes. This is what the table
  `environment_chunks` and its key do for the environment chunks. The key is that of the chunk,
  not of a row: the data tables stay without one.
- **Tables get no primary key.** An index on it speeds up only the lookup of single rows, slows
  down every write, and nothing in the code needs it.
- **The indexer hands over rows, not Parquet**, one table per call. Serialization belongs to the
  resource. A table whose write fails does not cost the others theirs.
- **Levels of detail are no longer stored.** The indexer writes each table once, at the interval
  its plugin samples at. A reader asks for a table at a tick interval, and the resource answers
  from the stored rows: the row at the beginning of each tick range for a column that is a state,
  the sum over the tick range for a column that counts. A row of the answer carries the first tick
  of its tick range. `lodFactor` and `lodLevels` disappear from plugins and configuration, and the
  analyzer asks for the interval a card draws at.
- **How a column is carried into a coarser resolution stays where it is declared**: per column, in
  `Aggregation`, with the two values `SAMPLE` and `SUM`. Since the resource now sees all rows of a
  tick range, any further function is one value there and one expression in each resource; none is
  added without a plugin that needs it.
- **A plugin says whether its table is a time series or a list of events.** A request with a tick
  interval for a list of events is refused: a selection of events is not a coarser picture of them
  but a different set, and an answer that looks like a valid table would be taken for one.
- **A store holds a table to its structure, not to how it is read.** When a table of a run
  already holds rows and a build describes it with other columns, by name, type or order, the
  description is rejected with the table and the difference. This is the rule that a run is read
  and resumed by the build that wrote it; the analytics of a run can be indexed again without
  touching its recording. How the table is read may change over its rows: its texts, its kind,
  which columns are summed. The stored rows do not depend on it, so a corrected declaration needs
  no new indexing. A plugin that changes what the values of a column mean gives the column a new
  name.
- **A value has exactly the class of its column's type.** `ColumnType` names the Java class a value
  of each type has wherever rows are handed on as objects. A plugin returns that class, the indexer
  converts nothing, and a store refuses any other.
  Today the indexer converts whatever number it gets, cutting off what does not fit. How a store
  keeps a type is its own business.
- **`vital_stats` counts births as it counts deaths.** It gets a column `births`, summed, that
  counts every organism first reported by a recorded tick, the ancestors of the run included, and
  loses `total_born`. Births and deaths of a tick range are then two sums, and the births agree
  with the table `births`, which holds one row per organism.
- **A plugin states the greatest number of rows it returns over a span of ticks**, one for each
  recorded tick it samples unless it says otherwise. The indexer holds the rows of a write in the
  heap and computes its memory estimate from these numbers for the ticks of a write and from the
  columns. A plugin whose rows follow births bounds them by the organisms that can be born in the
  span, which rests on the setting `estimatedGenerationTicks` of the simulation engine, beside the
  other assumptions of the memory estimate.
- **DuckDB is bounded by three settings of the resource**: `memoryLimit`, a fixed size, default
  256 MB; `maxConcurrentReads`, default 10; and `threads`, default 1. DuckDB takes its memory
  outside the Java heap and, left alone, up to 80 % of the machine's memory and all its cores. A
  fixed size was chosen over a share of the machine's memory because every other bound in the
  node is one and the memory estimate can state it. The memory estimate lists the limit as a
  figure outside the heap. With one thread DuckDB adds no thread to the node: a query runs in the
  thread that asks, so the queries of several requests run side by side all the same.
  Many queries at once do not make DuckDB slower under its limit but make some of them fail, so
  the resource lets only `maxConcurrentReads` run and the others wait. The default lets the cards
  of one page of the analyzer load together, with half of what the memory limit was measured to
  hold; the two settings are changed together.
- **All runs share one database file, with one schema per run**, at
  `<dataBaseDir>/analytics/analytics.duckdb`. Only schemas are reachable through DuckDB's remote
  protocol, so only this layout is the same in-process and across processes. A run is removed by
  dropping its schema. There is no export of a single run.
- **The resource is named `analytics-store` in the configuration** and is the default. The indexer
  binds it as `analytics-write:analytics-store`, the HTTP process by interface. The only binding
  parameter is `metricsWindowSeconds`.
- **Operation across processes is part of this work**, as its second piece, which follows the
  pull request of the first: a node process that
  serves the database through DuckDB's remote protocol Quack, and the resource connecting to it by
  a setting, as the Artemis resources choose between `vm://` and `tcp://`. A feature that only the
  in-process variant can do would otherwise go unnoticed.

## The interfaces

Package `org.evochora.datapipeline.api.resources.analytics`.

```java
public interface IAnalyticsDataWriter extends IResource {

    void describeTable(String runId, TableDescription table, List<ManifestEntry> cards)
        throws IOException;

    void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
        throws IOException;
}

public interface IAnalyticsDataReader extends IResource {

    List<String> listRunIds() throws IOException;

    AnalyticsCatalog readCatalog(String runId) throws IOException;

    Optional<TickRange> tickRange(String runId) throws IOException;

    AnalyticsParquet readParquet(String runId, String tableId,
                                 Long tickFrom, Long tickTo, Long tickInterval) throws IOException;
}
```

| Method | What it promises |
|---|---|
| `describeTable` | Replaces the description of the table and its cards. Fails when the table already holds rows and its columns differ. |
| `replaceRows` | One step that cannot be split: the rows of the table whose tick lies in one of the ranges are removed, the given rows are added. Every given row lies in one of the ranges, or nothing is written. Rows stand in the order of the table's columns. |
| `listRunIds` | The runs that hold analytics, in no particular order. |
| `readCatalog` | The tables and cards of a run with their descriptions. |
| `tickRange` | The first and the last tick the run holds rows for; empty while it holds none. |
| `readParquet` | The rows of a table as Parquet, carrying the descriptions of the table and its columns. `tickFrom` and `tickTo` narrow the rows; `tickInterval` asks for one row per that many ticks and is allowed for a time series only. |

The types beside them:

- `TickRange`, a first and a last tick, both included. The record exists among the types of the
  database and is used as it is.
- `AnalyticsCatalog`, the `TableDescription`s and `ManifestEntry`s of a run.
- `AnalyticsParquet`, the stream holding the Parquet and its number of rows; the caller closes it.
- `TableDescription` gains the kind of the table and, in place of the intervals per level, the
  ticks between two of its rows.
- `ManifestEntry` loses `dataSources` and `tickIntervals`, which described files and levels.

A store that cannot read or write throws `IOException`; an unknown run or table is reported by a
separate exception, so that the controller can answer "not found"; a caller who breaks the
contract, by an interval for a list of events or a row outside the ranges, gets an
`IllegalArgumentException`.

### Reading at a tick interval

The tick ranges of an answer are counted from `tickFrom`, or from tick 0 where none is given: with
that first tick `F` and the interval `I`, the range `k` holds the ticks `F + k·I` to
`F + (k+1)·I − 1`. Every range covers the same number of ticks, except the last one where `tickTo`
or the end of the table cuts it short.

The ranges begin where the reader's stretch begins, and not on a grid fixed for the run, because
the cards of the analyzer draw one stretch at intervals of their own: a grid per interval would
leave the first bar of a card incomplete, or make every card widen the stretch to its own grid and
show another one than its neighbours. The price is that the value of a bar depends on where the
stretch begins.

- A column declared `SAMPLE` takes its value from the first row of the range.
- A column declared `SUM` takes the sum over all rows of the range. A table with such a column
  holds one row per recorded tick, which the store enforces when the rows are written.
- A time series with several rows per recorded tick, such as one row per genome, returns all rows
  of the first recorded tick of the range.
- The column `tick` of every returned row is `F + k·I`, the first tick of its range.

## The resources

Package `org.evochora.datapipeline.resources.analytics`.

| Class | What it is |
|---|---|
| `AbstractAnalyticsResource` | What every implementation needs: the rules of the contract, and the engine that computes an answer. |
| `DuckDbAnalyticsResource` | The default: one DuckDB file, one schema per run, one table per plugin. |
| `ParquetFilesAnalyticsResource` | Parquet files under `storage/<runId>/analytics/`, as today. |
| `wrappers.MonitoredAnalyticsDataWriter` | The wrapper an indexer gets for its binding; counts what this one indexer writes. |

Both resources hand out the wrapper as `IContextualResource` for the usage type
`analytics-write`, and are closed by the service manager. The HTTP process gets the resource
itself, as it does today.

**`AbstractAnalyticsResource`**

- It checks a description and the rows of a write against the contract, checks what a read asks
  for, hands out the wrapper, counts, and reports failures the same way for every implementation.
- It holds a DuckDB as the engine that computes an answer and writes it as Parquet, bounded by
  `memoryLimit`, `threads` and `maxConcurrentReads`. An implementation names the source the engine
  reads: its own tables, the files of a tick range, and for a store on another database a table
  of that database, which DuckDB can attach. The contract asks for Parquet, so every
  implementation needs such an engine, and what a tick interval means is computed in one place
  instead of once per implementation.
- Where the rows live, how they are written and replaced, and how descriptions and runs are kept
  is left to the implementation. A level between the two, one neutral class above one bound to
  DuckDB, was rejected: no implementation would extend the neutral one.

**`DuckDbAnalyticsResource`**

- The schema of a run is named by its run id. Three small tables in it stand beside the data
  tables: `catalog/tables` and `catalog/cards` with the descriptions, `catalog/chunks` with the
  written chunks. A data table is created from the description when it is first given.
- `replaceRows` writes the rows into a temporary table of its connection first and then, in one
  transaction, enters the chunks in `catalog/chunks`, deletes the tick ranges and inserts from
  there. A transaction that fails on a conflict with another is repeated, after a pause that
  grows with every repeat; how often it is repeated and the first pause are the settings
  `maxRetries` and `retryBackoffMs` of the resource.
- `tempDirectory` belongs to the resource alone, which empties it when it opens: the Parquet file
  of an answer a killed process left there is of no use to anyone.
- It uses only what works through the remote protocol as well, so that the second piece needs no
  change here: tables are always addressed with their schema, rows reach the store by one
  statement from a local table, and no prepared statement with parameters runs against the store.
  The class comment states this rule.
- It implements `IMemoryEstimatable` with its `memoryLimit`.
- Recording a metric is a counter or an entry in a time window, on reading and writing alike.
  Asking for the metrics reads these counters and the size of the file from the file system; it
  never asks DuckDB, which could wait for a write.

**`ParquetFilesAnalyticsResource`**

- `replaceRows` writes one file per chunk and table, named after the chunk's tick range, and
  overwrites it when the chunk comes again. It keeps the many small files, and no longer doubles
  ticks.
- `readParquet` reads the files of the tick range and computes the answer from them, at any
  interval. It stores no levels. On the run of 1.08 billion ticks the node needs 0.7 to 1.7 s to
  read the 2,167 files of a table, where a card that shows the whole run gets its coarse level in
  0.12 s today.
- A file is written under a temporary name and renamed. What a killed process leaves under such a
  name stays and is passed over by every listing, as the storage resource does it; nothing walks
  the runs when the node starts.
- A table is read while it is written: a listing passes over an entry that vanishes, as the
  temporary file of a write does, and a chunk that is written again replaces its file in one
  rename.
- It has no transaction, and adds no logic for what the operation of a run does not produce. A
  change of a table's structure is not guarded against a write at the same moment, which takes
  two indexers that disagree about the table. A read can fail once when a chunk that held rows
  is written again without any while it is read, which takes indexing a run again into its
  existing files with a plugin that computes otherwise. `DuckDbAnalyticsResource` holds both,
  and its own tests show it.

Two parts of the storage resource become helpers under `datapipeline.utils` that it and the
Parquet resource both use: the rule that maps a tick to folders of a fixed name width, which keeps
a listing below the page size of an object store and the names in tick order, and the walk over a
directory that passes over an entry that vanishes. Both are an offer: a resource that orders its
files otherwise is free to. The rule for the paths of the storage resource stays with it; the
analytics resources have the rule of names below.

**Names.** A run id and a table id consist of the ASCII letters, the digits, `-` and `_`, and are
none of the names Windows reserves for devices. The rule is part of the contract and is checked
in `AbstractAnalyticsResource` for every call, so that a plugin whose table one operating system
or one implementation takes is taken by every one. It lists what is allowed instead of what is
not: a name becomes a directory or a schema, and what must be kept out differs between them.

## The indexer

`AnalyticsIndexer` keeps what it is: plugins, tick relevance, the bulkhead around a plugin that
fails. Its write step changes:

- It collects the rows the plugins return, per table, and the tick range of every chunk it has
  processed, and calls `replaceRows` once per table at each commit.
- The tick range of a chunk comes from the chunk's header: its first tick, the number of its ticks
  and its sampling interval.
- It checks that the `tick` of every row is the recorded tick the row was returned for.
- A plugin that fails, or a table whose write fails, fails the commit once the other tables are
  written. A failed commit leaves none of its batches acknowledged, so the topic delivers them
  again.
- Two indexers share a backlog of batches only when the topic hands a consumer no messages ahead
  of its work; `batch-topic` gets the option `consumerWindowSize` for that.
- Its own DuckDB session, its temporary directory with the option `tempDirectory`, the tasks per
  level and the summing over windows are removed.
- At its start it hands every plugin's description to `describeTable`, as it writes `table.json`
  and `metadata.json` today.

## Plugins

- `fixedLodLevels()`, `getLodFactor()`, `getLodLevels()` and `getEffectiveSamplingInterval(level)`
  give way to the kind of the table and the one interval the plugin samples at. The five plugins
  that fix themselves to one level today (`births`, `deaths`, `genome_lineage`, `mutation_events`,
  `mutation_summary`) declare a list of events.
- The queries of the cards lose their bucketing: the rows arrive at the resolution the card draws.
- `VitalStatsPlugin` changes its columns as decided above.
- `genome_population`, `births`, `deaths`, `mutation_events`, `mutation_summary`, `genome_lineage`
  and `instruction_failures` state the greatest number of rows they return over a span of ticks.

## HTTP

| Endpoint under `/analyzer/api` | Change |
|---|---|
| `/runs` | Each run comes with its `label`, a short name made from its id, in place of its start time; the runs stand the newest first. |
| `/run-range` | none |
| `/manifest` | Same form. Cards lose `dataSources` and `tickIntervals`; tables gain their kind and their interval. |
| `/parquet` | `lod` goes, `interval` in ticks comes; without it all rows are returned. |
| `/tick-range` | Removed. The analyzer uses `/run-range`, one request instead of one per card. |
| `/data` | Removed. The four cards that used it load Parquet like the others, and the controller no longer needs a DuckDB. |

`/parquet` takes the id of a table as `table`, in place of `metric`; every card names the table it
draws as `tableId`. No row in the asked range is still answered with "not found".

## Measurements

Taken on a developer machine that was in use, so they show the order of magnitude. The tables are
those of the run of 1.08 billion ticks, which holds 11 million rows at its finest level, and a
generated table of 10 million rows. DuckDB 2.0.0.

| What | Result |
|---|---|
| States, 5.2 million rows, one row per 5 million ticks, as Parquet | 48 ms |
| Sums, 10 million rows into 200 tick ranges, as Parquet | 251 ms |
| All rows of 1 % of a table of 5.2 million rows | 8 ms |
| A whole table of 5.2 million rows | 1.4 s |
| 4,000 writes of one chunk of 2,500 rows each, replacing | 40 s, the same from first to last |
| Four queries from four threads against one of them alone | 498 ms against 489 ms |
| Peak memory of the process above its 67 MB at rest | about 150 MB |
| 5 million rows in the file after such writes | 23 to 32 MB |

All of these with `memoryLimit` 128 MB and one thread. With 256 MB the whole table takes 0.7 s and
nothing else changes; with two threads the sums and the whole table take half the time.

Many answers at once, each the whole table of 5.2 million rows in tick order, the heaviest there
is, with one thread:

| `memoryLimit` | At once | Outcome |
|---|---|---|
| 128 MB | 10 | all succeed, 2.2 s |
| 128 MB | 20 | 11 succeed, 9 fail with DuckDB's out-of-memory error |
| 256 MB | 20 | all succeed, 4.2 s |
| 256 MB | 30 | 21 succeed, 9 fail |

Nothing was written to the temporary directory in any of these runs: the queries that did not fit
failed and were not slowed down. An answer of this kind takes about 11 MB of the limit.

Two transactions on two connections that both delete and insert the rows of one tick range while
it is empty both commit, and the rows stand twice. With a row for the chunk in a table with a
primary key, entered in the same transaction, the second fails, at its commit when the range was
empty and at its delete when it was written before, and the rows stand once.

Through the remote protocol, with a server and separate client processes: two clients wrote 2,000
chunks of 2,500 rows at 38 chunks per second each and replaced them at the same speed, a third read
meanwhile in 10 to 16 ms per query, and after the server was killed while both wrote, every chunk
stood in the file whole and no row twice. A second database file attached by the server was not
reachable as tables from a client; schemas were, fully. A prepared statement with parameters against
a remote table failed.

Dropping the schema of a run and a checkpoint shrank the file at once.

A file held open for writing by one process cannot be opened by another, not even to read. While a
node runs, its analytics are reached through HTTP only; this is what the second piece changes.

## Changes

1. **The new resource, beside the old.** The interfaces and their types, `DuckDbAnalyticsResource`,
   the wrapper, the kind of a table at the plugins, the figure outside the heap in the memory
   estimate. Nothing uses the resource yet. A suite of tests states the contract of the interfaces:
   replacing by tick range, repeating without doubling, two writers at once, reading at an interval
   for states and sums, refusing changed columns.
2. **`ParquetFilesAnalyticsResource`**, against the same suite.
3. **Indexer and controller switch over.** The old interfaces, `MonitoredAnalyticsStorageWriter`
   and the analytics methods of `FileSystemStorageResource` are deleted; `reference.conf` binds
   `analytics-store`. The store refuses a value of another class than its column's type; the
   indexer takes that as the failure of the one plugin the table belongs to and checks no class
   itself. The tests of the plugins hold their rows against their schemas, and plugins that return
   another class are corrected.
   In the same step the levels go, so that nothing is built for the old HTTP interface only to be
   removed: the analyzer asks with `interval`; `/data` and `/tick-range` are removed;
   `lodFactor` and `lodLevels` leave plugins and `reference.conf`; the card queries are simplified;
   the load test follows. `ColumnType.getSqlType()` is renamed to say what it returns, the name of
   the type and no SQL type, since a store need not speak SQL.
4. **What depends on it.** `cleanup` gets a fourth part, `--analytics`, that removes the analytics
   data of a run. A resource that holds data of runs offers the removal itself, through
   `IRunCleanup`, and both analytics resources do. The documentation describes the new way to the
   data. #227 and #234 are closed, and the analytics part of #178 is done.

Steps 1 to 4 are one pull request. After each of them the build is green and the node runs. The
two steps below follow that pull request:

5. **The demo** gets the build, and the analytics of its runs are indexed again from their topics.
   The notebook is adapted to the new way to the data after that, against the runs of the demo.
6. **Operation across processes.** The node process that serves the database, the target of the
   connection as a setting, the loading of the Quack extension, and a test with two processes.

## Pitfalls

- **A run indexed with one of the two resources is not visible through the other.** Changing the
  binding means indexing the analytics again.
- **The Parquet files no longer lie in the directory of a run** with the default. Whoever read
  them there opens the database file with DuckDB while no node runs, or asks the node.
- **Whoever called `/parquet` without `lod`** got a level the node chose and now gets all rows.
- **DuckDB keeps the memory it once took** as cache; the plan for a machine has to count the whole
  `memoryLimit`.
- **A write can fail on a conflict** with another writer of the same chunk. The resource repeats
  it a bounded number of times; after that the indexer sees a failed write, leaves the batch
  unacknowledged and gets it again. The conflict was tried with two connections of one process,
  not through the remote protocol.
- **A plugin returning very many rows per recorded tick** now loads the heap of the indexer. The
  largest table of the measured run has 242 rows per recorded tick on average.
- **The first bar of the card Birth & Death Rates** shows the ancestors of a run as births.
- **Only a killed process was tried**, not a loss of power; what #199 says about files that are
  atomic but not durable was not examined for the database file.
- **The Quack extension is not part of the driver.** It is 14 to 19 MB compressed per platform,
  exists for all four platforms the project builds for, and is loaded from DuckDB's extension
  server on first use. Step 6 decides whether a distribution brings it.

## Rejected alternatives

- **One file per chunk in the storage resource, and nothing else.** It ends the doubled ticks and
  leaves everything else, with more files in the denser profiles.
- **Counters for deaths by cause in the simulation**, so that a coarse level could sample them.
  Nothing is added to the engine for an indexer's sake.
- **Merging the files of a level when they are served, or by a second service afterwards.** The
  first leaves the number of files as it is; the second is a step somebody has to run.
- **Only the operation through a server, also within one process.** One path instead of two, but
  it would put the newest part, the remote protocol, under every run and require its extension for
  every node.
- **One database file per run.** Removing and passing on a run would be a matter of one file, but
  such files are not reachable through the remote protocol.

## Sources

- DuckDB, concurrency: <https://duckdb.org/docs/2.0/connect/concurrency.html>
- DuckDB, indexes: <https://duckdb.org/docs/2.0/sql/indexes.html>
- DuckDB, `MERGE INTO`: <https://duckdb.org/docs/2.0/sql/statements/merge_into.html>
- DuckDB, the Quack remote protocol: <https://duckdb.org/quack/>,
  <https://duckdb.org/2026/05/12/quack-remote-protocol>
- H2, limits: <https://www.h2database.com/html/advanced.html>
