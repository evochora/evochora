# Data Pointer Runs

**Status: IDEA — not decided. The preferences recorded below come from a first discussion and
settle nothing; whoever takes the idea up thinks them through again and may change every one.**

An instruction that moves the active data pointer (`DP`) several cells along a straight line in
one tick and stops when a molecule of a given type lies beside it.

## Problem

In the maintainer's simulations organisms spend about 80% of their ticks harvesting and 10 to 15%
replicating. This is an observation from those simulations; no measurement is attached to this
proposal.

A harvesting organism walks its `DP` through the world in straight **runs**: a series of moves in
one direction, with a look at the neighbouring cells after every move. `SEEK` moves the `DP` by one
cell, so the program wraps it in a loop. In `assembly/lib/behavior/harvest/random-run.evo` one
cell of a run executes twelve instructions:

- the look around: `SNTI`, `JFI`
- the check whether a run is under way: `JLEI`, `JMPI`
- the move: `SPNR`, `ANDR`, `JFI`, `SEEK`, `JFER`, `DECR`, `JLEI`, `JMPI`

The `NOP`s between them are passed over in the same tick, every other instruction takes one. A
cell of travel therefore costs twelve ticks, of which the move itself is one, and twelve times the
base energy and base entropy of the default thermodynamic policy
(`runtime.thermodynamics.default` in `reference.conf`). The harvesting code of the ancestors under
`assembly/ancestors/` walks in the same way.

Eleven of the twelve ticks go into the loop around the step. A `SEEK` that moves several cells
without looking at what it passes would not shorten harvesting, because the program would still
have to stop after every cell to look around.

## Idea

One instruction carries out a whole run. It moves the active `DP` cell by cell in one direction
and ends when

- a molecule of the requested type lies beside the `DP`,
- the next cell is not passable, or
- a maximum length is reached.

Every cell is entered under the rule `SEEK` applies today (`Instruction.isPassable`): it is empty
or the organism's own. The `DP` therefore never crosses a cell it could not have walked onto, and
a wall of `STRUCTURE` keeps a foreign `DP` out as before. The location instructions already move
the `DP` over any distance (`SKLR` sets it without a check), but only to a position the organism
has visited or that a label names. A run would be the first way to reach new positions faster
than one cell per instruction.

A run of the length `random-run.evo` draws (`RUN_MIN`, `RUN_SPAN`) would then take one tick where
it takes twelve per cell today.

## What it would change in a simulation

None of this is measured; these are the effects to expect and to check.

- Generation time: less time between two replications, so more generations per tick and more
  evolution for the same computing time, which is the gain the idea is after.
- Energy: if a run costs the same whatever its length, searching becomes nearly free. The size of
  a population is then set by the energy the world supplies rather than by the time it takes to
  find it.
- Locality: for the same reason distant energy becomes as easy to reach as energy nearby, and
  competition between neighbours weakens. A cost per cell travelled would keep distance
  meaningful.
- Evolvability: the search loop consists of twelve instructions that mutate one by one. Inside
  one opcode it is safe from mutation, and evolution has less to shape.

## Options

| Option | What it gives | What it costs |
|---|---|---|
| Do nothing | The instruction set stays as it is | Harvesting keeps its share of the ticks |
| Shorten the loop in the assembly code | No change to the instruction set. Dropping the look at passability before the step (`SPNR`, `ANDR`, `JFI`) saves three of the twelve instructions | Every blocked step then fails and costs `error-penalty-cost` |
| A run with a stop criterion (this idea) | The loop becomes one instruction | A new instruction with several operands, the questions below, and search behaviour that no longer evolves instruction by instruction |
| A ray scan and a `SEEK` over several cells | Two simple instructions: one reports the distance to the next molecule of a type straight ahead, the other moves that many cells | The organism sees the line ahead of it, not the cells beside its path, so the search covers less ground per move |
| Drop the idea | Nothing to carry | Nothing gained |

The last two instruction options do not exclude each other. In the first discussion the
maintainer leaned towards providing the ray scan and the `SEEK` over several cells whatever
becomes of the run.

## Preferences from the first discussion

### Stop criterion: the type alone

The run stops beside a molecule of the requested type,
whatever its value or owner. This is the rule the type scan `SNT` has today, so the instruction
set gains no new notion, and the choice of what counts as food stays in the genome: after the
stop the program examines the cell as it does now. The run then also stops beside energy the
organism owns, a store or an operand of its code, which `random-run.evo` rejects (`JFMR`).
After such a stop the next run moves on by one cell, so inside its own body an organism
progresses about as slowly as today. A criterion that also took value and owner would avoid these
stops and would turn the operands into a small query language.

### The start cell is left out

The instruction moves first and looks afterwards. An organism
that has just rejected a find is then not held at the same cell by the next run. The program
looks at the start cell itself, and it has to: harvesting resumes where the last energy was found
(`STEP_RESUME` in `random-run.evo`), and a source that refills, a geyser for instance, is found
again at once.

## Open questions

1. How does the program learn why a run ended? Two candidates were on the table. The instruction
   writes a reason code to a register, which costs an operand and adds constants to the
   instruction set. Or it writes the remaining length back to the length register: the program
   runs `SNT` after a stop anyway to learn where the find lies, and an empty mask then means
   "length reached" with a remainder of zero and "blocked" otherwise. A variant that takes the
   length as a literal has nowhere to write the remainder.
2. Is a blocked run a failed instruction? A failed `SEEK` costs `error-penalty-cost`. A run ends
   at an obstacle as a matter of course, so the answer decides whether running into a wall is
   expensive. One possibility: only a run that could not take a single step fails.
3. What bounds the length: an operand, a limit from the configuration, or both? In an empty world
   with the `TORUS` topology a run without a bound never ends.
4. What does a run cost? `IThermodynamicPolicy` prices an instruction by a base value and by the
   molecules it takes out of or puts into cells. It has no notion of a distance travelled, so a
   cost per cell needs an extension there.
5. Is the direction operand a direction or a displacement? The two roles treat the zero vector
   differently (`Organism.toUnitVector`, `Organism.toDisplacement`).
6. What does a run cost on the hot path? One instruction reads every cell on its way and the
   neighbours of each, where an instruction today reads a handful. Per cell travelled this is less
   work than the loop, per tick it is more and less even. A run reads the environment and writes
   nothing but the active `DP`, like `SEEK`, which is registered among the instructions that do
   not write to the shared environment; whether a run can stay there has to be shown, and the
   cost measured.
7. How is the premise checked before anything is built? The share of ticks that harvesting takes
   is known; how it divides between walking, looking and eating is not.
8. What follows in the assembly code? `random-run.evo`, the harvesting code of the ancestors and
   the programs of the determinism tests would be rewritten around the new instruction.
