/**
 * The homepage of evochora.org: the runs of its Live Demo, the download of the latest release and
 * the published experiments, and the jump bar that marks the section in view.
 *
 * This module asks the node, GitHub and Zenodo, lets the model decide what there is to show, and
 * hands that to the views. Each part of the page is drawn as soon as its own answers are in.
 *
 * The homepage is served beside the node, not by it, and has to work while no node answers. It
 * therefore binds no module of the node into its own: the app switcher, which the node serves, is
 * loaded on its own, and without it the page lacks the switcher and nothing else.
 */

import { readLatestRelease } from './api/GitHubApi.js';
import { readMetadata, readOrganisms, readRuns, readTickRange } from './api/NodeApi.js';
import { readCommunityRecords, readVersionRecords } from './api/ZenodoApi.js';
import { describeEntry, hasTicks, longestEntry } from './model/Demo.js';
import { ZENODO_CONCEPT_RECORD, conceptDoi, describeDownload, systemOf, versionDoi } from './model/Download.js';
import { describeExperiments } from './model/Experiments.js';
import { sectionInView } from './model/JumpBar.js';
import { drawCards, drawDemo, keepCardClicks } from './ui/DemoView.js';
import { drawConceptDoi, drawDownload, drawVersionDoi } from './ui/DownloadView.js';
import { drawExperiments } from './ui/ExperimentsView.js';

const byId = id => document.getElementById(id);

// ── App switcher ──
const pageParams = new URLSearchParams(window.location.search);
Promise.all([
    import('/shared/app-switcher/AppSwitcher.js'),
    fetch('/shared/app-switcher/apps.json').then(response => response.json())
]).then(([{ AppSwitcher }, apps]) => {
    new AppSwitcher({
        element: byId('app-switcher-container'),
        apps,
        getState: () => ({ tick: pageParams.get('tick'), organism: pageParams.get('organism'), runId: pageParams.get('runId') })
    });
}).catch(e => console.error('Failed to initialize AppSwitcher:', e));

// ── Live Demo ──
async function readEntry(run) {
    const [metadata, tickRange] = await Promise.all([readMetadata(run.runId), readTickRange(run.runId)]);
    const organisms = hasTicks(tickRange) ? await readOrganisms(run.runId, tickRange.maxTick) : null;
    return describeEntry(run, metadata, tickRange, organisms);
}

// The cards of the two apps carry no link in the page, since an app opened without a run opens the
// newest one. They get their links once the node has answered: those of the longest run, which is
// the one to explore. A click before that is kept and followed then. Where the node does not
// answer or holds no run with ticks, the cards open nothing.
keepCardClicks(document);
readRuns().then(async listed => {
    const entries = listed && listed.length ? await Promise.all(listed.map(readEntry)) : null;
    drawDemo(byId('demo-runs'), entries);
    const longest = longestEntry(entries);
    drawCards(document, longest ? longest.links : []);
});

// ── Published experiments ──
readCommunityRecords().then(answer => drawExperiments(byId('exp-list'), describeExperiments(answer)));

// ── Download, and the DOIs to cite Evochora by ──
const citation = conceptDoi(ZENODO_CONCEPT_RECORD);
if (citation) drawConceptDoi(byId('cite-doi'), citation);

// The processor of the visitor's computer, which Chromium browsers name when asked and others do not
const architecture = navigator.userAgentData && navigator.userAgentData.getHighEntropyValues
    ? navigator.userAgentData.getHighEntropyValues(['architecture']).then(values => values.architecture || null, () => null)
    : Promise.resolve(null);

Promise.all([readLatestRelease(), architecture]).then(([release, processor]) => {
    const platform = (navigator.userAgentData && navigator.userAgentData.platform) || navigator.platform || '';
    const download = describeDownload(release, systemOf(platform, navigator.userAgent, processor));
    if (!download) return;
    drawDownload({ button: byId('dl-button'), notice: byId('dl-notice'), noticeSeparator: byId('dl-notice-sep'), version: byId('dl-version'), separator: byId('dl-version-sep'), others: byId('dl-other') }, download);
    if (citation) {
        readVersionRecords(ZENODO_CONCEPT_RECORD).then(answer => {
            const doi = versionDoi(answer, release.tag_name);
            if (doi) drawVersionDoi(byId('dl-doi'), doi);
        });
    }
});

// ── Jump bar ──
const jumps = [...document.querySelectorAll('#site-nav a')];
const sections = jumps.map(a => byId(a.getAttribute('href').slice(1)));

function markSectionInView() {
    const tops = sections.map(section => section ? section.getBoundingClientRect().top : null);
    const current = sectionInView(tops, { viewHeight: window.innerHeight, scrollY: window.scrollY, pageHeight: document.documentElement.scrollHeight });
    jumps.forEach((a, i) => a.classList.toggle('here', i === current));
}
window.addEventListener('scroll', markSectionInView, { passive: true });
window.addEventListener('resize', markSectionInView);
markSectionInView();
