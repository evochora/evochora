import { describe, expect, test } from 'vitest';
import { derive } from '../../../../../main/web/analyzer/js/charts/MutationSuccessSeries.js';

/** A run with two entries of one plugin class and a birth handler from outside Evochora. */
const NAMES = ['plugin_mild-substitution', 'plugin_harsh-substitution', 'plugin_transposition'];
const CLASSES = ['unchanged', 'bodiless', 'no_event', 'multiple', ...NAMES];

const config = names => ({
    birthsMetric: 'births',
    variationClasses: CLASSES,
    groups: names.map(name => ({ name, label: name.replace('plugin_', ''), y: [`${name}_low`, name, `${name}_high`] }))
});

/** The births table as the card hands it over: one array of values per column. */
const table = births => ({
    births: {
        birth_tick: births.map(birth => birth.tick),
        parent_birth_tick: births.map(birth => birth.parentTick),
        organism_id: births.map(birth => birth.id),
        parent_id: births.map(birth => birth.parent),
        variation: births.map(birth => birth.variation)
    }
});

/** The last birth of the table, of which nothing is known yet; it only says how long judging takes. */
const LATEST = { tick: 1000, parentTick: 990, id: 90000, parent: 90001, variation: 1 };

let nextId = 1;

/**
 * Births of one class at tick 100, each from another parent. A birth that founds a line gets a
 * child and a grandchild whose class the config does not name, so that they count in no group.
 */
function births(variation, count, founding) {
    const rows = [];
    for (let index = 0; index < count; index++) {
        const [parent, id, child, grandchild] = [nextId++, nextId++, nextId++, nextId++];
        rows.push({ tick: 100, parentTick: 90, id, parent, variation });
        if (index < founding) {
            rows.push({ tick: 110, parentTick: 100, id: child, parent: id, variation: -1 });
            rows.push({ tick: 120, parentTick: 110, id: grandchild, parent: child, variation: -1 });
        }
    }
    return rows;
}

const firstWindow = (rows, names) => derive(table([...rows, LATEST]), config(names), { from: 0, to: 1000 }, 2)[0];

describe('the success of the mutations', () => {
    test('has a series for every group of the card, two entries of one plugin class and a foreign plugin alike', () => {
        const row = firstWindow([
            ...births(CLASSES.indexOf('unchanged'), 4, 2),
            ...births(CLASSES.indexOf(NAMES[0]), 4, 4),
            ...births(CLASSES.indexOf(NAMES[1]), 4, 1),
            ...births(CLASSES.indexOf(NAMES[2]), 4, 0)
        ], NAMES);

        expect(row.no_plugin_mutation).toBe(1);
        expect(row['plugin_mild-substitution']).toBeCloseTo(2);
        expect(row['plugin_harsh-substitution']).toBeCloseTo(0.5);
        expect(row['plugin_harsh-substitution_low']).toBeLessThan(0.5);
        expect(row['plugin_harsh-substitution_high']).toBeGreaterThan(0.5);
        expect(row.plugin_transposition).toBe(0);
        expect(row.plugin_transposition_high).toBeGreaterThan(0);
    });

    test('is held against the unchanged and the unexplained births together', () => {
        const row = firstWindow([
            ...births(CLASSES.indexOf('unchanged'), 2, 2),
            ...births(CLASSES.indexOf('no_event'), 2, 0),
            ...births(CLASSES.indexOf(NAMES[0]), 2, 1)
        ], NAMES);

        expect(row['plugin_mild-substitution']).toBeCloseTo(1);
    });

    test('leaves out the births the card names no group for', () => {
        const row = firstWindow([
            ...births(CLASSES.indexOf('unchanged'), 4, 2),
            ...births(CLASSES.indexOf('multiple'), 4, 4),
            ...births(CLASSES.indexOf(NAMES[1]), 4, 2)
        ], [NAMES[0]]);

        expect(row).toEqual({
            tick: 250,
            tooYoung: false,
            no_plugin_mutation: 1,
            'plugin_mild-substitution': null,
            'plugin_mild-substitution_low': null,
            'plugin_mild-substitution_high': null
        });
    });

    test('has no value for a window too young to be judged', () => {
        const rows = derive(table([...births(CLASSES.indexOf(NAMES[0]), 1, 1), LATEST]), config(NAMES),
            { from: 0, to: 2000 }, 2);

        expect(rows[1]).toMatchObject({ tooYoung: true, 'plugin_mild-substitution': null });
    });

    test('gives a run without a birth handler the control group alone', () => {
        const row = firstWindow(births(CLASSES.indexOf('unchanged'), 4, 2), []);

        expect(row).toEqual({ tick: 250, tooYoung: false, no_plugin_mutation: 1 });
    });
});
