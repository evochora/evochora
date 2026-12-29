---
title: 'Evochora: Simulation Platform for Digital Evolution Research'
tags:
  - Java
  - artificial life
  - digital evolution
  - open-ended evolution
  - simulation
authors:
  - name: Rainer Collet
    orcid: 0009-0001-2478-5477
    affiliation: 1
affiliations:
 - name: Independent Researcher, Germany
   index: 1
date: 30 November 2026 # the day of the submission goes here
# before submission: point the link to the Scientific Overview at the tag of the submitted version
bibliography: paper.bib
---

# Summary

Digital evolution studies evolution in populations of computer programs that copy themselves, mutate and compete. Evochora is an open-source platform for this research. Its organisms are programs whose instructions lie as molecules in the cells of a shared grid, the environment. The cells an organism writes become part of its body or of its offspring. Every instruction costs energy, which the organism has to harvest, and adds entropy, which it sheds by writing into the grid. Nothing rewards an organism from outside: selection arises from the competition for space and energy.

A researcher sets the conditions of a simulation run. The run starts from ancestors, organisms the researcher chooses or writes, and their code decides how they harvest, build and reproduce. Evochora records the run in steps called ticks. Its visualizer shows the environment and every organism at any recorded tick, and its analyzer plots metrics over the whole run. A run is deterministic and can be reproduced on any supported platform.

# Statement of need

What an experiment in digital evolution can show depends on what is exposed to mutation and selection. Taylor argues that this depends on how far an organism is embodied in its environment. What is embodied has to be built by the organism itself and can evolve. Everything else is fixed by the system [@taylor2014]. Among the conditions proposed for open-ended evolution are three that concern the body: it consists of the same material as its environment, it has to collect its energy, and it has to maintain itself against entropy [@taylor2014; @taylor2015].

Evochora's organisms meet these three conditions. They find their own energy, and they build and place their own offspring. Evochora is built for researchers in artificial life who study by experiment what evolves when such organisms share an environment, and how this changes as their behavior and the environment are made richer. A new behavior can be written into an ancestor, where it stays exposed to selection. A new energy source, thermodynamic rule or mutation operator can be added to the rules of the environment. Each can also be exchanged, so that an experiment can change one condition at a time. Whether complexity keeps arising under such conditions is the question of the debate on open-ended evolution [@bedau1998; @taylor2016]. It has not been shown in Evochora yet and remains the long-term aim. The [Scientific Overview](https://github.com/evochora/evochora/blob/main/docs/SCIENTIFIC_OVERVIEW.md) describes the rules of the environment and the research directions in full.

# State of the field

Tierra, Avida and ALIEN are the systems closest to Evochora. In Tierra the code of an organism lies in a memory that all organisms share. An operating system allocates that memory, gives out processor time in slices and removes organisms when the memory is full [@ray1991]. The last version of Tierra dates from 2004 [@tierra602]. In Avida an organism is a self-contained automaton: it hands the genome of its offspring to the system, which builds the offspring and places it by a rule that the experimenter configures [@ofria2004; @avidadoc]. In ALIEN, organisms are networks of cells in a simulated physics. Each cell has one of a fixed set of functions and is controlled by a small neural network, and selection arises from limited energy and space [@heinemann2008; @alien]. Its organisms are not programs of instructions.

Evochora keeps Tierra's principle that the program lies in the shared medium, and it replaces the services of Tierra's operating system by rules of the environment. An organism takes space by writing into free cells, runs on energy it has to collect, and dies when its energy is used up or its entropy exceeds a limit. All of this is behavior written in low-level instructions, and so it is exposed to selection. So is the place where an organism builds its offspring, and in one published run it evolved [@collet2026dispersal]. The virtual machine that executes the instructions, with its registers and pointers, lies outside the environment, as in Tierra. These properties replace the model of an organism that each of the other systems is built around, so Evochora was built as a new system and not as an extension of one of them.

# Software design

Organisms are written in EvoASM, an assembly language with a compiler. The language is low-level so that no logic of an organism is hidden from mutation: an instruction of the language becomes an instruction in the grid. The mutation operators read this code as the machine does, so what they insert is executable and what they duplicate or delete is a whole block of code. They know the syntax of the code, not its function, and evaluate nothing. A jump finds its target by a label, not by an address, so that mutated code still runs. A compiler is needed because the behavior of an ancestor is written once and reused, which takes modules, procedures and macros. The compiler is organized by language features, each a package that registers its part with every compiler phase it needs. An earlier compiler in one piece had to be reworked whenever the language grew.

The runtime executes one instruction of every organism per tick, on several threads, and a run still has to be reproducible. Instructions that change only their own organism execute in parallel and read the environment as it was at the start of the tick. Writes into the environment follow in a fixed order, and a contested cell goes to the organism with the better priority, which is computed and not timed. A fixed run is simulated on Linux, Windows and macOS before a build is published, and its state has to agree on all three.

The simulation produces data faster than they can be stored or indexed. The first versions ran the simulation, the storing and the display in one loop, and the slowest step set the pace of all three. Now the simulation hands recorded ticks to a queue, a persistence service writes them in batches and announces each batch on a topic, and the indexers read the topic at their own pace. The price is more parts than a loop has. The services reach one another only through resources behind interfaces, so they run in one program today and could be distributed over several machines.

None of this was designed in one piece. The instruction set and the rules of the environment grew step by step, each when a run showed that something was missing: entropy, for instance, after the first populations had copied over one another until no working program was left. From April to mid August 2026 development paused while the first long runs were evaluated, in part with a researcher from outside the project. It resumed when a detailed analysis of one of these runs identified a sweep and showed that evolution had found inconsistencies in the accounting of energy and entropy, which were then corrected.

# Research impact statement

Evochora has been used to record runs of up to two billion ticks and to analyse them at the level of single genomes. Four of these runs are published as records in the Evochora community on Zenodo [@collet2026shell; @collet2026sweep; @collet2026brake; @collet2026dispersal]. Each record documents a sweep, in which a lineage that carries a new mutation replaces the population, and gives an explanation with which the data are consistent. The mutations concern when an organism reproduces, what it builds the shell around its offspring from and where it places its offspring. One record also measures evolutionary activity with the statistics of Bedau and colleagues [@bedau1998]. In that run it stayed bounded.

A record is a self-contained package of a sample of the data of the run, the analysis as an executed notebook and the version of Evochora that recorded the run, so a reader who has Java can open the run in the visualizer and the analyzer and can reproduce it.

Evochora was the topic of a Journal Club session of Emerging Researchers in Artificial Life in February 2026 [@era2026journalclub]. In March 2026 it was used to test a theoretical framework that distinguishes classes of life [@zeid2026], proposed by a researcher outside the project: the author ran the simulations and wrote the analysis, and Zeid guided what to change in both. The run behind one of the records [@collet2026brake] was configured in that exchange.

# AI usage disclosure

Generative AI has been used in Evochora from the start: for weighing design options, for specifications, code, tests and documentation, for the analyses in the published records and for this paper. The way of working followed what the assistants could do at that time. Until the end of 2025 the author worked with a number of AI tools, also to try them out, among them Cursor and Jules (Google), and no complete record of them exists. Since January 2026 the author has used Claude Code (Anthropic), and most commits name its model: Claude Opus 4.5 to 5.5 and Claude Fable 5 to 5.2. Since November 2026 the project's AI Policy ensures that work made with any assistant is reviewed and disclosed and that a person is responsible for it. Pull requests have also been reviewed by AI: by Cursor Bugbot and Gemini (Google) until January 2026, and by Claude and CodeRabbit since.

The author works with an assistant in dialogue. For a design decision the assistant lays out options with their consequences, and the author questions them and decides. A change is discussed and written down before it is made, and a result is accepted only when it does what was agreed. This discussion usually takes several times as long as the change itself. This paper was written in the same way. All AI-assisted work was reviewed and validated by the author. Every part is checked in its results: what the simulation computes, what the analyses show and what a user sees in the software and its documentation. The code of the parts the author judges critical is read as well. A bug is reproduced by a failing test before it is fixed. These practices became stricter as the project grew. The author understands the software, as the AI Policy requires, and takes full responsibility for it, for the records and for this paper.

# Acknowledgements

The author thanks the Emerging Researchers in Artificial Life for the invitation to their Journal Club. This work received no financial support.

# References
