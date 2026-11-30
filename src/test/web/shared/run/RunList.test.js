import { describe, expect, test } from 'vitest';
import { filterRuns, labelOf, stepIndex } from '../../../../main/web/shared/run/RunList.js';

const RUN = '20261125-03243700-9efb39ab-290a-4398-8c50-fce57195ae42';

describe('the text shown for a run', () => {
    const runs = [{ runId: RUN, label: '2026-11-25/03:24:37-ae42' }];

    test('is the label the node gives it', () => {
        expect(labelOf(runs, RUN)).toBe('2026-11-25/03:24:37-ae42');
    });

    test('is the ID as it is where the list does not hold the run', () => {
        expect(labelOf(runs, 'a-run-not-listed')).toBe('a-run-not-listed');
    });

    test('says so where there is no run', () => {
        expect(labelOf(runs, null)).toBe('(none)');
    });
});

describe('the runs a typed text leaves', () => {
    const runs = [{ runId: '20261125-ABCD' }, { runId: '20261126-efgh' }, { runId: '' }];

    test('are those whose ID contains it, whatever its case', () => {
        expect(filterRuns(runs, 'abcd').map(run => run.runId)).toEqual(['20261125-ABCD']);
        expect(filterRuns(runs, 'EFG').map(run => run.runId)).toEqual(['20261126-efgh']);
    });

    test('are all runs with an ID where nothing is typed', () => {
        expect(filterRuns(runs, '')).toHaveLength(2);
    });
});

describe('the entry an arrow key reaches', () => {
    test('is the first from no marked entry going down, the last going up', () => {
        expect(stepIndex(-1, 1, 3)).toBe(0);
        expect(stepIndex(-1, -1, 3)).toBe(2);
    });

    test('is the neighbour of the marked one', () => {
        expect(stepIndex(0, 1, 3)).toBe(1);
        expect(stepIndex(2, -1, 3)).toBe(1);
    });

    test('goes round past either end', () => {
        expect(stepIndex(2, 1, 3)).toBe(0);
        expect(stepIndex(0, -1, 3)).toBe(2);
    });

    test('is none in an empty list', () => {
        expect(stepIndex(-1, 1, 0)).toBe(-1);
    });
});
