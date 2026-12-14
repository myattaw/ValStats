import { API_BASE_URL } from "../components/Match/utils/matchUtils";

/**
 * Retries idempotent API reads that fail for transient reasons: Lambda
 * throttling surfaces from API Gateway as 503/429, and brief upstream hiccups
 * as 502/504. Writes (POST etc.) and other origins are never retried.
 */
const RETRYABLE_STATUS = new Set([429, 502, 503, 504]);
const RETRY_DELAYS_MS = [400, 1200, 2500];

function isApiGet(input: RequestInfo | URL, init?: RequestInit) {
    const method = (init?.method ?? (input instanceof Request ? input.method : "GET")).toUpperCase();
    if (method !== "GET") return false;
    const url = input instanceof Request ? input.url : String(input);
    const absolute = new URL(url, window.location.href).href;
    const apiBase = new URL(API_BASE_URL, window.location.href).href;
    return absolute.startsWith(apiBase);
}

function wait(ms: number, signal?: AbortSignal | null) {
    return new Promise<void>((resolve, reject) => {
        if (signal?.aborted) return reject(signal.reason);
        const timer = window.setTimeout(resolve, ms + Math.random() * ms * 0.5);
        signal?.addEventListener("abort", () => {
            window.clearTimeout(timer);
            reject(signal.reason);
        }, { once: true });
    });
}

/**
 * Each API request occupies one Lambda while it runs and the AWS account only
 * allows a few at once, so one page load must not fire everything in
 * parallel. Requests are fast; queueing beyond this many costs little.
 */
const MAX_IN_FLIGHT = 6;
let inFlight = 0;
const waiting: Array<() => void> = [];

async function withSlot<T>(run: () => Promise<T>): Promise<T> {
    if (inFlight >= MAX_IN_FLIGHT) await new Promise<void>((resolve) => waiting.push(resolve));
    inFlight++;
    try {
        return await run();
    } finally {
        inFlight--;
        waiting.shift()?.();
    }
}

function isApiRequest(input: RequestInfo | URL) {
    const url = input instanceof Request ? input.url : String(input);
    return new URL(url, window.location.href).href.startsWith(new URL(API_BASE_URL, window.location.href).href);
}

export function installApiRetry() {
    const nativeFetch = window.fetch.bind(window);
    const limitedFetch = (input: RequestInfo | URL, init?: RequestInit) =>
        withSlot(() => nativeFetch(input, init));
    window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
        if (!isApiRequest(input)) return nativeFetch(input, init);
        if (!isApiGet(input, init)) return limitedFetch(input, init);
        const signal = init?.signal ?? (input instanceof Request ? input.signal : null);
        for (let attempt = 0; ; attempt++) {
            try {
                const response = await limitedFetch(input, init);
                if (!RETRYABLE_STATUS.has(response.status) || attempt >= RETRY_DELAYS_MS.length) return response;
            } catch (error) {
                // Aborts are deliberate; network errors on the last attempt propagate.
                if (signal?.aborted || attempt >= RETRY_DELAYS_MS.length) throw error;
            }
            await wait(RETRY_DELAYS_MS[attempt], signal);
        }
    };
}
