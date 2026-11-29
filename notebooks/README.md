# Notebooks

Jupyter notebooks that analyze the data of a run.

- [`data_analysis_guide.ipynb`](data_analysis_guide.ipynb): how to build custom analyses of a run, step by step. It shows how to find and load the tables of a run, and uses them in examples on population and events, descent, the lives of single organisms and evolutionary activity. A last part adds further examples: the tree of all genomes, the mutations on a line of descent, and where the branches live in the environment.

A notebook reads its data from a node over HTTP. Its first code cell sets `BASE_URL`, the address of the node, and optionally `RUN_ID`, the run to analyze. Without `RUN_ID`, the notebook takes the longest run the node holds.

## Run a Notebook in Colab

[Open the notebook in Colab](https://colab.research.google.com/github/evochora/evochora/blob/main/notebooks/data_analysis_guide.ipynb?flush_cache=true) and run its cells. Colab runs in the cloud and cannot reach a node on your computer, so use it with a node that is reachable from the internet. `BASE_URL` is preset to the public demo at `https://evochora.org`.

Colab comes with its own versions of the packages the notebook uses, and the notebook uses them. Only when one of them is missing does its setup cell install the packages at the versions of `requirements.txt`.

## Run a Notebook Locally

To analyze the runs of your own node, run the notebook on your computer. In this directory:

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt notebook
jupyter notebook data_analysis_guide.ipynb
```

`requirements.txt` names exact versions of the packages the notebooks use, so that an analysis runs with the same versions wherever it is repeated. `notebook` is Jupyter itself. Any other Jupyter frontend works as well, such as JupyterLab or VS Code.

Then set `BASE_URL` to your node. A comment in the first code cell names the address of a local node.
