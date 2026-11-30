/**
 * Analytics API Client
 *
 * Provides methods to interact with the Analytics backend endpoints.
 *
 * @module AnalyticsApi
 */

    const BASE_PATH = '/analyzer/api';

    /**
     * The error a failed response stands for. A 404 means the server holds nothing for what was
     * asked - no run, no such table, or no row in the asked ticks - and carries the code
     * 'NO_DATA', so that a caller can tell it from a failure.
     *
     * @param {Response} response - A response that is not OK
     * @returns {Promise<Error>} The error, with the server's text
     */
    async function responseError(response) {
        const text = await response.text();
        const error = new Error(`API Error ${response.status}: ${text || response.statusText}`);
        if (response.status === 404) {
            error.code = 'NO_DATA';
        }
        return error;
    }

    /**
     * Fetches JSON from an API endpoint.
     *
     * @param {string} path - API path (without base)
     * @returns {Promise<Object>} Parsed JSON response
     * @throws {Error} If response is not OK; with code 'NO_DATA' if the server holds nothing
     */
    async function fetchJson(path) {
        const response = await fetch(`${BASE_PATH}${path}`);
        if (!response.ok) {
            throw await responseError(response);
        }
        return await response.json();
    }

    /**
     * Lists all available run IDs.
     *
     * @returns {Promise<Array<{runId: string, label: string}>>} The runs, the newest first
     */
export async function listRuns() {
        return await fetchJson('/runs');
    }

    /**
     * Fetches the manifest for a specific run: its cards under {@code metrics}, and its tables,
     * each with its kind, its tick interval and its columns, under {@code tables}.
     *
     * @param {string} runId - Simulation run ID
 * @returns {Promise<{metrics: Array<Object>, tables: Array<Object>}>}
     */
export async function getManifest(runId) {
        return await fetchJson(`/manifest?runId=${encodeURIComponent(runId)}`);
    }

    /**
     * Asks how far a run has come: the first and the last tick it holds analytics for, over all of
     * its tables. One request for the run, which every card of the page draws its stretch from.
     *
     * @param {string} runId - Simulation run ID
     * @returns {Promise<{tickMin: ?number, tickMax: ?number}>} The ticks the run holds
     */
export async function fetchRunRange(runId) {
        return await fetchJson(`/run-range?runId=${encodeURIComponent(runId)}`);
    }

    /**
     * Fetches rows of a table as one Parquet file, as a Blob for client-side DuckDB WASM queries.
     *
     * With a tick interval the node cuts the ticks into tick ranges of that many ticks, counted
     * from {@code tickFrom}, and answers one row per range that holds a row; without one it
     * answers the rows as written.
     *
     * @param {string} table - The id of the table
     * @param {string} [runId] - Optional run ID. If not specified, server uses latest.
     * @param {?number} [interval=null] - Tick interval to read at, or null for the rows as written
     * @param {AbortSignal} [signal] - Optional abort signal
     * @param {number} [tickFrom] - Optional minimum tick (inclusive), where the tick ranges begin
     * @param {number} [tickTo] - Optional maximum tick (inclusive)
     * @returns {Promise<{blob: Blob, metadata: {rowCount: number, processTimeMs: number}}>}
     * @throws {Error} With code 'NO_DATA' if the run holds no such table or no row in the ticks
     */
export async function fetchParquetBlob(table, runId = null, interval = null, signal = null, tickFrom = null, tickTo = null) {
        let url = `${BASE_PATH}/parquet?table=${encodeURIComponent(table)}`;
        if (interval != null) {
            url += `&interval=${interval}`;
        }
        if (runId) {
            url += `&runId=${encodeURIComponent(runId)}`;
        }
        if (tickFrom != null) {
            url += `&tickFrom=${tickFrom}`;
        }
        if (tickTo != null) {
            url += `&tickTo=${tickTo}`;
        }

        const response = await fetch(url, signal ? { signal } : undefined);
        if (!response.ok) {
            throw await responseError(response);
        }

        // Extract metadata from response headers
        const metadata = {
            rowCount: parseInt(response.headers.get('X-Row-Count') || '0', 10),
            processTimeMs: parseInt(response.headers.get('X-Process-Time-Ms') || '0', 10)
        };

        const blob = await response.blob();
        return { blob, metadata };
}
