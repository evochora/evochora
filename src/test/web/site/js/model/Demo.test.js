import { describe, expect, test } from 'vitest';
import { describeEntry, hasTicks, longestEntry, namingOf, samplingText } from '../../../../../../infrastructure/demo/site/js/model/Demo.js';

const RUN_ID = '20261120-20342916-f039496a-f0ca-48c9-a876-627026137174';

/** The run as the node lists it. */
const RUN = { runId: RUN_ID, label: '2026-11-20/20:34:29-7174' };

/** The metadata of a run as the node answers it. */
const metadata = (experiment, changes = {}) => ({
    environment: { shape: [2048, 1152], topology: 'TORUS' },
    samplingInterval: 10000,
    resolvedConfigJson: JSON.stringify(experiment === undefined ? {} : { metadata: { experiment } }),
    ...changes
});

const plain = text => ({ text, strong: false });
const strong = text => ({ text, strong: true });

describe('the ticks of a run', () => {
    test('are none without an answer or without a last tick', () => {
        expect(hasTicks(null)).toBe(false);
        expect(hasTicks({ minTick: null, maxTick: null })).toBe(false);
        expect(hasTicks({})).toBe(false);
        expect(hasTicks({ minTick: 0, maxTick: 0 })).toBe(true);
    });
});

describe('the title and the description of a run', () => {
    test('are the first line of its experiment name and the rest', () => {
        expect(namingOf(JSON.stringify({ metadata: { experiment: ' A long run \n A large population.\nSecond line. ' } })))
            .toEqual({ name: 'A long run', description: 'A large population.\nSecond line.' });
    });

    test('are a title alone for a name of one line', () => {
        expect(namingOf(JSON.stringify({ metadata: { experiment: 'Every tick of a sweep' } }))).toEqual({ name: 'Every tick of a sweep', description: '' });
    });

    test('are empty for a run its configuration calls unnamed, names nothing, or cannot be read', () => {
        const none = { name: '', description: '' };
        expect(namingOf(JSON.stringify({ metadata: { experiment: 'unnamed' } }))).toEqual(none);
        expect(namingOf(JSON.stringify({}))).toEqual(none);
        expect(namingOf('{')).toEqual(none);
    });

    test('are passed on as the configuration holds them, markup included', () => {
        expect(namingOf(JSON.stringify({ metadata: { experiment: 'Energy < entropy & more\nA <b>description</b>' } })))
            .toEqual({ name: 'Energy < entropy & more', description: 'A <b>description</b>' });
    });
});

describe('the sampling of a run', () => {
    test('says every tick where every tick was recorded', () => {
        expect(samplingText(1)).toBe('every tick recorded');
    });

    test('names the interval in groups of three', () => {
        expect(samplingText(10000)).toBe('every 10,000th tick recorded');
    });
});

describe('the entry of a run', () => {
    const ticks = { minTick: 0, maxTick: 2490000 };
    const organisms = { organisms: [], totalOrganismCount: 61600 };

    test('names the run, its environment, its ticks, its sampling and its births', () => {
        expect(describeEntry(RUN, metadata('A long run\nA large population.'), ticks, organisms)).toEqual({
            title: 'A long run',
            description: 'A large population.',
            facts: [
                [strong('2048 × 1152'), plain(' TORUS')],
                [strong('2,490,000'), plain(' ticks')],
                [plain('every 10,000th tick recorded')],
                [strong('61,600'), plain(' organisms born')]
            ],
            links: [
                { app: 'visualizer', label: 'Open in Visualizer', url: '/visualizer/?runId=' + RUN_ID + '&tick=1000000' },
                { app: 'analyzer', label: 'Open in Analyzer', url: '/analyzer/?runId=' + RUN_ID }
            ],
            recordedTicks: 2490000
        });
    });

    test('is titled by the label the node gives it where the run has no name', () => {
        expect(describeEntry(RUN, metadata(), ticks, organisms).title).toBe('Run 2026-11-20/20:34:29-7174');
        expect(describeEntry(RUN, metadata('unnamed'), ticks, organisms).title).toBe('Run 2026-11-20/20:34:29-7174');
    });

    test('names a fork by the stretch of its parent run it holds', () => {
        expect(describeEntry(RUN, metadata(), { minTick: 1000000, maxTick: 1200000 }, organisms).facts[1])
            .toEqual([plain('ticks '), strong('1,000,000 – 1,200,000')]);
    });

    test('of a run without metadata has a title, its ticks and births, and nothing of the metadata', () => {
        const entry = describeEntry(RUN, null, ticks, organisms);
        expect(entry.title).toBe('Run 2026-11-20/20:34:29-7174');
        expect(entry.description).toBe('');
        expect(entry.facts).toEqual([[strong('2,490,000'), plain(' ticks')], [strong('61,600'), plain(' organisms born')]]);
    });

    test('of a run without ticks names neither ticks nor births', () => {
        for (const range of [null, { minTick: null, maxTick: null }]) {
            expect(describeEntry(RUN, metadata(), range, organisms).facts).toEqual([[strong('2048 × 1152'), plain(' TORUS')], [plain('every 10,000th tick recorded')]]);
        }
    });

    test('names no births where the organisms of the last tick could not be read', () => {
        expect(describeEntry(RUN, metadata(), ticks, null).facts).toHaveLength(3);
    });

    test('names an environment without a topology by its size alone', () => {
        expect(describeEntry(RUN, metadata(undefined, { environment: { shape: [100, 100], topology: '' } }), null).facts[0]).toEqual([strong('100 × 100')]);
    });

    test('names no sampling where the metadata gives none', () => {
        expect(describeEntry(RUN, metadata(undefined, { samplingInterval: 0 }), null).facts).toEqual([[strong('2048 × 1152'), plain(' TORUS')]]);
    });

    test('opens the run by its encoded ID', () => {
        expect(describeEntry({ runId: 'a b&c', label: 'a b&c' }, null, null).links[0].url).toBe('/visualizer/?runId=a%20b%26c');
    });
});

describe('the links of an entry', () => {
    const ticks = { minTick: 0, maxTick: 2490000 };
    const born = totalOrganismCount => ({ organisms: [], totalOrganismCount });
    const urls = entry => entry.links.map(link => link.url);

    test('open a run that holds a population where it is under way, and in the analyzer', () => {
        expect(urls(describeEntry(RUN, metadata(), ticks, born(100)))).toEqual(['/visualizer/?runId=' + RUN_ID + '&tick=1000000', '/analyzer/?runId=' + RUN_ID]);
    });

    test('open a run that holds no population at its start, and not in the analyzer', () => {
        expect(urls(describeEntry(RUN, metadata(), ticks, born(99)))).toEqual(['/visualizer/?runId=' + RUN_ID]);
        expect(urls(describeEntry(RUN, metadata(), ticks, born(0)))).toEqual(['/visualizer/?runId=' + RUN_ID]);
    });

    test('open a run whose births are not known at its start, and in the analyzer', () => {
        const both = ['/visualizer/?runId=' + RUN_ID, '/analyzer/?runId=' + RUN_ID];
        expect(urls(describeEntry(RUN, metadata(), ticks, null))).toEqual(both);
        expect(urls(describeEntry(RUN, metadata(), null, born(61600)))).toEqual(both);
    });

    test('leave it to the visualizer to find the recorded tick nearest to the one a population is opened at', () => {
        const population = ['/visualizer/?runId=' + RUN_ID + '&tick=1000000', '/analyzer/?runId=' + RUN_ID];
        expect(urls(describeEntry(RUN, metadata(), { minTick: 0, maxTick: 990000 }, born(500)))).toEqual(population);
        expect(urls(describeEntry(RUN, metadata(), { minTick: 2000000, maxTick: 2100000 }, born(500)))).toEqual(population);
        expect(urls(describeEntry(RUN, null, ticks, born(500)))).toEqual(population);
    });
});

describe('the run the cards open', () => {
    const entry = (title, recordedTicks) => ({ title, recordedTicks });

    test('is the one that holds the longest stretch of ticks', () => {
        expect(longestEntry([entry('short', 249999), entry('long', 1083450000), entry('fork', 650000)]).title).toBe('long');
    });

    test('is the newest of several that hold the same stretch', () => {
        expect(longestEntry([entry('newer', 5000), entry('older', 5000)]).title).toBe('newer');
    });

    test('is none where no run has ticks or the node lists no run', () => {
        expect(longestEntry([entry('starting', null)])).toBeNull();
        expect(longestEntry([])).toBeNull();
        expect(longestEntry(null)).toBeNull();
    });

    test('holds the stretch a fork covers, not its last tick', () => {
        expect(describeEntry(RUN, metadata(), { minTick: 1000000, maxTick: 1200000 }, null).recordedTicks).toBe(200000);
        expect(describeEntry(RUN, metadata(), null, null).recordedTicks).toBeNull();
    });
});
