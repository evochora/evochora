Hi all, I'm Rainer, a software guy who wandered into ALife. As a CS student in the 90s I read about Tierra and was sure I'd build something like it one day. Thirty years later, I finally did:

Evochora, an open-source system for digital evolution research. It has no external fitness function: selection comes only from energy, entropy and space. I hope it can be useful or interesting to some of you. A few may have seen an early stage of it at the ERA Journal Club in February.

Live demo, no install: https://evochora.org
Details and more links in my reply below.

In test runs, I observed things emerge that I neither designed nor rewarded, and each swept through the population:
- one lineage evolved offspring dispersal, which loosened the kin structure of the population
- another switched the shell it builds around each child to a cheaper material
- a switch in the reproduction logic settled in opposite directions under different energy regimes

I could trace each one back to the exact changes in the code behind it (no knockout to confirm it yet). All are on Zenodo as reproducible records.

I don't come from academia and am not aiming for a career in it, but digital evolution has kept me at this for over a year now. A paper up to this community's standards is probably still beyond me, though.

I'd welcome criticism, questions and suggestions. I admit there is a learning curve, but I'm happy to help anyone who wants to try it out. Is there anything you'd like to test with it?

---

Reply post with the details and the links:

How it works:

An organism's code is its body, spread over the cells of a shared grid. In that same grid it harvests energy, sheds entropy and assembles its offspring with movable pointers. Organisms are written in a spatial assembly language with a compiler, so you can write new behavior or build it from reusable modules.

Thermodynamic costs, energy sources and mutation operators are plugins, to make the physics of the environment an experiment. Runs are deterministic, recorded at configurable density (any stretch can be re-recorded in full), and the data opens in the usual tools (Python or R).

Links:
- Live demo: <https://evochora.org>
- Code and docs (MIT): <https://github.com/evochora/evochora>
- Scientific overview: <https://github.com/evochora/evochora/blob/main/docs/SCIENTIFIC_OVERVIEW.md>
- Origin story: <https://github.com/evochora/evochora/blob/main/docs/ORIGIN_STORY.md>
- Experiment records: <https://zenodo.org/communities/evochora>
- Example analysis: <https://colab.research.google.com/drive/1lIixWpOQglBBq2XqkXN8F7JcXCDRJDXB>
- Release v0.5.1, citable: <https://doi.org/10.5281/zenodo.24750793>
