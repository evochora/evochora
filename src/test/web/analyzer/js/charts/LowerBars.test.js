import { describe, expect, test } from 'vitest';
import { build } from '../../../../../main/web/analyzer/js/charts/LowerBars.js';

const SPEC = { metric: 'failures', group: 'instruction', detail: 'reason', value: 'count', bucketSize: 'bucket_size' };

describe('the lower bars', () => {
    test('count their buckets from the first tick of the chart, not from tick 0', () => {
        // The card's stretch begins at tick 250, so its windows of 100 ticks begin at 250 and 350
        const data = [{ tick: 250, bucket_size: 100 }, { tick: 350, bucket_size: 100 }];
        const failures = [
            { tick: 250, instruction: 'ADD', reason: 'r', count: 1 },
            { tick: 340, instruction: 'ADD', reason: 'r', count: 2 },
            { tick: 360, instruction: 'ADD', reason: 'r', count: 4 }
        ];

        const [segment] = build(data, 'tick', { failures }, SPEC);

        expect(segment.values).toEqual([3, 4]);
    });
});
