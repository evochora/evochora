/**
 * What a list of runs needs to be shown and walked through: the text shown for a run, the runs a
 * typed text leaves, and which entry the arrow keys reach next. The order of the runs is the one
 * the node lists them in.
 *
 * The functions here touch no page, so that the run switcher of every interface shows the same
 * list the same way.
 *
 * @module RunList
 */

/**
 * The text shown for a run: the label the node gives it in the list of runs.
 *
 * @param {Array<{runId: string, label: string}>} runs - The runs as the node lists them
 * @param {?string} runId - The run ID
 * @returns {string} The run's label where the list holds the run, otherwise the ID as it is
 */
export function labelOf(runs, runId) {
    if (!runId) return '(none)';
    const listed = (runs || []).find(run => run.runId === runId);
    return listed ? listed.label : runId;
}

/**
 * Keeps the runs whose ID contains the typed text, whatever its case.
 *
 * @param {Array<{runId: string}>} runs - The runs
 * @param {string} text - What was typed into the filter
 * @returns {Array<{runId: string}>} The runs the text leaves
 */
export function filterRuns(runs, text) {
    const term = (text || '').toLowerCase();
    return runs.filter(run => run.runId && run.runId.toLowerCase().includes(term));
}

/**
 * The entry an arrow key reaches from the marked one. The list is walked in a circle: past its end
 * comes its first entry, before its first its last.
 *
 * @param {number} marked - Index of the marked entry, or -1 where none is marked
 * @param {number} delta - +1 for the next entry, -1 for the one before
 * @param {number} count - How many entries the list holds
 * @returns {number} Index of the entry reached, or -1 for an empty list
 */
export function stepIndex(marked, delta, count) {
    if (count === 0) return -1;
    const next = marked + delta;
    if (next < 0) return count - 1;
    if (next >= count) return 0;
    return next;
}
