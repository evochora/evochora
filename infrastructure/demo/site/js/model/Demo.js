/**
 * The entries of the Live Demo: one per run of the node, worked out from what the node answers.
 *
 * Everything here takes data and gives data: it reads neither the node nor the page. The experiment
 * name of a run gives the title of its entry and, after its first line break, the description.
 *
 * @module Demo
 */

/**
 * Writes a whole number in groups of three.
 *
 * @param {number} value
 * @returns {string}
 */
const groupDigits = value => String(value).replace(/\B(?=(\d{3})+(?!\d))/g, ',');

/** The name a run carries when its configuration gives it none */
const UNNAMED = 'unnamed';

/** The births from which a run is taken to hold a population, one the charts of the analyzer have something to show of */
const POPULATION_BIRTHS = 100;

/**
 * The tick at which the visualizer is asked to open a run that holds a population. In the long run
 * of the Live Demo the population is still spreading at this tick, and the lineages of all its
 * ancestors are alive. Where a run did not record the tick, the visualizer opens the recorded tick
 * nearest to it.
 */
const POPULATION_TICK = 1000000;

/**
 * Tells whether a run has recorded ticks.
 *
 * @param {{maxTick?: number|null}|null} tickRange
 * @returns {boolean}
 */
export function hasTicks(tickRange) {
    return !!tickRange && tickRange.maxTick !== null && tickRange.maxTick !== undefined;
}

/**
 * The title and the description a run was given in its configuration.
 *
 * @param {string} resolvedConfigJson - The configuration of the run as the node answers it
 * @returns {{name: string, description: string}} Both empty for a run without a readable
 *     configuration and for a run its configuration calls unnamed
 */
export function namingOf(resolvedConfigJson) {
    let experiment;
    try {
        experiment = (JSON.parse(resolvedConfigJson).metadata || {}).experiment;
    } catch (e) {
        return { name: '', description: '' };
    }
    const text = experiment === UNNAMED ? '' : String(experiment || '');
    const cut = text.indexOf('\n');
    return cut < 0 ? { name: text.trim(), description: '' } : { name: text.slice(0, cut).trim(), description: text.slice(cut + 1).trim() };
}

/**
 * How often a run recorded a tick, as the entry writes it.
 *
 * @param {number} sampling - A run records every n-th tick
 * @returns {string}
 */
export function samplingText(sampling) {
    return sampling === 1 ? 'every tick recorded' : 'every ' + groupDigits(sampling) + 'th tick recorded';
}

const plain = text => ({ text, strong: false });
const strong = text => ({ text, strong: true });

/**
 * The facts of an entry, each a short line of parts, the values among them emphasised. A fact
 * that is not known is left out.
 *
 * @param {object|null} metadata - The metadata of the run, or null where the node has none
 * @param {{minTick: number, maxTick: number}|null} tickRange - The recorded ticks, or null where
 *     there are none
 * @param {{totalOrganismCount: number}|null} organisms - The organisms of the last recorded tick,
 *     or null where they could not be read
 * @returns {Array<Array<{text: string, strong: boolean}>>}
 */
function factsOf(metadata, tickRange, organisms) {
    const facts = [];
    if (metadata) {
        const size = metadata.environment.shape.join(' × ');
        const topology = metadata.environment.topology;
        if (size) facts.push(topology ? [strong(size), plain(' ' + topology)] : [strong(size)]);
    }
    // A fork holds a stretch of its parent run: its first tick is not 0, and it is named by that stretch
    if (tickRange) {
        facts.push(tickRange.minTick > 0
            ? [plain('ticks '), strong(groupDigits(tickRange.minTick) + ' – ' + groupDigits(tickRange.maxTick))]
            : [strong(groupDigits(tickRange.maxTick)), plain(' ticks')]);
    }
    if (metadata && metadata.samplingInterval) facts.push([plain(samplingText(metadata.samplingInterval))]);
    if (organisms && organisms.totalOrganismCount !== null && organisms.totalOrganismCount !== undefined) {
        facts.push([strong(groupDigits(organisms.totalOrganismCount)), plain(' organisms born')]);
    }
    return facts;
}

/**
 * Tells whether a run holds a population.
 *
 * @param {{totalOrganismCount: number}|null} organisms - The organisms of the last recorded tick
 * @returns {boolean|null} Null where the births of the run are not known
 */
function holdsPopulation(organisms) {
    const births = organisms ? organisms.totalOrganismCount : null;
    return births === null || births === undefined ? null : births >= POPULATION_BIRTHS;
}

/**
 * Describes the entry of a run.
 *
 * A run that holds a population is one to explore: the visualizer opens it where the population
 * is under way, and the analyzer has charts of it. A run that holds none is one to step through:
 * the visualizer opens it at its start, and the entry does not open it in the analyzer. Where the
 * births of a run are not known, the entry opens it in both, the visualizer at its start.
 *
 * @param {{runId: string, label: string}} run - The run as the node lists it
 * @param {object|null} metadata - What the run recorded about itself, or null where the node has none
 * @param {{minTick: number|null, maxTick: number|null}|null} tickRange - What the node answers
 *     for the recorded ticks
 * @param {{totalOrganismCount: number}|null} [organisms] - The organisms of the last recorded tick
 * @returns {{title: string, description: string, facts: Array<Array<{text: string, strong: boolean}>>,
 *     links: Array<{app: string, label: string, url: string}>, recordedTicks: number|null}} A run
 *     without a name is titled by the label the node gives it; the description is HTML as the
 *     configuration of the run holds it, and empty where there is none; recordedTicks is the
 *     stretch of ticks the run holds, and null for a run without ticks
 */
export function describeEntry(run, metadata, tickRange, organisms = null) {
    const { name, description } = metadata ? namingOf(metadata.resolvedConfigJson) : { name: '', description: '' };
    const ticks = hasTicks(tickRange) ? tickRange : null;
    const population = ticks ? holdsPopulation(organisms) : null;
    const query = '?runId=' + encodeURIComponent(run.runId);
    const links = [{ app: 'visualizer', label: 'Open in Visualizer', url: '/visualizer/' + query + (population ? '&tick=' + POPULATION_TICK : '') }];
    if (population !== false) links.push({ app: 'analyzer', label: 'Open in Analyzer', url: '/analyzer/' + query });
    return {
        title: name || 'Run ' + run.label,
        description,
        facts: factsOf(metadata, ticks, ticks ? organisms : null),
        links,
        recordedTicks: ticks ? ticks.maxTick - ticks.minTick : null
    };
}

/**
 * Chooses the run the cards of the two apps open: the one that holds the longest stretch of ticks.
 *
 * @param {Array<{recordedTicks: number|null}>|null} entries - The entries of the runs, the newest first
 * @returns {object|null} The entry of that run, the newest of several that hold the same stretch,
 *     or null where no run has ticks
 */
export function longestEntry(entries) {
    return (entries || []).reduce((longest, entry) =>
        entry.recordedTicks !== null && (!longest || entry.recordedTicks > longest.recordedTicks) ? entry : longest, null);
}
