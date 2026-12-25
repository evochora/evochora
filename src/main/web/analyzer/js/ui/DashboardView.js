import { pageFor, pagesOf } from '../model/CardPages.js';
import * as MetricCardView from './MetricCardView.js';

/**
 * Dashboard View
 * 
 * Manages the main dashboard grid, creating and holding metric cards.
 * 
 * @module DashboardView
 */

let container = null;
let nav = null;

/** URL parameter that carries the group shown. */
const GROUP_PARAM = 'group';

/** Groups of the dashboard shown, one per page of the analyzer, in the order of the pages. */
let groups = [];
/** The group in view, one of {@code groups}, or null where none is shown. */
let activeGroup = null;
let onGroupChange = () => {};

/**
 * Initializes the dashboard view.
 */
export function init() {
    container = document.getElementById('dashboard-container');
    nav = document.getElementById('group-nav');
    if (!container) {
        console.error('[DashboardView] Dashboard container not found');
    }
    if (nav) {
        new ResizeObserver(fitNavigation).observe(nav);
        document.addEventListener('click', event => {
            if (!event.target.closest('.group-nav-more')) closeMenu();
        });
    }
}

/**
 * Sets the handler called after another group was brought into view.
 *
 * @param {function(string)} handler - Receives the id of the group now shown
 */
export function setOnGroupChange(handler) {
    onGroupChange = handler || (() => {});
}

/**
 * Clears the dashboard and creates metric cards from a manifest.
 *
 * The metrics are laid out on the pages {@link pagesOf} sorts them onto. Every group is a page of
 * its own, reached through the header, which lists the groups by their titles; a dashboard with a
 * single group has no navigation. The group shown first is the one the URL names.
 *
 * @param {Array<Object>} metrics - Metric manifest entries
 */
export function createCards(metrics) {
    if (!container) return;

    MetricCardView.reset();
    container.innerHTML = '';

    groups = pagesOf(metrics);
    groups.forEach(group => {
        const page = document.createElement('section');
        page.className = 'dashboard';
        page.dataset.group = group.id;
        group.metrics.forEach(metric => {
            page.appendChild(MetricCardView.create(metric));
            MetricCardView.getAllCards()[metric.id].group = group;
        });
        container.appendChild(page);
    });

    createNavigation();

    activeGroup = null;
    showGroup(pageFor(groups, new URLSearchParams(window.location.search).get(GROUP_PARAM)), false);
}

/**
 * Fills the header navigation with one item per group, followed by the menu that takes the items
 * the header has no room for.
 */
function createNavigation() {
    if (!nav) return;
    nav.innerHTML = '';
    nav.hidden = groups.length < 2;
    if (nav.hidden) return;

    const menu = document.createElement('div');
    menu.className = 'group-nav-menu';
    menu.hidden = true;

    groups.forEach(group => {
        [nav, menu].forEach(parent => {
            const item = document.createElement('button');
            item.className = 'group-nav-item';
            item.dataset.group = group.id;
            item.innerHTML = '<span class="group-nav-name"></span><span class="group-nav-count"></span>';
            item.querySelector('.group-nav-name').textContent = group.title;
            item.querySelector('.group-nav-count').textContent = group.metrics.length;
            item.addEventListener('click', () => {
                closeMenu();
                showGroup(group);
            });
            parent.appendChild(item);
        });
    });

    const more = document.createElement('button');
    more.className = 'group-nav-item group-nav-more';
    more.setAttribute('aria-haspopup', 'true');
    more.addEventListener('click', () => {
        menu.hidden = !menu.hidden;
    });
    nav.appendChild(more);
    nav.appendChild(menu);
}

/**
 * Shows as many groups in the header as fit and leaves the others to the menu. The menu button
 * carries the title of the group in view when that group is one of those left to the menu.
 */
function fitNavigation() {
    if (!nav || nav.hidden) return;
    const more = nav.querySelector('.group-nav-more');
    const menu = nav.querySelector('.group-nav-menu');
    const items = [...nav.querySelectorAll(':scope > .group-nav-item:not(.group-nav-more)')];
    const label = hiddenGroups => {
        const current = hiddenGroups.includes(activeGroup);
        more.textContent = `${current ? activeGroup.title : 'More'} \u25BE`;
        more.classList.toggle('active', current);
    };

    items.forEach(item => { item.hidden = false; });
    more.hidden = true;
    let shown = items.length;
    while (shown > 0 && nav.scrollWidth > nav.clientWidth) {
        shown--;
        items[shown].hidden = true;
        more.hidden = false;
        label(groups.slice(shown));
    }
    if (shown === items.length) closeMenu();
    menu.querySelectorAll('.group-nav-item').forEach((item, index) => {
        item.hidden = index < shown;
    });
}

/** Empties the header navigation, as when a message takes the place of the dashboard. */
function clearNavigation() {
    groups = [];
    activeGroup = null;
    if (nav) {
        nav.innerHTML = '';
        nav.hidden = true;
    }
}

/** Closes the menu of the groups the header has no room for. */
function closeMenu() {
    const menu = nav && nav.querySelector('.group-nav-menu');
    if (menu) menu.hidden = true;
}

/**
 * Brings a group into view and hides the others. The cards of a hidden group stay as they are, so
 * that coming back finds their resolution and scroll position unchanged.
 *
 * @param {CardPage} group - One of the groups of the dashboard shown
 * @param {boolean} [notify=true] - Whether the group change handler is called
 */
export function showGroup(group, notify = true) {
    if (!container || !groups.includes(group) || group === activeGroup) return;
    activeGroup = group;
    container.querySelectorAll('.dashboard').forEach(page => {
        page.hidden = page.dataset.group !== group.id;
    });
    if (nav) {
        nav.querySelectorAll('.group-nav-item:not(.group-nav-more)').forEach(item => {
            const current = item.dataset.group === group.id;
            item.classList.toggle('active', current);
            item.setAttribute('aria-current', current ? 'page' : 'false');
        });
        fitNavigation();
    }

    const url = new URL(window.location.href);
    const runId = url.searchParams.get('runId');
    url.searchParams.delete('runId');
    if (groups.length > 1) url.searchParams.set(GROUP_PARAM, group.id);
    else url.searchParams.delete(GROUP_PARAM);
    if (runId) url.searchParams.set('runId', runId);
    window.history.replaceState({}, '', url.toString());

    if (notify) onGroupChange(group.id);
}

/**
 * Gets the card instances of the group in view.
 *
 * @returns {Array<Object>} Card instances
 */
export function getActiveCards() {
    return Object.values(MetricCardView.getAllCards()).filter(card => card.group === activeGroup);
}

/**
 * Gets all metric card instances from the view.
 * 
 * @returns {Object<string, Object>} Map of metric ID to card instance
 */
export function getAllCards() {
    return MetricCardView.getAllCards();
}

/**
 * Displays a message in the dashboard area (e.g., loading, error).
 * 
 * @param {string} message
 * @param {boolean} [isError=false]
 */
export function showMessage(message, isError = false) {
    if (!container) return;
    clearNavigation();
    
    container.innerHTML = `
        <div class="message ${isError ? 'error' : ''}">${message}</div>
    `;
}

/**
 * Displays an empty state message (no data for run).
 */
export function showEmptyState(message) {
    if (!container) return;
    clearNavigation();
    
    container.innerHTML = `
        <div class="empty-state">
            <h2>No Data</h2>
            <p>${message}</p>
        </div>
    `;
}

