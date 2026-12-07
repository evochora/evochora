/**
 * Draws the Live Demo: one entry per run as the model describes it, or the line that stands in
 * place of the entries while the node has no run.
 *
 * @module DemoView
 */

import { element, link } from './Element.js';

function fact(parts) {
    return element('span', {}, parts.map(part => part.strong ? element('b', { text: part.text }) : part.text));
}

function entry({ title, description, facts, links }) {
    const text = element('div', {}, [element('div', { className: 'demo-name', text: title })]);
    if (description) {
        // HTML, so that it can link into the run: whoever runs this node wrote it into the
        // configuration of the run, and nobody else can start a run on it
        const about = element('p', { className: 'demo-desc' });
        about.innerHTML = description;
        text.append(about);
    }
    text.append(element('div', { className: 'demo-facts' }, facts.map(fact)));
    const open = element('div', { className: 'demo-open' }, links.map(target => link(target.url, [target.label], { className: 'btn-secondary' })));
    return element('div', { className: 'demo-run' }, [text, open]);
}

/**
 * @param {HTMLElement} box
 * @param {Array<object>|null} entries - The entries of the runs, or null where the node lists none
 */
export function drawDemo(box, entries) {
    if (!entries || !entries.length) {
        box.replaceChildren(element('p', { className: 'demo-none', text: 'No simulation runs are available at the moment.' }));
        return;
    }
    box.replaceChildren(...entries.map(entry));
}

/** The links of the cards of the two apps, which the page writes without a target */
const CARD_LINKS = 'a[data-opens]';

/**
 * Keeps a click on a card that has no target yet: the links of its app are marked as awaited, so
 * that the card shows it is waiting, until {@link drawCards} follows the click or lets it go. Of
 * several such clicks the last one counts.
 *
 * @param {ParentNode} page
 */
export function keepCardClicks(page) {
    const cards = [...page.querySelectorAll(CARD_LINKS)];
    cards.forEach(card => card.addEventListener('click', () => {
        if (card.hasAttribute('href')) return;
        cards.forEach(other => other.classList.toggle('awaited', other.dataset.opens === card.dataset.opens));
    }));
}

/**
 * Points the cards of the two apps at a run: every link of the page that opens an app opens it as
 * the entry of that run does, and a link whose app the entry does not open stays without a target.
 * A click that was kept for a card is followed where the card has a target now, and let go where
 * it has none.
 *
 * @param {ParentNode} page
 * @param {Array<{app: string, url: string}>} links - The links of the entry, none where there is
 *     no run to open
 */
export function drawCards(page, links) {
    links.forEach(target => page.querySelectorAll('a[data-opens="' + target.app + '"]').forEach(card => { card.href = target.url; }));
    const awaited = [...page.querySelectorAll(CARD_LINKS + '.awaited')];
    awaited.forEach(card => card.classList.remove('awaited'));
    if (awaited.length && awaited[0].hasAttribute('href')) awaited[0].click();
}
