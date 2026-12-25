import { describe, expect, test } from 'vitest';
import { pageFor, pagesOf } from '../../../../../main/web/analyzer/js/model/CardPages.js';

const card = (id, groupId, group) => ({ id, groupId, group });
/** A card on no page, as the node sends it: without the fields of the page. */
const stray = (id) => ({ id });
const summary = (pages) => pages.map(page => [page.id, page.title, page.metrics.map(metric => metric.id)]);

describe('the pages of the cards', () => {
    test('are told apart by the name of their entry and labelled with their title', () => {
        expect(summary(pagesOf([
            card('births', 'population', 'Population over time'),
            card('genome', 'evolution', 'Evolution'),
            card('deaths', 'population', 'Population over time'),
        ]))).toEqual([
            ['population', 'Population over time', ['births', 'deaths']],
            ['evolution', 'Evolution', ['genome']],
        ]);
    });

    test('stay two where two have the same title', () => {
        expect(summary(pagesOf([card('a', 'first', 'Same'), card('b', 'second', 'Same')]))).toEqual([
            ['first', 'Same', ['a']],
            ['second', 'Same', ['b']],
        ]);
    });

    test('end with the one of the cards that stand on none, whose value in the URL is empty', () => {
        expect(summary(pagesOf([stray('x'), card('a', 'first', 'First'), stray('y')]))).toEqual([
            ['first', 'First', ['a']],
            ['', 'Other', ['x', 'y']],
        ]);
    });

    test('keep an entry named other apart from the cards that stand on none', () => {
        expect(summary(pagesOf([stray('x'), card('a', 'other', 'Other')]))).toEqual([
            ['other', 'Other', ['a']],
            ['', 'Other', ['x']],
        ]);
    });

    test('are none where there are no cards', () => {
        expect(pagesOf([])).toEqual([]);
    });
});

describe('the page a value of the URL means', () => {
    const pages = pagesOf([card('a', 'first', 'First title'), card('b', 'second', 'Second title'), stray('x')]);

    test('is the page of that name', () => {
        expect(pageFor(pages, 'second').title).toBe('Second title');
    });

    test('is the page of the cards that stand on none for the empty value', () => {
        expect(pageFor(pages, '').title).toBe('Other');
    });

    test('is the first page where the URL names none or one that does not exist', () => {
        expect(pageFor(pages, null).id).toBe('first');
        expect(pageFor(pages, 'other').id).toBe('first');
        expect(pageFor(pages, 'second-title').id).toBe('first');
    });

    test('is the first page for the empty value where every card stands on a page', () => {
        expect(pageFor(pagesOf([card('a', 'first', 'First')]), '').id).toBe('first');
    });

    test('is none where there are no pages', () => {
        expect(pageFor([], 'first')).toBeUndefined();
    });
});
