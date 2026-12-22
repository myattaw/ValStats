import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ChevronDown, ChevronsDown, Clock, CircleHelp, Loader2, MapPin, Minus, TrendingDown, TrendingUp } from "lucide-react";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "./ui/collapsible";
import { Match } from "./Match/types/matchTypes";
import {
    API_BASE_URL,
    calculateADR,
    getMatchPlacement,
    cacheMatchDetails,
    fetchMatchDetails,
    preloadMatchDetails,
    INITIAL_MATCHES_SIZE
} from "./Match/utils/matchUtils";
import { MatchDetailsPanel, MatchSkeleton } from "./Match/MatchComponents";

type LastKey = Record<string, string | number> | null;

function normalizeMatch(raw: Match & Record<string, any>): Match {
    const suppliedAdr = raw.adr ?? raw.ADR ?? raw.average_damage_per_round ?? raw.averageDamagePerRound ?? raw.stats?.adr;
    const numericAdr = Number(suppliedAdr);
    const damage = Number(raw.damage_made ?? raw.damageMade ?? raw.stats?.damage_made ?? raw.stats?.damageMade);
    const rounds = Number(raw.rounds_played ?? raw.roundsPlayed);
    const adr = Number.isFinite(numericAdr) && numericAdr > 0
        ? Math.round(numericAdr)
        : Number.isFinite(damage) && damage > 0 && rounds > 0
            ? Math.round(damage / rounds)
            : 0;

    const server = raw.server ?? raw.cluster ?? raw.meta?.cluster;
    const suppliedRrChange = raw.rrChange ?? raw.rr_change ?? raw.mmr_change_to_last_game ?? null;
    const numericRrChange = suppliedRrChange === null ? null : Number(suppliedRrChange);

    return {...raw, adr, server, rrChange: Number.isFinite(numericRrChange) ? numericRrChange : null};
}

function getMatchDate(dateRaw: number, timestamp?: string) {
    const numericDate = Number(dateRaw);
    const date = Number.isFinite(numericDate) && numericDate > 0
        ? new Date(numericDate > 10_000_000_000 ? numericDate : numericDate * 1000)
        : timestamp
            ? new Date(timestamp)
            : null;

    return date && !Number.isNaN(date.getTime()) ? date : null;
}

function formatMatchDate(dateRaw: number, timestamp?: string) {
    const date = getMatchDate(dateRaw, timestamp);
    if (!date) return "Unknown date";

    const day = new Intl.DateTimeFormat(undefined, {
        month: "short",
        day: "numeric"
    }).format(date);
    const time = new Intl.DateTimeFormat(undefined, {
        hour: "numeric",
        minute: "2-digit"
    }).format(date);

    return `${day} · ${time}`;
}

function getMatchDay(match: Match) {
    const date = getMatchDate(match.date_raw, match.timestamp);
    if (!date) return {key: "unknown", label: "Unknown date"};

    const key = `${date.getFullYear()}-${date.getMonth()}-${date.getDate()}`;
    const today = new Date();
    const todayStart = new Date(today.getFullYear(), today.getMonth(), today.getDate());
    const matchStart = new Date(date.getFullYear(), date.getMonth(), date.getDate());
    const daysAgo = Math.round((todayStart.getTime() - matchStart.getTime()) / 86_400_000);
    const label = daysAgo === 0
        ? "Today"
        : daysAgo === 1
            ? "Yesterday"
            : new Intl.DateTimeFormat(undefined, {
                weekday: "long",
                month: "short",
                day: "numeric"
            }).format(date);

    return {key, label};
}

/** "Just now" / "23m ago" for matches from the last hour, otherwise null. */
function recentAgeLabel(match: Match, now: number) {
    const occurredAt = getMatchDate(match.date_raw, match.timestamp)?.getTime() ?? 0;
    const age = now - occurredAt;
    if (!occurredAt || age < 0 || age > 60 * 60 * 1000) return null;
    const minutes = Math.floor(age / 60_000);
    return minutes < 1 ? "Just now" : `${minutes}m ago`;
}

export function MatchHistory({
                                 puuid,
                                 region,
                                 playerName,
                                 playerTag,
                                 selectedAct,
                                 selectedMode,
                                 onRefreshingChange,
                                 onRefreshComplete,
                                 onMatchesChanged
                             }: {
    puuid?: string | null;
    region: string;
    playerName: string;
    playerTag: string;
    selectedAct: string;
    selectedMode: string;
    onRefreshingChange?: (refreshing: boolean) => void;
    onRefreshComplete?: () => void;
    /** Called when matches are added to an already-loaded list (e.g. while syncing). */
    onMatchesChanged?: () => void;
}) {
    const historyReload = useRef<(() => Promise<void>) | null>(null);
    const historyProgress = useRef('');
    const recentLoaded = useRef(false);
    const loadGeneration = useRef(0);
    const [expandedMatch, setExpandedMatch] = useState<string | null>(null);
    const [loadingMatchId, setLoadingMatchId] = useState<string | null>(null);
    const [loadingMore, setLoadingMore] = useState(false);
    const [isInitialLoading, setIsInitialLoading] = useState(true);
    const [loadFailed, setLoadFailed] = useState(false);
    const loadRetryTimer = useRef<number | undefined>(undefined);
    const [isBackgroundRefreshing, setIsBackgroundRefreshing] = useState(false);
    const [isHistoryBackfilling, setIsHistoryBackfilling] = useState(false);
    const [matches, setMatches] = useState<Match[]>([]);
    const [newMatchIds, setNewMatchIds] = useState<Set<string>>(() => new Set());
    // Arrival styling clips overflow while it runs, so drop it once the glow has faded.
    const markArrived = useCallback((ids: string[]) => {
        if (ids.length === 0) return;
        setNewMatchIds((current) => new Set([...current, ...ids]));
        window.setTimeout(() => setNewMatchIds((current) => {
            const next = new Set(current);
            ids.forEach((id) => next.delete(id));
            return next;
        }), 5500);
    }, []);
    // Keeps "23m ago" labels current; they fall back to the date after an hour.
    const [now, setNow] = useState(() => Date.now());
    useEffect(() => {
        const timer = window.setInterval(() => setNow(Date.now()), 60_000);
        return () => window.clearInterval(timer);
    }, []);
    const visibleMatchIds = useRef<Set<string>>(new Set());
    const [hoveredMatch, setHoveredMatch] = useState<string | null>(null);
    const [lastKey, setLastKey] = useState<LastKey>(null);
    const [hasMore, setHasMore] = useState(true);

    const isSeasonMode = selectedAct !== "all";

    const checkHistoryBackfill = useCallback(async () => {
        const baseUrl = `${API_BASE_URL}/matches/${encodeURIComponent(region)}/${encodeURIComponent(playerName)}/${encodeURIComponent(playerTag)}`;
        try {
            const response = await fetch(`${baseUrl}/backfill-status`);
            if (!response.ok) return;
            const payload = await response.json();
            const state = payload?.data?.status;
            const progress = JSON.stringify(payload?.data);
            if (recentLoaded.current && progress !== historyProgress.current) {
                historyProgress.current = progress;
                void historyReload.current?.();
            }
            setIsHistoryBackfilling(state === "QUEUED" || state === "RUNNING");
        } catch (error) {
            console.error("Failed to check match-history backfill", error);
        }
    }, [region, playerName, playerTag]);

    // Tell the parent when synced matches land, so panels built from the same
    // data (rank graph, insights) can refetch without waiting for the whole sync.
    // The first list for a player/act/mode is skipped: those panels load it themselves.
    const matchSignature = `${matches.length}:${matches[0]?.id ?? ''}`;
    const firstSignature = useRef<string | null>(null);
    useEffect(() => {
        firstSignature.current = null;
    }, [region, playerName, playerTag, selectedAct, selectedMode]);
    useEffect(() => {
        if (!matches.length) return;
        if (firstSignature.current === null) {
            firstSignature.current = matchSignature;
            return;
        }
        if (matchSignature !== firstSignature.current) onMatchesChanged?.();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [matchSignature]);

    useEffect(() => {
        onRefreshingChange?.(isBackgroundRefreshing || isHistoryBackfilling);
    }, [isBackgroundRefreshing, isHistoryBackfilling, onRefreshingChange]);

    useEffect(() => {
        void checkHistoryBackfill();
    }, [checkHistoryBackfill]);

    useEffect(() => {
        if (!isHistoryBackfilling) return;
        const timer = window.setInterval(() => void checkHistoryBackfill(), 15_000);
        return () => window.clearInterval(timer);
    }, [isHistoryBackfilling, checkHistoryBackfill]);

    const buildMatchesUrl = useCallback(
        (cursor?: LastKey) => {
            const params = new URLSearchParams({
                size: String(INITIAL_MATCHES_SIZE),
                act: selectedAct,
                mode: selectedMode
            });

            if (cursor) {
                params.set("lastKey", encodeURIComponent(JSON.stringify(cursor)));
            }

            return `${API_BASE_URL}/matches/${encodeURIComponent(region)}/${encodeURIComponent(playerName)}/${encodeURIComponent(playerTag)}?${params.toString()}`;
        },
        [region, playerName, playerTag, selectedAct, selectedMode]
    );

    const preloadDetails = useCallback(async (rows: Pick<Match, "id">[]) => {
        await preloadMatchDetails(rows.map((match) => match.id), (detailsById) => {
            if (!detailsById.size) return;
            setMatches((current) => current.map((match) => {
                const details = detailsById.get(match.id);
                return details && !match.details
                    ? {...match, details, players: details.players, hasDetails: true}
                    : match;
            }));
        });
    }, []);

    const fetchInitialMatches = useCallback(async (showLoading = true) => {
        const generation = loadGeneration.current;
        if (showLoading) setIsInitialLoading(true);
        // A failed load must never leave a silently empty list: keep what is
        // shown, surface the failure when nothing is, and try again shortly.
        const handleFailure = () => {
            if (generation !== loadGeneration.current) return;
            if (visibleMatchIds.current.size === 0) setLoadFailed(true);
            window.clearTimeout(loadRetryTimer.current);
            loadRetryTimer.current = window.setTimeout(() => {
                if (generation === loadGeneration.current) void fetchInitialMatches(false);
            }, 5000);
        };

        try {
            const res = await fetch(buildMatchesUrl());

            if (!res.ok) {
                console.error("Failed to fetch matches:", res.status);
                handleFailure();
                return;
            }

            const json = await res.json();
            if (generation !== loadGeneration.current) return;
            setLoadFailed(false);
            const data: Match[] = Array.isArray(json?.data) ? json.data.map(normalizeMatch) : [];

            data.sort((a: Match, b: Match) => b.date_raw - a.date_raw);

            if (showLoading || data.length > 0) {
                if (!showLoading) {
                    markArrived(data
                        .filter((match) => !visibleMatchIds.current.has(match.id))
                        .map((match) => match.id));
                }
                setMatches((currentMatches) => {
                    const currentById = new Map(currentMatches.map((match) => [match.id, match]));
                    const refreshedIds = new Set(data.map((match) => match.id));
                    const refreshedMatches = data.map((match) => {
                        const current = currentById.get(match.id);
                        if (!current?.details) return match;

                        return {
                            ...match,
                            players: current.players,
                            details: current.details,
                            hasDetails: true
                        };
                    });
                    const previouslyLoadedMatches = currentMatches.filter((match) => !refreshedIds.has(match.id));
                    const mergedMatches = [...refreshedMatches, ...previouslyLoadedMatches]
                        .sort((a, b) => b.date_raw - a.date_raw);

                    visibleMatchIds.current = new Set(mergedMatches.map((match) => match.id));
                    return mergedMatches;
                });
                void preloadDetails(data);
                // Season mode is still not cursor-paginated on the backend, so don't show load-more there.
                setLastKey(json?.lastKey ?? null);
                setHasMore(!!json?.lastKey);
            }

        } catch (e) {
            if (generation !== loadGeneration.current) return;
            console.error("Error fetching matches:", e);
            handleFailure();

        } finally {
            if (showLoading && generation === loadGeneration.current) setIsInitialLoading(false);
        }
    }, [buildMatchesUrl, isSeasonMode, preloadDetails, markArrived]);

    useEffect(() => { historyReload.current = () => fetchInitialMatches(false); }, [fetchInitialMatches]);

    const refreshMatches = useCallback(async () => {
        const generation = loadGeneration.current;
        setIsBackgroundRefreshing(true);
        try {
            const baseUrl = `${API_BASE_URL}/matches/${encodeURIComponent(region)}/${encodeURIComponent(playerName)}/${encodeURIComponent(playerTag)}`;
            if (selectedAct !== "all") {
                // A completed act backfill never contacts Henrik again, so new games
                // arrive only through the recent refresh. Its rows are not act-filtered:
                // wait for it to be stored, then re-read this act from the cache.
                // It runs alongside the act backfill; the worker takes two jobs at once.
                const recentRefresh = (async () => {
                    const recentDeadline = Date.now() + 60 * 1000;
                    while (Date.now() < recentDeadline) {
                        const response = await fetch(baseUrl + '/recent?' + new URLSearchParams({mode: selectedMode}), {method: 'POST'});
                        if (generation !== loadGeneration.current || !response.ok) return;
                        const payload = await response.json();
                        if (payload.status !== 200 || !payload.refreshing) break;
                        await new Promise(resolve => window.setTimeout(resolve, 1500));
                    }
                    if (generation === loadGeneration.current) await fetchInitialMatches(false);
                })().catch((error) => console.error("Recent match refresh failed", error));

                const encodedAct = encodeURIComponent(selectedAct);
                const refreshResponse = await fetch(`${baseUrl}/acts/${encodedAct}/refresh`, {
                    method: "POST",
                    headers: { "Content-Type": "application/json" },
                    body: "{}"
                });
                const refreshPayload = refreshResponse.ok ? await refreshResponse.json() : null;
                // Nothing to poll when the act is already complete, or when the full-history
                // sync is filling it instead (that sync reloads the list as it progresses).
                const actQueued = refreshPayload?.data?.refreshing === true && !refreshPayload?.data?.blockedBy;
                if (!actQueued) {
                    await recentRefresh;
                    if (generation !== loadGeneration.current) return;
                    onRefreshComplete?.();
                    return;
                }

                const deadline = Date.now() + 2 * 60 * 1000;
                const delays = [5000, 7500, 10000];
                let poll = 0;
                let lastProgress = "";
                while (Date.now() < deadline) {
                    await new Promise((resolve) => window.setTimeout(
                        resolve, delays[Math.min(poll++, delays.length - 1)]));
                    const statusResponse = await fetch(
                        `${baseUrl}/backfill-status?seasonId=${encodedAct}`
                    );
                    if (!statusResponse.ok) continue;
                    const status = await statusResponse.json();
                    const state = status?.data?.status;
                    const progress = `${status?.data?.nextPage ?? ""}:${status?.data?.updatedAt ?? ""}`;
                    if (progress !== lastProgress) {
                        lastProgress = progress;
                        await fetchInitialMatches(false);
                    }
                    if (state === "COMPLETE") break;
                    if (state === "FAILED" || state === "STALLED") {
                        throw new Error(`Match backfill ${state.toLowerCase()}`);
                    }
                }
                await recentRefresh;
                if (generation !== loadGeneration.current) return;
                await fetchInitialMatches(false);
                onRefreshComplete?.();
                return;
            }

            const deadline = Date.now() + 2 * 60 * 1000;
            let updated = false;
            do {
                const response = await fetch(baseUrl + '/recent?' + new URLSearchParams({mode: selectedMode}), {method: 'POST'});
                if (!response.ok) throw new Error('Failed to load recent matches');
                const payload = await response.json();
                if (payload.status !== 200) throw new Error('Failed to load recent matches');
                if (generation !== loadGeneration.current) return;
                const details = cacheMatchDetails(payload.details ?? {});
                const rows: Match[] = (Array.isArray(payload.data) ? payload.data : []).map((raw: any) => {
                    const match = normalizeMatch(raw);
                    const detail = details.get(match.id);
                    return detail ? {...match, details: detail, players: detail.players, hasDetails: true} : match;
                });
                // Only animate arrivals after a list is already visible, not the initial load.
                if (visibleMatchIds.current.size > 0) {
                    markArrived(rows
                        .filter((match) => !visibleMatchIds.current.has(match.id))
                        .map((match) => match.id));
                }
                setMatches((current) => {
                    const merged = new Map(current.map((match) => [match.id, match]));
                    for (const match of rows) {
                        const previous = merged.get(match.id);
                        merged.set(match.id, previous?.details && !match.details
                            ? {...match, details: previous.details, players: previous.players, hasDetails: true} : match);
                    }
                    const result = [...merged.values()].sort((a,b) => b.date_raw - a.date_raw);
                    visibleMatchIds.current = new Set(result.map((match) => match.id));
                    return result;
                });
                recentLoaded.current = true;
                if (rows.length > 0 || !payload.refreshing) setIsInitialLoading(false);
                void preloadDetails(Array.from(visibleMatchIds.current, (id) => ({id})));
                updated = updated || payload.updated === true || payload.refreshing === true;
                if (!payload.refreshing) break;
                await new Promise(resolve => window.setTimeout(resolve, 1500));
            } while (Date.now() < deadline && generation === loadGeneration.current);
            if (generation !== loadGeneration.current) return;
            // Recent rows are visible before either the cached history read or its backfill starts.
            await fetchInitialMatches(false);
            const historyResponse = await fetch(baseUrl + '/history/refresh?' + new URLSearchParams({updated: String(updated)}), {method: 'POST'});
            if (!historyResponse.ok) throw new Error('Failed to continue match history');
            if (generation !== loadGeneration.current) return;
            await checkHistoryBackfill();
            onRefreshComplete?.();
        } catch (error) {
            console.error("Background match refresh failed", error);
            if (generation === loadGeneration.current) await fetchInitialMatches(false);
        } finally {
            if (generation === loadGeneration.current) {
                setIsBackgroundRefreshing(false);
                setIsInitialLoading(false);
            }
        }
    }, [region, playerName, playerTag, selectedAct, selectedMode, fetchInitialMatches, checkHistoryBackfill, onRefreshComplete, preloadDetails, markArrived]);

    useEffect(() => {
        loadGeneration.current++;
        recentLoaded.current = false;
        historyProgress.current = "";
        setIsInitialLoading(true);
        setLoadFailed(false);
        window.clearTimeout(loadRetryTimer.current);
        setMatches([]);
        setNewMatchIds(new Set());
        visibleMatchIds.current = new Set();
        setExpandedMatch(null);
        setLoadingMatchId(null);
        setLoadingMore(false);
        setLastKey(null);
        setHasMore(true);
        if (selectedAct === 'all') {
            void fetchInitialMatches();
            void refreshMatches();
        }
        else void fetchInitialMatches().then(() => { recentLoaded.current = true; return refreshMatches(); });
        return () => {
            loadGeneration.current++;
            window.clearTimeout(loadRetryTimer.current);
            setIsBackgroundRefreshing(false);
            setIsHistoryBackfilling(false);
        };
    }, [playerName, playerTag, selectedAct, selectedMode, fetchInitialMatches, refreshMatches]);

    const RANK_NAMES = [
        "Unranked",
        "",
        "",
        "Iron 1", "Iron 2", "Iron 3",
        "Bronze 1", "Bronze 2", "Bronze 3",
        "Silver 1", "Silver 2", "Silver 3",
        "Gold 1", "Gold 2", "Gold 3",
        "Platinum 1", "Platinum 2", "Platinum 3",
        "Diamond 1", "Diamond 2", "Diamond 3",
        "Ascendant 1", "Ascendant 2", "Ascendant 3",
        "Immortal 1", "Immortal 2", "Immortal 3",
        "Radiant"
    ];

    const getRankName = (match: Match) => {
        if (match.rank && match.rank.trim() !== "") return match.rank;

        const idx = match.ranking_in_tier;
        if (typeof idx === "number" && idx >= 0 && idx < RANK_NAMES.length) {
            return RANK_NAMES[idx];
        }

        return "Unranked";
    };

    const getCompactRankName = (match: Match) => {
        const rank = getRankName(match);
        const matchResult = rank.match(/^(Iron|Bronze|Silver|Gold|Platinum|Diamond|Ascendant|Immortal)\s+(\d)$/i);
        if (!matchResult) return rank.toLowerCase() === "radiant" ? "RAD" : "UR";
        const [, tier, division] = matchResult;
        const abbreviations: Record<string, string> = {
            iron: "I", bronze: "B", silver: "S", gold: "G", platinum: "P",
            diamond: "D", ascendant: "A", immortal: "IMM"
        };
        return `${abbreviations[tier.toLowerCase()]}${division}`;
    };

    const handleLoadMore = async () => {
        if (!lastKey || loadingMore) return;

        setLoadingMore(true);

        try {
            const res = await fetch(buildMatchesUrl(lastKey));

            if (!res.ok) {
                console.error("Failed to load more matches:", res.status);
                return;
            }

            const json = await res.json();
            const newMatches: Match[] = Array.isArray(json?.data) ? json.data.map(normalizeMatch) : [];

            setMatches((prev) => {
                const existingIds = new Set(prev.map((m) => m.id));
                const unique = newMatches.filter((m: Match) => !existingIds.has(m.id));
                const combined = [...prev, ...unique];
                combined.sort((a, b) => b.date_raw - a.date_raw);
                visibleMatchIds.current = new Set(combined.map((match) => match.id));
                return combined;
            });

            void preloadDetails(newMatches);
            setLastKey(json?.lastKey ?? null);
            setHasMore(!!json?.lastKey);
        } catch (err) {
            console.error("Failed to load more matches:", err);
        } finally {
            setLoadingMore(false);
        }
    };

    const handleExpand = async (match: Match, isExpanded: boolean) => {
        if (loadingMatchId === match.id) return;

        if (!match.details) {
            setLoadingMatchId(match.id);
            setExpandedMatch(match.id);

            try {
                const details = await fetchMatchDetails(match.id);
                setMatches((prev) =>
                    prev.map((m) =>
                        m.id === match.id
                            ? { ...m, players: details.players, details, hasDetails: true }
                            : m
                    )
                );
            } catch (error) {
                console.error("Failed to load match details:", error);
            } finally {
                setLoadingMatchId(null);
            }
        } else {
            setExpandedMatch(isExpanded ? null : match.id);
        }
    };

    const canShowLoadMore = !isInitialLoading && hasMore;

    const daySummaries = useMemo(() => {
        const totals = new Map<string, {games: number; wins: number; kills: number; deaths: number; damage: number; rounds: number}>();
        for (const match of matches) {
            const key = getMatchDay(match).key;
            const day = totals.get(key) ?? {games: 0, wins: 0, kills: 0, deaths: 0, damage: 0, rounds: 0};
            day.games += 1;
            if (match.result === "Victory") day.wins += 1;
            const [kills, deaths] = String(match.kda ?? "").split("/").map(Number);
            if (Number.isFinite(kills)) day.kills += kills;
            if (Number.isFinite(deaths)) day.deaths += deaths;
            const adr = match.adr && match.adr > 0 ? match.adr : calculateADR(match, puuid ?? undefined);
            const rounds = Number(match.rounds_played);
            if (adr > 0 && rounds > 0) {
                day.damage += adr * rounds;
                day.rounds += rounds;
            }
            totals.set(key, day);
        }
        return new Map([...totals].map(([key, day]) => [key, {
            games: day.games,
            wins: day.wins,
            losses: day.games - day.wins,
            kd: day.deaths > 0 ? (day.kills / day.deaths).toFixed(2) : day.kills.toFixed(2),
            positiveKd: day.kills >= day.deaths,
            adr: day.rounds > 0 ? Math.round(day.damage / day.rounds) : null
        }]));
    }, [matches, puuid]);

    return (
        <section className="match-history-panel">
            <div className="match-history-heading">
                <h3 className="text-white">Match History</h3>
                {/* Lives in the fixed-height heading so it never moves the list. */}
                {(isBackgroundRefreshing || isHistoryBackfilling) && matches.length > 0 && (
                    <span className="match-history-sync" role="status" aria-live="polite">
                        <Loader2 aria-hidden="true" />
                        Checking for new matches
                    </span>
                )}
            </div>

            <div className="match-history-content space-y-4">
                {isInitialLoading || (isBackgroundRefreshing && matches.length === 0) ? (
                    <>
                        <p className="match-loading-message" role="status" aria-live="polite">
                            {isBackgroundRefreshing
                                ? "Loading this account's recent matches. Results will appear here as they are processed."
                                : "Checking for recent matches..."}
                        </p>
                        {Array.from({ length: 5 }).map((_, idx) => <MatchSkeleton key={idx} />)}
                    </>
                ) : (
                    <>
                        {loadFailed && matches.length === 0 && (
                            <div className="match-history-update-notice" role="alert">
                                <span className="match-history-update-copy">
                                    <strong>Couldn't load matches</strong>
                                    <small>The server is busy right now. Retrying automatically…</small>
                                </span>
                                <button type="button" className="load-more-button" onClick={() => void fetchInitialMatches()}>
                                    <span><strong>Retry now</strong></span>
                                </button>
                            </div>
                        )}
                        {/* One flat list: day headers are their own keyed rows, so a new game
                            slides in under its day's header instead of taking the header over. */}
                        {matches.flatMap((match, index) => {
                            const matchDay = getMatchDay(match);
                            const previousMatchDay = index > 0 ? getMatchDay(matches[index - 1]).key : null;
                            const startsNewDay = matchDay.key !== previousMatchDay;
                            const detailAdr = calculateADR(match, puuid ?? undefined);
                            const viewer = (match.details?.players ?? match.players)?.find(player => player.puuid === (puuid ?? match.puuid));
                            const shots = viewer ? [viewer.headshots, viewer.bodyshots, viewer.legshots] : [];
                            const hasShots = shots.length === 3 && shots.every(value => typeof value === "number" && Number.isFinite(value) && value >= 0);
                            const totalShots = hasShots ? shots.reduce<number>((total, value) => total + (value ?? 0), 0) : 0;
                            const headshotPercentage = hasShots ? (totalShots > 0 ? ((viewer!.headshots! / totalShots) * 100).toFixed(1) : "0.0") + "%" : "—";
                            const displayedAdr = match.adr && match.adr > 0 ? Math.round(match.adr) : detailAdr;
                            const matchBgStyle = match.mapId
                                ? {
                                    backgroundImage: `url(https://media.valorant-api.com/maps/${match.mapId}/splash.png)`,
                                    backgroundPosition: "center",
                                    backgroundSize: "cover",
                                    backfaceVisibility: "hidden" as const
                                }
                                : undefined;

                            const isExpanded = expandedMatch === match.id;
                            const isNew = newMatchIds.has(match.id);
                            const recentAge = recentAgeLabel(match, now);
                            const lobbyPlacement = getMatchPlacement(match, puuid);
                            const isVictory = match.result === "Victory";
                            const borderColor = isVictory ? "match-victory" : "match-defeat";
                            const overlayColor = "rgba(8, 13, 18, 0.70)";
                            const hoverOverlayColor = "rgba(255, 255, 255, 0.025)";
                            const resultBadgeColor = isVictory
                                ? "text-[#4ade80]"
                                : "text-[#f87171]";
                            const isUnrated = Boolean(match.mode) && match.mode !== "competitive";
                            const modeLabel = match.modeName || match.mode || "";
                            const rrChange = match.rrChange;
                            // Missing RR can still arrive while a sync runs; afterwards it is unknown.
                            const isRrLoading = rrChange === null && !isUnrated && (isBackgroundRefreshing || isHistoryBackfilling);
                            const rrChangeColor = rrChange !== null && rrChange > 0 ? "text-[#4ade80]" : rrChange !== null && rrChange < 0 ? "text-[#f87171]" : "text-gray-400";

                            const dayIsNew = startsNewDay && !matches.some((other) =>
                                !newMatchIds.has(other.id) && getMatchDay(other).key === matchDay.key);

                            return [
                                startsNewDay && (
                                <div
                                    className={`match-day-divider-row${dayIsNew ? " match-arriving" : ""}`}
                                    key={`day-${matchDay.key}`}
                                >
                                <div className="match-arriving-content">
                                    <div className="match-day-divider">
                                        <span>{matchDay.label}</span>
                                        {(() => {
                                            const summary = daySummaries.get(matchDay.key);
                                            if (!summary) return null;
                                            return (
                                                <span className="match-day-summary">
                                                    <span>{summary.games} {summary.games === 1 ? "game" : "games"}</span>
                                                    <span><b className="is-win">{summary.wins}W</b><i>–</i><b className="is-loss">{summary.losses}L</b></span>
                                                    <span><small>K/D</small><b className={summary.positiveKd ? "is-win" : "is-loss"}>{summary.kd}</b></span>
                                                    {summary.adr !== null && <span><small>ADR</small><b>{summary.adr}</b></span>}
                                                </span>
                                            );
                                        })()}
                                    </div>
                                </div>
                                </div>
                                ),
                                <div
                                    className={`match-day-entry${isNew ? " match-arriving is-fresh" : ""}`}
                                    key={match.id}
                                >
                                <div className="match-arriving-content">
                                <Collapsible
                                    open={isExpanded && !!match.details}
                                    onOpenChange={() => handleExpand(match, isExpanded)}
                                >
                                    <div>
                                        <CollapsibleTrigger
                                            className={`w-full text-left p-0 transition-colors relative overflow-hidden ${
                                                isExpanded && match.details
                                                    ? "rounded-t-lg border-t border-l border-r !border-b-0"
                                                    : "rounded-lg border"
                                            } ${borderColor}`}
                                            style={{ padding: 0 }}
                                            onMouseEnter={() => setHoveredMatch(match.id)}
                                            onMouseLeave={() => setHoveredMatch(null)}
                                        >
                                            <div className="match-card-body relative p-5" style={matchBgStyle}>
                                                <div className="match-map-dimmer absolute inset-0 z-0 pointer-events-none" />
                                                <div
                                                    className="absolute inset-0 z-10 pointer-events-none"
                                                    style={{ backgroundColor: overlayColor }}
                                                />
                                                <div
                                                    className="absolute inset-0 z-20 transition-opacity duration-200"
                                                    style={{
                                                        backgroundColor: hoverOverlayColor,
                                                        opacity: hoveredMatch === match.id ? 1 : 0
                                                    }}
                                                />

                                                <div className="match-entry-grid relative z-30">
                                                    <div className="match-agent-group">
                                                        <div className="match-card-agent bg-black/30 rounded-lg flex items-center justify-center flex-shrink-0 overflow-hidden">
                                                            {match.agentIcon ? (
                                                                <img src={match.agentIcon} alt={match.agent} className="w-full h-full object-cover" />
                                                            ) : (
                                                                <span className="text-sm">{match.agent && match.agent[0]}</span>
                                                            )}
                                                        </div>
                                                        <span className="match-agent-copy">
                                                            <span className="match-agent-name" title={match.agent}>{match.agent}</span>
                                                            <span className="match-agent-badges">
                                                                {lobbyPlacement && (
                                                                    <span className={`match-placement-badge ${lobbyPlacement === "MVP" ? "is-mvp" : lobbyPlacement === "TEAM MVP" ? "is-team-mvp" : ""}`}>
                                                                        {lobbyPlacement}
                                                                    </span>
                                                                )}
                                                            </span>
                                                        </span>
                                                    </div>

                                                    <span className="match-separator match-separator-major" aria-hidden="true" />

                                                    <div className="match-main-info">
                                                        <div className="match-primary-row">
                                                            <span className="match-map-name" title={match.map}>{match.map}</span>
                                                            <span className="match-result-score">
                                                                <span className="match-result">{match.result}</span>
                                                                <span className="match-score">{match.score} <span aria-hidden="true">–</span> {match.enemy_score}</span>
                                                            </span>
                                                            {isUnrated ? (
                                                            <><span className="match-rank-group match-mode-badge" title={modeLabel}><span>{modeLabel}</span></span><span className="match-rr-change" aria-hidden="true" /></>
                                                            ) : (<>
                                                            <span className="match-rank-group">
                                                                <img
                                                                    src={`https://media.valorant-api.com/competitivetiers/03621f52-342b-cf4e-4f86-9350a49c6d04/${match.rank_tier}/smallicon.png`}
                                                                    alt=""
                                                                    className="match-rank-icon"
                                                                />
                                                                <span className="rank-name-full">{getRankName(match)}</span>
                                                                <span className="rank-name-compact" aria-label={getRankName(match)}>{getCompactRankName(match)}</span>
                                                            </span>
                                                            <span className={`match-rr-change ${rrChangeColor}`}>
                                                                {rrChange !== null ? (
                                                                    <>
                                                                        {rrChange > 0 ? <TrendingUp /> : rrChange < 0 ? <TrendingDown /> : <Minus />}
                                                                        <span>{rrChange > 0 ? "+" : ""}{rrChange}<span className="rr-suffix"> RR</span></span>
                                                                    </>
                                                                ) : isRrLoading ? (
                                                                    <><Loader2 aria-hidden="true" className="rr-loading-icon animate-spin" /><span>Loading RR</span></>
                                                                ) : (
                                                                    <><CircleHelp aria-hidden="true" /><span>RR unknown</span></>
                                                                )}
                                                            </span>
                                                            </>)}
                                                        </div>

                                                        <div className="match-performance-row">
                                                            <span><small>KDA</small><strong>{match.kda}</strong></span>
                                                            <i aria-hidden="true" />
                                                            <span><small>ACS</small><strong>{match.acs}</strong></span>
                                                            <i aria-hidden="true" />
                                                            <span><small>ADR</small><strong>{displayedAdr || "—"}</strong></span>
                                                            <i aria-hidden="true" />
                                                            <span title="Headshots as a percentage of all hits"><small>HS%</small><strong>{headshotPercentage}</strong></span>
                                                        </div>
                                                    </div>

                                                    <span className="match-separator match-separator-major" aria-hidden="true" />

                                                    <div className="match-card-meta">
                                                        <div className="match-server-time">
                                                            {match.server && (
                                                                <div className="match-server-time-row">
                                                                    <MapPin />
                                                                    <span className="truncate">{match.server}</span>
                                                                </div>
                                                            )}
                                                            <div className={`match-server-time-row${recentAge ? " is-live" : ""}`}>
                                                                {recentAge ? <span className="match-live-dot" aria-hidden="true" /> : <Clock />}
                                                                <time dateTime={match.timestamp} title={recentAge ? formatMatchDate(match.date_raw, match.timestamp) : undefined}>
                                                                    {recentAge ?? formatMatchDate(match.date_raw, match.timestamp)}
                                                                </time>
                                                            </div>
                                                        </div>
                                                    </div>

                                                    <span className="match-card-chevron" aria-hidden="true">
                                                        {loadingMatchId === match.id ? (
                                                            <Loader2 className="animate-spin" />
                                                        ) : (
                                                            <ChevronDown className={`transition-all duration-200 ${isExpanded && match.details ? "rotate-180" : ""}`} />
                                                        )}
                                                    </span>
                                                </div>

                                                <div className="match-card-summary match-card-summary-legacy flex items-center justify-between relative z-30" aria-hidden="true">
                                                    <div className="match-card-primary flex items-center gap-4">
                                                        <div className="match-card-agent w-16 h-16 bg-black/30 rounded-lg flex items-center justify-center flex-shrink-0 overflow-hidden">
                                                            {match.agentIcon ? (
                                                                <img
                                                                    src={match.agentIcon}
                                                                    alt={match.agent}
                                                                    className="w-full h-full object-cover"
                                                                />
                                                            ) : (
                                                                <span className="text-sm">
                                                                    {match.agent && match.agent[0]}
                                                                </span>
                                                            )}
                                                        </div>

                                                        <div className="match-card-copy">
                                                            <div className="match-card-badges flex flex-wrap items-center gap-2 mb-2">
                                                                <span className="match-map-name text-white">{match.map}</span>
                                                                <span className={`px-3 py-1 rounded ${resultBadgeColor}`}>
                                                                    {match.result}
                                                                </span>
                                                                <span className="match-score text-gray-400 px-2 py-1 rounded bg-black/30">
                                                                    {match.score}-{match.enemy_score}
                                                                </span>
                                                                <div className="flex items-center gap-1.5 px-2 py-1 rounded bg-black/30">
                                                                    <img
                                                                        src={`https://media.valorant-api.com/competitivetiers/03621f52-342b-cf4e-4f86-9350a49c6d04/${match.rank_tier}/smallicon.png`}
                                                                        alt="Rank Icon"
                                                                        className="w-3 h-3"
                                                                    />
                                                                    <span className="rank-name-full text-xs text-gray-300">
                                                                        {getRankName(match)}
                                                                    </span>
                                                                    <span className="rank-name-compact text-xs text-gray-300" aria-label={getRankName(match)}>
                                                                        {getCompactRankName(match)}
                                                                    </span>
                                                                </div>

                                                                {isRrLoading && (
                                                                    <div className="flex shrink-0 items-center gap-1 px-2 py-1 rounded bg-black/30 text-gray-400">
                                                                        <Loader2 aria-hidden="true" className="rr-loading-icon w-3 h-3 animate-spin" />
                                                                        <span className="text-xs">Loading RR</span>
                                                                    </div>
                                                                )}
                                                                {rrChange !== null && (
                                                                    <div
                                                                        className={`flex shrink-0 items-center gap-1 px-2 py-1 rounded bg-black/30 ${rrChangeColor}`}
                                                                    >
                                                                        {rrChange > 0 ? (
                                                                            <TrendingUp className="w-3 h-3" />
                                                                        ) : rrChange < 0 ? (
                                                                            <TrendingDown className="w-3 h-3" />
                                                                        ) : (
                                                                            <Minus className="w-3 h-3" />
                                                                        )}
                                                                        <span className="text-xs">
                                                                            {rrChange > 0 ? "+" : ""}
                                                                            {rrChange}<span className="rr-suffix"> RR</span>
                                                                        </span>
                                                                    </div>
                                                                )}
                                                            </div>

                                                            <div className="match-card-stats flex w-full min-w-0 items-center justify-between gap-3 rounded bg-black/30 px-2 py-1 text-xs text-gray-400">
                                                                <span className="match-agent-name min-w-0 truncate">{match.agent}</span>
                                                                <span className="shrink-0 whitespace-nowrap"><small>KDA</small>{match.kda}</span>
                                                                <span className="shrink-0 whitespace-nowrap"><small>ACS</small>{match.acs}</span>
                                                                <span className="shrink-0 whitespace-nowrap"><small>ADR</small>{displayedAdr || "—"}</span>
                                                            </div>
                                                        </div>
                                                    </div>

                                                    <div className="match-card-meta flex items-center gap-3">
                                                        <div className="match-server-time">
                                                            {match.server && (
                                                                <div className="match-server-time-row">
                                                                    <MapPin className="h-3.5 w-3.5 flex-shrink-0" />
                                                                    <span className="truncate">{match.server}</span>
                                                                </div>
                                                            )}
                                                            <div className="match-server-time-row">
                                                                <Clock className="h-3.5 w-3.5" />
                                                                <time dateTime={match.timestamp}>{formatMatchDate(match.date_raw, match.timestamp)}</time>
                                                            </div>
                                                        </div>

                                                        {loadingMatchId === match.id ? (
                                                            <Loader2 className="h-5 w-5 animate-spin text-gray-400" />
                                                        ) : (
                                                            <ChevronDown className={`h-5 w-5 text-gray-400 transition-all duration-200 hover:text-white ${isExpanded && match.details ? "rotate-180" : ""}`} />
                                                        )}
                                                    </div>
                                                </div>
                                            </div>
                                        </CollapsibleTrigger>

                                        {match.details && (
                                            <CollapsibleContent className="match-details-collapsible">
                                                <MatchDetailsPanel details={match.details} roundsPlayed={match.rounds_played} viewerPuuid={puuid} mapId={match.mapId} mode={match.mode}/>
                                            </CollapsibleContent>
                                        )}
                                    </div>
                                </Collapsible>
                                </div>
                                </div>
                            ];
                        })}
                    </>
                )}

                {canShowLoadMore && (
                    <div className="load-more-row">
                        <span />
                        <button
                            onClick={handleLoadMore}
                            disabled={loadingMore || !lastKey}
                            className="load-more-button"
                            aria-label={loadingMore ? "Loading more matches" : "Load more matches"}
                        >
                            <span className="load-more-icon">
                                {loadingMore ? <Loader2 className="animate-spin" /> : <ChevronsDown />}
                            </span>
                            <span><strong>{loadingMore ? "Loading matches" : "Load more"}</strong><small>{loadingMore ? "Fetching match history…" : "Show older matches"}</small></span>
                        </button>
                        <span />
                    </div>
                )}
            </div>
        </section>
    );
}
