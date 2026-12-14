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

export function installApiRetry() {
    const nativeFetch = window.fetch.bind(window);
    window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
        if (!isApiGet(input, init)) return nativeFetch(input, init);
        const signal = init?.signal ?? (input instanceof Request ? input.signal : null);
        for (let attempt = 0; ; attempt++) {
            try {
                const response = await nativeFetch(input, init);
                if (!RETRYABLE_STATUS.has(response.status) || attempt >= RETRY_DELAYS_MS.length) return response;
            } catch (error) {
                // Aborts are deliberate; network errors on the last attempt propagate.
                if (signal?.aborted || attempt >= RETRY_DELAYS_MS.length) throw error;
            }
            await wait(RETRY_DELAYS_MS[attempt], signal);
        }
    };
}
