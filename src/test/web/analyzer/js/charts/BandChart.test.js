import { afterEach, describe, expect, test, vi } from 'vitest';
import { render } from '../../../../../main/web/analyzer/js/charts/BandChart.js';

/** Renders a card of one band group and returns the chart it was built as. */
function chartOf(group) {
    vi.stubGlobal('Chart', class {
        constructor(context, config) {
            this.data = config.data;
            this.options = config.options;
        }
    });
    const canvas = { getContext: () => ({}) };
    return render(canvas, [], { x: 'tick', groups: [{ ...group, y: [`${group.name}_low`, group.name, `${group.name}_high`] }] });
}

/** What the datasets of a card of one band group are called. */
function labelsOf(group) {
    return chartOf(group).data.datasets.map(dataset => dataset.label);
}

/** What the legend of a card of one band group lists. */
function legendOf(group) {
    const chart = chartOf(group);
    const keeps = chart.options.plugins.legend.labels.filter;
    return chart.data.datasets
        .map((dataset, datasetIndex) => ({ text: dataset.label, datasetIndex }))
        .filter(item => keeps(item, chart.data))
        .map(item => item.text);
}

afterEach(() => vi.unstubAllGlobals());

describe('a band group', () => {
    test('is called by its label exactly as the metric gives it', () => {
        expect(labelsOf({ name: 'plugin_gene-shuffling', label: 'gene-shuffling' }))
            .toEqual(['_gene-shuffling Low-High_lower', 'gene-shuffling Low-High', 'gene-shuffling']);
    });

    test('has one entry in the legend, also where its label holds a hyphen', () => {
        expect(legendOf({ name: 'plugin_gene-shuffling', label: 'gene-shuffling' })).toEqual(['gene-shuffling']);
    });

    test('is called by its name made readable where it has no label', () => {
        expect(labelsOf({ name: 'cell_count' }))
            .toEqual(['_Cell Count Low-High_lower', 'Cell Count Low-High', 'Cell Count']);
    });
});
