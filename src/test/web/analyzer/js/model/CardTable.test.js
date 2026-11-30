import { describe, expect, test } from 'vitest';
import { intervalFor, tableOf } from '../../../../../main/web/analyzer/js/model/CardTable.js';

const series = (tickInterval) => ({ id: 'population', kind: 'TIME_SERIES', tickInterval });

describe('the tick interval a card asks for', () => {
    test('is the smallest multiple of the table interval that keeps the rows within the points', () => {
        // 1,000,000 ticks at 1000 are 1000 rows; 160 points need ranges of at least 6250 ticks
        expect(intervalFor(series(1000), 160, 0, 999_999)).toBe(7000);
        expect(Math.ceil(1_000_000 / 7000)).toBeLessThanOrEqual(160);
        expect(Math.ceil(1_000_000 / 6000)).toBeGreaterThan(160);
    });

    test('is absent where the rows as written are few enough', () => {
        expect(intervalFor(series(1000), 160, 10_000, 59_999)).toBeNull();
        expect(intervalFor(series(1000), 160, 0, 159_999)).toBeNull();
    });

    test('is twice the table interval one tick past what the rows as written can fill', () => {
        expect(intervalFor(series(1000), 160, 0, 160_000)).toBe(2000);
    });

    test('is absent for a table of events however long the stretch', () => {
        expect(intervalFor({ id: 'births', kind: 'EVENTS', tickInterval: 10 }, 20, 0, 1_000_000_000)).toBeNull();
    });

    test('is absent where the stretch is not known', () => {
        expect(intervalFor(series(1000), 160, null, null)).toBeNull();
    });

    test('refuses a table without a tick interval and a number of points that is none', () => {
        expect(() => intervalFor({ id: 'x', kind: 'TIME_SERIES' }, 160, 0, 10)).toThrow(/tick interval/);
        expect(() => intervalFor(series(1000), 0, 0, 10)).toThrow(/points/);
        expect(() => intervalFor({ id: 'x', kind: 'LEVELS', tickInterval: 1 }, 160, 0, 10)).toThrow(/kind/);
    });
});

describe('the table of a card', () => {
    const tables = [series(1000), { id: 'genome', kind: 'TIME_SERIES', tickInterval: 1000 }];

    test('is the table the card names', () => {
        expect(tableOf(tables, { id: 'genome_diversity', tableId: 'genome' }).id).toBe('genome');
        expect(tableOf(tables, { id: 'population', tableId: 'population' }).id).toBe('population');
    });

    test('is refused where the manifest lists none', () => {
        expect(() => tableOf(tables, { id: 'card', tableId: 'missing' })).toThrow(/missing/);
    });
});
