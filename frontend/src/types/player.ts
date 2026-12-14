export interface PlayerIdentifier {
  name: string;
  tag: string;
  puuid?: string;
  region?: string;
}

export interface ProfileData extends PlayerIdentifier {
  account_level?: number;
  puuid?: string;
  card?: { small: string };
}

export interface PlayerStats {
  matches_played?: number;
  wins?: number;
  losses?: number;
  draws?: number;
  win_rate?: number;
  kd_ratio: number;
  headshot_percent: number;
  avg_combat_score: number;
  kills_per_round: number;
  adr?: number;
}

export interface SeasonRank {
  error?: boolean | string;
  final_rank: number;
  final_rank_patched?: string;
  number_of_games: number;
  wins: number;
  old?: boolean;
  act_rank_wins?: Array<{ tier: number; patched_tier: string }>;
  season_id?: string;
  season_name?: string;
}

export interface MmrData {
  current_data?: {
    currenttier?: number;
    currenttierpatched?: string;
    ranking_in_tier?: number;
    images?: { small?: string };
  };
  highest_rank?: { tier?: number; patched_tier?: string; season?: string; normalized?: boolean };
  by_season?: Record<string, SeasonRank>;
}

export interface InsightRow {
  id: string;
  name: string;
  games: number;
  wins: number;
  losses: number;
  draws: number;
  winRate: number;
  kd: number;
  acs: number;
  adr: number;
  headshotPercent: number;
  kills: number;
  deaths: number;
  assists: number;
}

export interface PartnerRow {
  puuid: string;
  name: string;
  tag: string;
  games: number;
  wins: number;
  losses: number;
  draws: number;
  winRate: number;
  lastPlayed: number;
}

export interface PlayerInsightsData {
  matches: number;
  maps: InsightRow[];
  agents: InsightRow[];
  teammates: PartnerRow[];
  opponents: PartnerRow[];
  social: { matchesAnalyzed: number; matchesConsidered: number; winRate: number };
}

export interface RankPoint {
  matchId: string;
  timestamp: number;
  elo: number;
  rrChange: number;
  tier: number;
  rankingInTier: number;
  tierName: string;
  seasonId: string;
  seasonShort: string;
  map: string;
  agentId?: string;
  agentName?: string;
  result?: 'win' | 'loss' | 'draw' | '';
  score?: string;
}

export interface RankHistoryData {
  points: RankPoint[];
  seasons: { id: string; short: string }[];
}
