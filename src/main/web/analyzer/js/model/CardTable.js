/**
 * How a card reads its table: which table of the manifest it draws, and at which tick interval it
 * asks for the rows.
 *
 * @module CardTable
 */

/**
 * The table a card draws: the one the card names under {@code tableId}.
 *
 * @param {Array<Object>} tables - The tables of the manifest
 * @param {Object} card - The card's manifest entry
 * @returns {Object} The table's manifest entry
 * @throws {Error} If the manifest lists no such table; the node describes a card together with its
 *         table, so this is a defect
 */
export function tableOf(tables, card) {
    const id = card.tableId;
    const table = (tables || []).find(candidate => candidate.id === id);
    if (!table) {
        throw new Error(`The manifest lists no table '${id}' for the card '${card.id}'`);
    }
    return table;
}

/**
 * The tick interval a card asks the node for, so that the stretch it shows arrives as no more
 * rows than it draws points.
 *
 * The node cuts the stretch into tick ranges of the asked interval, counted from its first tick,
 * and answers one row per range. The interval is the smallest multiple of the table's own
 * {@code tickInterval} whose ranges over the stretch are at most {@code points}. Where that is the
 * table's own interval, the rows as written are already few enough, and the card asks for them
 * without an interval. A table of kind {@code EVENTS} is always read as written: a selection of
 * its events is not a coarser picture of them but a different set. So is a stretch that is not
 * known, as for a run that has no row yet.
 *
 * @param {{kind: string, tickInterval: number}} table - The table's manifest entry
 * @param {number} points - The most rows the card draws
 * @param {?number} from - First tick of the stretch, or null where none is known
 * @param {?number} to - Last tick of the stretch, or null where none is known
 * @returns {?number} The interval to ask for, or null for the rows as written
 * @throws {Error} If the table states no positive tick interval or an unknown kind, or if
 *         {@code points} is not a positive whole number
 */
export function intervalFor(table, points, from, to) {
    if (!(Number.isInteger(table.tickInterval) && table.tickInterval > 0)) {
        throw new Error(`Table '${table.id}' states no positive tick interval: ${table.tickInterval}`);
    }
    if (table.kind !== 'TIME_SERIES' && table.kind !== 'EVENTS') {
        throw new Error(`Table '${table.id}' is of an unknown kind: ${table.kind}`);
    }
    if (!(Number.isInteger(points) && points > 0)) {
        throw new Error(`A card draws a positive whole number of points, not ${points}`);
    }
    if (table.kind === 'EVENTS' || from == null || to == null) {
        return null;
    }
    const ticks = to - from + 1;
    const multiple = Math.max(1, Math.ceil(ticks / (points * table.tickInterval)));
    return multiple === 1 ? null : multiple * table.tickInterval;
}
