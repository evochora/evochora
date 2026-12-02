/**
 * Work that can wait until the browser has nothing more urgent to do.
 *
 * @module Idle
 */

/**
 * Runs a task once the browser is idle, and at the latest after the given time. A browser that
 * cannot say when it is idle, as Safari cannot, runs the task after that time.
 *
 * @param {function(): void} task - What to run.
 * @param {number} latestMs - The milliseconds after which the task runs even in a busy browser.
 * @param {{requestIdleCallback?: Function, setTimeout: Function}} [host=globalThis] - Where the
 *        browser's scheduling functions are found.
 */
export function whenIdle(task, latestMs, host = globalThis) {
    if (typeof host.requestIdleCallback === 'function') {
        host.requestIdleCallback(task, { timeout: latestMs });
    } else {
        host.setTimeout(task, latestMs);
    }
}
