import type { Match, MatchDetails, PlayerStats } from "../types/matchTypes";

/**
 * In development Vite proxies this path to Micronaut. In production, either
 * serve the frontend and API from the same origin or set VITE_API_BASE_URL to
 * the API Gateway URL (including /api/valorant).
 */
export const API_BASE_URL = (import.meta.env.VITE_API_BASE_URL || "/api/valorant").replace(/\/$/, "");

export const INITIAL_MATCHES_SIZE = 20;
export const LOAD_MORE_SIZE = 10;

/* ===============================
   MMR FETCH (NEW)
================================ */

export const fetchMMR = async (
    region: string,
    name: string,
    tag: string
) => {
    const res = await fetch(
        `${API_BASE_URL}/mmr/${region}/${encodeURIComponent(name)}/${encodeURIComponent(tag)}`
    );

    const json = await res.json();

    if (json.status !== 200 || !json.data) {
        throw new Error("Failed to fetch MMR");
    }

    return json.data;
};

/* ===============================
   MATCH HELPERS
================================ */

export const calculateADR = (match: any, puuid?: string): number => {
    if (!match.players || !match.rounds_played) return 0;

    const player = match.players.find((p: any) => p.puuid === puuid);

    return player
        ? Math.round(player.damage_made / match.rounds_played)
        : 0;
};

// Keep a bounded browser cache and share in-flight preloads with dropdown clicks.
const detailCache = new Map<string, MatchDetails>();
const detailRequests = new Map<string, Promise<MatchDetails | undefined>>();

function rememberDetails(id: string, details: MatchDetails) {
    detailCache.delete(id);
    detailCache.set(id, details);
    if (detailCache.size > 100) detailCache.delete(detailCache.keys().next().value!);
    return details;
}

export function cacheMatchDetails(payload: Record<string, any>): Map<string, MatchDetails> {
    const result = new Map<string, MatchDetails>();
    for (const [id, data] of Object.entries(payload)) {
        if (data?.players?.all_players?.length) result.set(id, rememberDetails(id, normalizeMatchDetails(data)));
    }
    return result;
}

export const preloadMatchDetails = async (matchIds: string[], onBatch?: (details: Map<string, MatchDetails>) => void): Promise<Map<string, MatchDetails>> => {
    const ids = [...new Set(matchIds)].slice(0, 20);
    const missing = ids.filter((id) => !detailCache.has(id) && !detailRequests.has(id));
    if (missing.length) {
        const batch = (async () => {
            const data: Record<string, any> = {};
            let remaining = missing;
            while (remaining.length) {
                try {
                    const response = await fetch(API_BASE_URL + "/matches/cached-details?" + new URLSearchParams({ids: remaining.join(",")}));
                    if (!response.ok) break;
                    const payload = await response.json();
                    if (payload.status !== 200) break;
                    Object.assign(data, payload.data ?? {});
                    onBatch?.(cacheMatchDetails(payload.data ?? {}));
                    const deferred: string[] = Array.isArray(payload.deferred) ? payload.deferred : [];
                    const next = remaining.filter((id) => deferred.includes(id) && !data[id]);
                    if (next.length >= remaining.length) break;
                    remaining = next;
                } catch { break; }
            }
            return data;
        })();
        for (const id of missing) {
            const request = batch.then((data) => {
                if (!data[id]?.players?.all_players?.length) return undefined;
                return rememberDetails(id, normalizeMatchDetails(data[id]));
            }).finally(() => detailRequests.delete(id));
            detailRequests.set(id, request);
        }
    }
    const result = new Map<string, MatchDetails>();
    await Promise.all(ids.map(async (id) => {
        const details = detailCache.get(id) ?? await detailRequests.get(id)?.catch(() => undefined);
        if (details) result.set(id, details);
    }));
    onBatch?.(result);
    return result;
};

export const fetchMatchDetails = async (matchId: string): Promise<MatchDetails> => {
    const cached = detailCache.get(matchId) ?? await detailRequests.get(matchId);
    if (cached) return cached;
    // Recheck after waiting for a cache-only preload: another click may have started the fallback.
    const pending = detailRequests.get(matchId);
    if (pending) {
        const details = await pending;
        if (details) return details;
    }
    const request = (async () => {
        const res = await fetch(API_BASE_URL + "/match/" + encodeURIComponent(matchId));
        if (!res.ok) throw new Error("Failed to fetch match details");
        const data = await res.json();
        if (data.status !== 200 || !data.data?.players?.all_players?.length) {
            throw new Error("Match details are unavailable");
        }
        return rememberDetails(matchId, normalizeMatchDetails(data.data));
    })();
    detailRequests.set(matchId, request);
    try { return await request; }
    finally { detailRequests.delete(matchId); }
};

export const normalizeMatchDetails = (matchData: any): MatchDetails => {
    const players = matchData.players?.all_players || [];

    const normalizedPlayers = players.map((p: any) => ({
        puuid: p.puuid,
        name: p.name,
        tag: p.tag,
        agent: p.character,
        kills: p.stats.kills,
        deaths: p.stats.deaths,
        assists: p.stats.assists,
        score: p.stats.score,
        damage_made: p.damage_made,
        headshots: p.stats.headshots,
        bodyshots: p.stats.bodyshots,
        legshots: p.stats.legshots,
        agentIcon: p.assets?.agent?.small || "",
        cardIcon: p.assets?.card?.small || "",
        team: p.team,
        currentTier: p.currenttier ?? p.competitive_tier ?? p.tier ?? 0,
        currentTierName: p.currenttier_patched || p.competitive_tier_name || p.rank || "Unranked",
        level: Number.isFinite(Number(p.account_level ?? p.accountLevel ?? p.level))
            ? Number(p.account_level ?? p.accountLevel ?? p.level)
            : undefined,
        economySpent: p.economy?.spent?.overall ?? 0,
        economyLoadout: p.economy?.loadout_value?.average ?? 0,
        partyId: p.party_id || p.partyId || p.party?.id,
    }));

    const playerNames = new Map(players.map((p: any) => [p.puuid, `${p.name}${p.tag ? `#${p.tag}` : ""}`]));
    // The backend can send a missing value as the text "null" (and build an icon URL around it).
    const present = (value: unknown) => typeof value === "string" && value.trim() !== "" && value !== "null" ? value : undefined;
    const normalizeKill = (kill: any, fallbackKillerPuuid?: string) => {
        const killerPuuid = kill.killer_puuid || fallbackKillerPuuid;
        const weaponIcon = present(kill.damage_weapon_assets?.killfeed_icon);
        return {
            killerPuuid,
            killerName: kill.killer_display_name || playerNames.get(killerPuuid) || "Unknown",
            victimPuuid: kill.victim_puuid,
            victimName: kill.victim_display_name || playerNames.get(kill.victim_puuid) || "Unknown",
            weaponName: present(kill.damage_weapon_name) || present(kill.damage_weapon_assets?.display_name) || "Ability",
            weaponIcon: weaponIcon && !weaponIcon.includes("/null/") ? weaponIcon : undefined,
            headshot: kill.finishing_damage?.damage_type === "Headshot" || kill.is_headshot === true,
            time: Number(kill.kill_time_in_round) || 0,
            playerLocations: (kill.player_locations_on_kill || kill.player_locations || []).map((entry: any) => ({
                puuid: entry.player_puuid,
                team: entry.player_team,
                location: {
                    x: Number(entry.location?.x) || 0,
                    y: Number(entry.location?.y) || 0,
                },
                viewRadians: entry.view_radians,
            })),
            victimLocation: kill.victim_death_location ? {
                x: Number(kill.victim_death_location.x) || 0,
                y: Number(kill.victim_death_location.y) || 0,
            } : undefined,
        };
    };

    const globalKills = Array.isArray(matchData.kills) ? matchData.kills : [];
    const roundsAreZeroBased = globalKills.some((kill: any) => Number(kill.round) === 0);
    const rounds = (matchData.rounds || []).map((round: any, index: number) => ({
        number: index + 1,
        winningTeam: round.winning_team || "Unknown",
        endType: round.end_type || "Round complete",
        planter: round.plant_events?.planted_by?.display_name,
        defuser: round.defuse_events?.defused_by?.display_name,
        kills: (() => {
            const roundNumber = roundsAreZeroBased ? index : index + 1;
            const topLevelKills = globalKills
                .filter((kill: any) => Number(kill.round) === roundNumber)
                .map((kill: any) => normalizeKill(kill));
            const nestedKills = (round.player_stats || []).flatMap((stat: any) =>
                (stat.kill_events || stat.kills || []).map((kill: any) => normalizeKill(kill, stat.player_puuid))
            );
            return (topLevelKills.length ? topLevelKills : nestedKills)
                .sort((a: { time: number }, b: { time: number }) => a.time - b.time);
        })(),
    }));

    const damage = (Array.isArray(matchData.damage_matrix) ? matchData.damage_matrix : [])
        .filter((row: any) => row?.from && row?.to && Number.isFinite(Number(row.damage)))
        .map((row: any) => ({ from: String(row.from), to: String(row.to), damage: Number(row.damage) }));

    return { players: normalizedPlayers, rounds, damage };
};

function getOrdinal(value: number) {
    const mod100 = value % 100;
    if (mod100 >= 11 && mod100 <= 13) return `${value}th`;
    switch (value % 10) {
        case 1: return `${value}st`;
        case 2: return `${value}nd`;
        case 3: return `${value}rd`;
        default: return `${value}th`;
    }
}

/**
 * Free-for-all modes (Deathmatch) have no real teams: the API may still split
 * players into team labels, so check the mode first, then the team layout.
 */
export function isFreeForAll(players?: { team?: string }[] | null, mode?: string | null) {
    const normalizedMode = (mode ?? "").replace(/[^a-z0-9]/gi, "").toLowerCase();
    if (normalizedMode === "deathmatch") return true;
    if (normalizedMode) return false;
    if (!players?.length) return false;
    const teamSizes = new Map<string, number>();
    for (const player of players) {
        const team = player.team?.trim().toLowerCase();
        if (team) teamSizes.set(team, (teamSizes.get(team) ?? 0) + 1);
    }
    return teamSizes.size > 2 || [...teamSizes.values()].some((size) => size < 2);
}

function getLobbyPlacement(players: Match["players"], viewerPuuid?: string | null, freeForAll = false) {
    if (!players?.length || !viewerPuuid) return null;

    const sortedPlayers = [...players].sort((a, b) => b.score - a.score);
    const placementIndex = sortedPlayers.findIndex((player) => player.puuid === viewerPuuid);
    if (placementIndex < 0) return null;
    const position = 1 + sortedPlayers.filter((player) => player.score > sortedPlayers[placementIndex].score).length;
    if (position === 1) return "MVP";
    if (freeForAll) return getOrdinal(position);

    const viewer = sortedPlayers[placementIndex];
    const isTeamMvp = sortedPlayers
        .filter((player) => player.team?.toLowerCase() === viewer.team?.toLowerCase())
        .every((player) => player.puuid === viewer.puuid || player.score <= viewer.score);

    return isTeamMvp ? "TEAM MVP" : getOrdinal(position);
}

export function getMatchPlacement(match: Match, viewerPuuid?: string | null): string | null {
    const saved = match.placement;
    // Placements saved before the free-for-all fix may carry teamMvp for Deathmatch.
    const freeForAll = isFreeForAll(match.details?.players ?? match.players, match.mode);
    return saved ? saved.matchMvp ? 'MVP' : saved.teamMvp && !freeForAll ? 'TEAM MVP' : getOrdinal(saved.position)
        : getLobbyPlacement(match.players, viewerPuuid, freeForAll);
}

/**
 * What the round-by-round kill feed says about the viewer that the match
 * header doesn't: opening duels, multi-kills, survival, clutches, kill share.
 */
export function roundImpact(details: MatchDetails, viewer: PlayerStats, freeForAll: boolean) {
    const team = viewer.team?.toLowerCase();
    const teamOf = new Map(details.players.map((player) => [player.puuid, player.team?.toLowerCase()]));
    const multi: Record<number, number> = {2: 0, 3: 0, 4: 0, 5: 0};
    const clutches: number[] = [];
    let firstKills = 0, firstDeaths = 0, survived = 0, teamKills = 0;
    for (const round of details.rounds) {
        const kills = round.kills;
        // A self-kill (e.g. your own ability) counts as a death, never as one of your kills.
        const isOwnKill = (kill?: { killerPuuid?: string; victimPuuid?: string }) => kill?.killerPuuid === viewer.puuid && kill.victimPuuid !== viewer.puuid;
        if (isOwnKill(kills[0])) firstKills++;
        if (kills[0]?.victimPuuid === viewer.puuid) firstDeaths++;
        const own = kills.filter(isOwnKill).length;
        if (own >= 2) multi[Math.min(own, 5)]++;
        const died = kills.some((kill) => kill.victimPuuid === viewer.puuid);
        if (!died) survived++;
        if (freeForAll) continue;
        teamKills += kills.filter((kill) => teamOf.get(kill.killerPuuid ?? '') === team && teamOf.get(kill.victimPuuid ?? '') !== team).length;
        // Clutch: at some point you were your team's last player alive, you survived, and your team won.
        const allies = new Set(details.players.filter((player) => player.team?.toLowerCase() === team).map((player) => player.puuid));
        const enemies = new Set(details.players.filter((player) => player.team?.toLowerCase() !== team).map((player) => player.puuid));
        let clutchAgainst = 0;
        for (const kill of kills) {
            allies.delete(kill.victimPuuid ?? '');
            enemies.delete(kill.victimPuuid ?? '');
            if (!clutchAgainst && allies.size === 1 && allies.has(viewer.puuid) && enemies.size > 0) clutchAgainst = enemies.size;
        }
        if (clutchAgainst && !died && round.winningTeam.toLowerCase() === team) clutches.push(clutchAgainst);
    }
    const taken = details.damage.filter((row) => row.to === viewer.puuid).reduce((sum, row) => sum + row.damage, 0);
    return {
        firstKills, firstDeaths, multi, survived, clutches, taken,
        multiTotal: multi[2] + multi[3] + multi[4] + multi[5],
        killShare: !freeForAll && teamKills ? Math.round((viewer.kills / teamKills) * 100) : null,
    };
}
