Hi all, I'm Rainer, a software guy who wandered into ALife. As a CS student in the 90s I read about Tierra and was sure I'd build something like it one day. Thirty years later, I finally did: Evochora. A few may have seen an early stage of it at the ERA Journal Club in February.

In test runs, evolution changed where offspring are built, what they are made of and when a parent reproduces. None of it was designed or rewarded. The runs are published as reproducible records on Zenodo. More details in the [thread](THREAD-LINK) below.

I don't come from academia. My hope is that Evochora can help researchers with their questions, and I believe it is ready to be tried. So I'm looking for people who want to take a closer look or try it out for their research. I'm happy to help with setup, experiment design or analysis.

Live demo: https://evochora.org

See the [thread](THREAD-LINK) below for:
* What evolved
* How it works
* Docs, releases and code

---

Thread (create it from the first message, then replace THREAD-LINK there, in both places, with the thread's link):

**What evolved**
I published some test runs as reproducible records [on Zenodo](<https://zenodo.org/communities/evochora>):
- one lineage evolved offspring dispersal, which loosened the kin structure of the population
- another switched the shell it builds around each child to a cheaper material
- a switch in the reproduction logic settled in opposite directions under different energy regimes

In each case I could trace the change back to the exact mutations in the code behind it (no knockout to confirm it yet).

**How it works**
An organism executes code laid out in a shared grid, and the cells it owns are its body. In that same grid it harvests energy, sheds entropy by writing into it and assembles its offspring with movable pointers. Everything it does is written in its code and therefore exposed to selection. There is no external fitness function: selection comes only from energy, entropy and space. Runs are deterministic, so any stretch can be re-recorded tick by tick, and the data opens in Python or R.

For an experiment, you can change the physics of the environment or what the organisms do, using existing behaviors or writing new ones.
[More in the README](<https://github.com/evochora/evochora#what-is-evochora>)

**Docs, releases and code**
- [Scientific overview](<https://github.com/evochora/evochora/blob/main/docs/SCIENTIFIC_OVERVIEW.md>)
- [Experiment records on Zenodo](<https://zenodo.org/communities/evochora>)
- [Example analysis](<https://colab.research.google.com/github/evochora/media/blob/main/notebooks/data_analysis_guide.ipynb>)
- [Release v0.5.1, citable](<https://doi.org/10.5281/zenodo.24750793>)
- [GitHub repository (MIT)](<https://github.com/evochora/evochora>)
- [Origin story](<https://github.com/evochora/evochora/blob/main/docs/ORIGIN_STORY.md>)
