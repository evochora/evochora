/**
 * Which pages the analyzer has: the cards of each, its title and the value it has in the URL.
 *
 * @module CardPages
 */

/** Title of the page that holds the cards standing on no configured page. */
const UNGROUPED_TITLE = 'Other';

/**
 * A page of the analyzer.
 *
 * @typedef {Object} CardPage
 * @property {string} id - What identifies the page, and its value in the URL: the name of its
 *           entry in the configuration, or the empty string for the page of the cards that stand
 *           on no configured page. The node refuses an entry without a name, so no entry can take
 *           the place of that page
 * @property {string} title - What the reader sees as the name of the page; two pages may have the
 *           same
 * @property {Array<Object>} metrics - Manifest entries of its cards, in the order of the manifest
 */

/**
 * Sorts the cards onto their pages.
 *
 * The pages stand in the order the cards first name them in. The page of the cards that stand on
 * no configured page comes last, and there is one only where there are such cards.
 *
 * @param {Array<Object>} metrics - Manifest entries of the cards
 * @returns {Array<CardPage>} The pages, each with at least one card
 */
export function pagesOf(metrics) {
    const pages = new Map();
    const ungrouped = { id: '', title: UNGROUPED_TITLE, metrics: [] };
    metrics.forEach(metric => {
        if (metric.groupId == null) {
            ungrouped.metrics.push(metric);
            return;
        }
        if (!pages.has(metric.groupId)) {
            pages.set(metric.groupId, { id: metric.groupId, title: metric.group, metrics: [] });
        }
        pages.get(metric.groupId).metrics.push(metric);
    });
    return ungrouped.metrics.length > 0 ? [...pages.values(), ungrouped] : [...pages.values()];
}

/**
 * The page a value of the URL means.
 *
 * @param {Array<CardPage>} pages - The pages, as {@link pagesOf} returns them
 * @param {?string} value - The value in the URL, or null where the URL names no page
 * @returns {CardPage|undefined} The page of that value; the first page where the URL names none or
 *          one that does not exist; undefined where there are no pages
 */
export function pageFor(pages, value) {
    return pages.find(page => page.id === value) || pages[0];
}
