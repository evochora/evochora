import * as BirthLines from './BirthLines.js';

/**
 * Mutation Success Series
 *
 * Derives what a mutation was worth: how often a birth that a given plugin changed founds a line
 * that goes on, held against the births no mutation plugin touched.
 *
 * Those untouched births are the control group - the classes `unchanged` and `no_event` together,
 * a genome the copier handed on as it was or changed by itself. They are what the run does without
 * a plugin, so the card draws them as a straight 1 and every plugin as its odds divided by theirs. A
 * plugin that stays far below 1 is a cliff: its mutations are made and the lines they make end.
 *
 * The visualization config names under `groups` the classes held against them, one for each plugin
 * of the run that acts on newborns. Births without a body are left out, since nothing was handed
 * over; births changed by two plugins at once have no group, because what would be measured is not
 * one mutation.
 *
 * The windows are as wide as the rarest class needs: a point stands on a few hundred births or it
 * stands on nothing.
 *
 * It reads the births table whose metric id the visualization config names under `birthsMetric`,
 * one row per birth, and resolves the classes of those births through `variationClasses`.
 *
 * @module MutationSuccessSeries
 */

/** The series the groups are measured against, constant 1. */
const CONTROL_SERIES = 'no_plugin_mutation';

/** What the keys beside a group's own carry: the ends of the range around its value. */
const LOW_SUFFIX = '_low';
const HIGH_SUFFIX = '_high';

/** How many standard errors the drawn range reaches on each side. */
const SPREAD_SIGMA = 1.96;

/** The share of the outcomes each end of the range cuts off, which those standard errors leave. */
const SPREAD_TAIL = 0.025;

/** The classes that form the control group: no mutation plugin touched these births. */
const CONTROL_CLASSES = ['unchanged', 'no_event'];

/** How many windows the card is cut into where it is given no number of points. */
const DEFAULT_WINDOWS = 40;

/**
 * Maps every class of a birth to the group it counts in.
 *
 * @param {Object<string, number>} classes - The index of every class the card names
 * @param {number} classCount - How many classes there are
 * @param {Array<string>} names - The classes held against the control group, in the card's order
 * @returns {Int32Array} Per class the index of its group, -1 for a class the card leaves out
 */
function groupsByClass(classes, classCount, names) {
    const groups = new Int32Array(classCount).fill(-1);
    for (const name of CONTROL_CLASSES) {
        groups[classes[name]] = 0;
    }
    names.forEach((name, index) => {
        groups[classes[name]] = index + 1;
    });
    return groups;
}

/**
 * How far the drawn value could be off, as the factor between it and each end of its range.
 *
 * Both sides of the ratio are shares of births that founded a line, and a share is the less certain
 * the fewer births it rests on. The uncertainty of the ratio follows from both, taken on the
 * logarithm where the two add, and comes back as the factor the value is divided and multiplied by.
 * A window whose group founded no line at all has no such factor - a zero cannot be multiplied into
 * a range - and gets its range from {@link ceilingWithoutSuccess} instead.
 *
 * @param {number} rate - Share of the group's births that founded a line
 * @param {number} births - The group's births in the window, each parent counted once
 * @param {number} controlRate - The same share among the births no plugin touched
 * @param {number} controlBirths - Those births, counted the same way
 * @returns {number|null} The factor to the lower end, or null where there is none
 */
function spread(rate, births, controlRate, controlBirths) {
    if (!(rate > 0) || !(controlRate > 0) || !(births > 0) || !(controlBirths > 0)) {
        return null;
    }
    const variance = (1 - rate) / (births * rate) + (1 - controlRate) / (controlBirths * controlRate);
    return Math.exp(-SPREAD_SIGMA * Math.sqrt(variance));
}

/**
 * How high the value could still stand where a group founded no line at all in a window.
 *
 * A share of zero is an observation, not a certainty: it rests on the births of that window, and a
 * few of them leave almost everything open while many of them leave little. The ceiling is the
 * highest share that would still leave all these births without a line as often as the end of a
 * range is allowed to happen - exactly, so that a window of four births is not read through an
 * approximation made for large numbers. It is held against the lowest the control rate could be,
 * so that the uncertainty of both sides stands in it the way it does in every other range here.
 *
 * The ceiling is the upper end of a range whose lower end is the observed zero, and it errs on the
 * wide side: the two ends are taken at the same share of the outcomes, which together cut off a
 * little more than the range of a window that founded lines.
 *
 * @param {number} births - The group's births in the window, each parent counted once
 * @param {number} controlRate - Share of the births no plugin touched that founded a line
 * @param {number} controlBirths - Those births, counted the same way
 * @returns {number|null} The upper end of the range, or null where there is nothing to hold it
 *          against
 */
function ceilingWithoutSuccess(births, controlRate, controlBirths) {
    if (!(births > 0) || !(controlRate > 0) || !(controlBirths > 0)) {
        return null;
    }
    const highestRate = 1 - Math.pow(SPREAD_TAIL, 1 / births);
    const controlVariance = (1 - controlRate) / (controlBirths * controlRate);
    const lowestControlRate = controlRate * Math.exp(-SPREAD_SIGMA * Math.sqrt(controlVariance));
    return highestRate / lowestControlRate;
}

/**
 * Counts, per window and group, the births and the ones that founded a line, each parent with
 * weight one per group and window however many children it had there.
 *
 * @param {BirthLines.BirthTable} table - The births
 * @param {Int32Array} groups - Per class the index of its group, -1 where the card leaves it out
 * @param {number} groupCount - How many groups there are, the control group included
 * @param {Set<number>} succeeded - The organisms that founded a line
 * @param {number} from - The first tick the card shows
 * @param {number} to - The first tick beyond what it shows
 * @param {number} width - The width of one window
 * @param {number} windows - How many windows the run is cut into
 * @returns {{births: Float64Array, founded: Float64Array}} The weighted counts, group by group and
 *          window by window, each parent counted once per group and window; the control group
 *          comes first
 */
function countByWindow(table, groups, groupCount, succeeded, from, to, width, windows) {
    const counted = birth => table.birthTick[birth] >= from && table.birthTick[birth] < to
        && groups[table.variation[birth]] >= 0;
    const cellOf = birth => groups[table.variation[birth]] * windows
        + BirthLines.windowOf(table.birthTick[birth], from, width, windows);
    const keyOf = (birth, cell) => table.parentId[birth] * groupCount * windows + cell;

    const perParent = new Map();
    for (let index = 0; index < table.count; index++) {
        if (counted(index)) {
            const key = keyOf(index, cellOf(index));
            perParent.set(key, (perParent.get(key) || 0) + 1);
        }
    }

    const births = new Float64Array(groupCount * windows);
    const founded = new Float64Array(groupCount * windows);
    for (let index = 0; index < table.count; index++) {
        if (!counted(index)) {
            continue;
        }
        const cell = cellOf(index);
        const weight = 1 / perParent.get(keyOf(index, cell));
        births[cell] += weight;
        if (succeeded.has(table.organismId[index])) {
            founded[cell] += weight;
        }
    }
    return { births, founded };
}

/**
 * Derives the rows of the mutation success card from the births table.
 *
 * Each window is drawn at its middle tick. A group whose window carries too few weighted births is
 * left out of it, and so is every group of a window whose control group founded no line at all:
 * there is then nothing to be measured against.
 *
 * @param {Object<string, Object<string, ArrayLike<*>>>|null} companion - The companions' columns
 * @param {Object} config - Visualization config naming the births metric, the classes and the groups
 * @param {{from: number, to: number}|null} window - The ticks the card shows, or null for all
 * @param {number} points - How many windows to cut the shown ticks into
 * @returns {Array<Object>} One row per window, or an empty list where there is nothing to draw
 */
export function derive(companion, config, window, points) {
    const table = BirthLines.readBirths(companion, config);
    const names = config.groups.map(group => group.name);
    const classes = BirthLines.classIndices(config, [...CONTROL_CLASSES, ...names, 'bodiless']);
    if (!table || !classes) {
        return [];
    }

    const firstChild = BirthLines.firstChildren(table, classes.bodiless);
    const succeeded = BirthLines.succeedingParents(table, firstChild, classes.bodiless);
    const censorFrom = BirthLines.censorFrom(table, firstChild);
    if (censorFrom <= table.first) {
        return [];
    }

    // The card covers the ticks the window names, the same ones every other card covers: a window
    // whose births are too young to judge carries no value rather than shortening the axis
    const from = window?.from ?? table.first;
    const to = window?.to ?? table.last;
    if (!(to > from)) {
        return [];
    }

    // The resolution says how fine the card is cut. A window carrying too few births is drawn
    // empty rather than made wider: which resolution fits the card is the card's business, not
    // the data's
    const windows = Math.max(2, Math.round(points || DEFAULT_WINDOWS));
    const classCount = config.variationClasses.length;
    const width = (to - from) / windows;
    const counts = countByWindow(table, groupsByClass(classes, classCount, names), names.length + 1,
        succeeded, from, Math.min(to, censorFrom), width, windows);

    const rows = [];
    for (let index = 0; index < windows; index++) {
        const tick = Math.round(from + (index + 0.5) * width);
        // A window past the point where a birth could have grandchildren is not empty by accident
        const row = { tick, tooYoung: tick >= censorFrom };
        row[CONTROL_SERIES] = 1;
        if (tick >= censorFrom) {
            names.forEach(name => {
                row[name] = null;
                row[name + LOW_SUFFIX] = null;
                row[name + HIGH_SUFFIX] = null;
            });
            rows.push(row);
            continue;
        }
        const controlBirths = counts.births[index];
        const controlFounded = counts.founded[index];
        const controlOdds = controlFounded > 0 ? controlFounded / controlBirths : null;
        const controlRate = controlOdds;
        // Every group the window holds gets its value and the range it could as well be. The range
        // is what makes a fine window readable: where two groups overlap, this window says nothing
        // about their difference
        names.forEach((name, group) => {
            const cell = (group + 1) * windows + index;
            const births = counts.births[cell];
            const value = controlOdds !== null && births > 0
                ? (counts.founded[cell] / births) / controlOdds : null;
            const range = value === null ? null
                : spread(counts.founded[cell] / births, births, controlRate, controlBirths);
            // A group that founded no line in its window stands at zero, and the births it stands on
            // say how far above zero the truth could still be. Without that ceiling the point would
            // be drawn bare, which reads as a number beyond doubt
            const ceiling = value === 0
                ? ceilingWithoutSuccess(births, controlRate, controlBirths) : null;
            row[name] = value;
            row[name + LOW_SUFFIX] = range ? value * range : (ceiling === null ? null : 0);
            row[name + HIGH_SUFFIX] = range ? value / range : ceiling;
        });
        rows.push(row);
    }
    return rows;
}
