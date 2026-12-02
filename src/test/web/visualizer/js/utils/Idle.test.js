import { describe, expect, test } from 'vitest';
import { whenIdle } from '../../../../../main/web/visualizer/js/utils/Idle.js';

/** A browser that records what it was asked to schedule, with or without a way to wait for idle time. */
const browser = ({ knowsIdle }) => {
    const asked = [];
    const host = { setTimeout: (task, ms) => asked.push({ by: 'setTimeout', task, ms }) };
    if (knowsIdle) {
        host.requestIdleCallback = (task, options) => asked.push({ by: 'requestIdleCallback', task, ms: options.timeout });
    }
    return { host, asked };
};

describe('a task that waits for an idle browser', () => {
    test('is handed to the browser with its latest time where the browser can wait for idle time', () => {
        const { host, asked } = browser({ knowsIdle: true });
        const task = () => {};
        whenIdle(task, 100, host);
        expect(asked).toEqual([{ by: 'requestIdleCallback', task, ms: 100 }]);
    });

    test('runs after its latest time in a browser that cannot wait for idle time', () => {
        const { host, asked } = browser({ knowsIdle: false });
        const task = () => {};
        whenIdle(task, 500, host);
        expect(asked).toEqual([{ by: 'setTimeout', task, ms: 500 }]);
    });

    test('runs in the browser the page lives in when none is named', async () => {
        const ran = await new Promise(resolve => whenIdle(() => resolve(true), 1));
        expect(ran).toBe(true);
    });
});
