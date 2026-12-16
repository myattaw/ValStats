import { useCallback, useEffect, useRef, useState } from 'react';
import { AlertCircle } from 'lucide-react';
import { ActSelector } from './components/ActSelector';
import { GameModeSelector } from './components/GameModeSelector';
import { MatchHistory } from './components/MatchHistory';
import { PlayerInsights } from './components/PlayerInsights';
import { RankHistory } from './components/RankHistory';
import { PlayerProfile } from './components/PlayerProfile';
import { PlayerSearch } from './components/PlayerSearch';
import { SiteHeader } from './components/SiteHeader';
import { StatsOverview } from './components/StatsOverview';
import { useRecentSearches } from './hooks/useRecentSearches';
import { usePlayerData } from './hooks/usePlayerData';
import { parsePlayerFromUrl, parsePlayerQuery, playerPath, playerUuidPath } from './lib/player';
import type { PlayerIdentifier } from './types/player';

export default function App() {
  const recentSearches = useRecentSearches();
  const [player, setPlayer] = useState<PlayerIdentifier | null>(() => parsePlayerFromUrl());
  const [act, setAct] = useState<{ id: string; label: string; seasonKey?: string }>({ id: 'all', label: 'All Acts' });
  const [mode, setMode] = useState({ id: 'competitive', label: 'Competitive' });
  const [matchesRefreshing, setMatchesRefreshing] = useState(false);
  const [nameHistoryRefreshVersion, setNameHistoryRefreshVersion] = useState(0);
  const [inputError, setInputError] = useState<string | null>(null);
  const { profile, stats, mmr, error, rankLoading, loadState, updatedAt, resolvedPlayer, region, refreshPlayerData } = usePlayerData(player, act.id, mode.id);
  const activePlayer = resolvedPlayer ?? player;
  // Match history and insights wait for the default act, so they load once
  // instead of loading All Acts and then swapping to the chosen act.
  const [actReady, setActReady] = useState(false);
  const handleDefaultActResolved = useCallback(() => setActReady(true), []);
  useEffect(() => {
    setActReady(false);
    const fallback = window.setTimeout(() => setActReady(true), 6000);
    return () => window.clearTimeout(fallback);
  }, [region, activePlayer?.name, activePlayer?.tag]);
  const visibleLoadState = loadState === 'initial-loading' ? loadState : matchesRefreshing ? 'refreshing' : loadState;
  const statsWaitingForMatches = matchesRefreshing && (!stats || stats.matches_played === 0);
  const handleMatchRefreshComplete = useCallback(() => {
    refreshPlayerData();
    setNameHistoryRefreshVersion((value) => value + 1);
  }, [refreshPlayerData]);
  // Synced matches arrive in bursts; refetch the side panels once the burst settles.
  const [matchesVersion, setMatchesVersion] = useState(0);
  const matchesChangedTimer = useRef<number | undefined>(undefined);
  const handleMatchesChanged = useCallback(() => {
    window.clearTimeout(matchesChangedTimer.current);
    matchesChangedTimer.current = window.setTimeout(() => setMatchesVersion((value) => value + 1), 1500);
  }, []);
  useEffect(() => () => window.clearTimeout(matchesChangedTimer.current), []);
  const sidePanelRefreshKey = nameHistoryRefreshVersion + matchesVersion;

  useEffect(() => {
    const syncFromHistory = () => setPlayer(parsePlayerFromUrl());
    window.addEventListener('popstate', syncFromHistory);
    return () => window.removeEventListener('popstate', syncFromHistory);
  }, []);

  useEffect(() => {
    if (!player?.puuid || !resolvedPlayer?.name || !resolvedPlayer.tag) return;
    const canonicalPath = playerPath(resolvedPlayer);
    if (window.location.pathname !== canonicalPath) {
      window.history.replaceState(null, '', canonicalPath);
    }
  }, [player?.puuid, resolvedPlayer]);

  const openPlayerByPuuid = useCallback((puuid: string) => {
    setAct({ id: 'all', label: 'All Acts' });
    setMode({ id: 'competitive', label: 'Competitive' });
    setPlayer({ name: '', tag: '', puuid });
    window.history.pushState(null, '', playerUuidPath(puuid));
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }, []);

  const search = (query: string) => {
    const next = parsePlayerQuery(query);
    if (!next) {
      setInputError('Enter a complete Riot ID in the format Player#Tag.');
      return false;
    }
    recentSearches.remember(next);
    setInputError(null);
    setAct({ id: 'all', label: 'All Acts' });
    setMode({ id: 'competitive', label: 'Competitive' });
    setPlayer(next);
    window.history.pushState(null, '', playerPath(next));
    return true;
  };

  return (
    <div className="app-frame">
      <SiteHeader compact={Boolean(player)} onSearch={search} recentSearches={recentSearches} />
      <main className="page-shell main-content">
        {!player ? (
          <PlayerSearch onSearch={search} error={inputError} recentSearches={recentSearches} />
        ) : (
          <div className="dashboard">
            {(inputError || error) && <div className="error-banner"><AlertCircle size={18} />{inputError || error}</div>}
            <PlayerProfile profile={profile} mmr={mmr} seasonKey={act.seasonKey} actLabel={act.label} loading={loadState === 'initial-loading'} loadState={visibleLoadState} updatedAt={updatedAt} nameHistoryRefreshVersion={nameHistoryRefreshVersion} />
            <section className="overview-panel" aria-label={`${mode.label} statistics`}>
              <div className="overview-row">
                <StatsOverview stats={stats} loading={rankLoading || statsWaitingForMatches} />
                <div className="history-filters overview-filters">
                  <GameModeSelector value={mode.id} onChange={(id, label) => setMode({ id, label })} region={region} name={activePlayer?.name ?? ''} tag={activePlayer?.tag ?? ''} refreshKey={nameHistoryRefreshVersion}/>
                  <ActSelector selectedAct={act.id} onActChange={(id, label, seasonKey) => setAct({ id, label, seasonKey })} onDefaultResolved={handleDefaultActResolved} region={region} name={activePlayer?.name ?? ''} tag={activePlayer?.tag ?? ''} mmr={mmr} mmrLoading={rankLoading} />
                </div>
              </div>
            </section>
            {region && activePlayer?.name && activePlayer.tag && actReady && (
              <div className="dashboard-split">
                <aside className="dashboard-aside" aria-label="Rank and insights">
                  <RankHistory region={region} name={activePlayer.name} tag={activePlayer.tag} actId={act.id} refreshKey={sidePanelRefreshKey} />
                  <PlayerInsights region={region} name={activePlayer.name} tag={activePlayer.tag} actId={act.id} mode={mode.id} refreshKey={sidePanelRefreshKey} onOpenPlayer={openPlayerByPuuid} />
                </aside>
                <div className="dashboard-main">
                  <MatchHistory puuid={profile?.puuid ?? player.puuid} region={region} playerName={activePlayer.name} playerTag={activePlayer.tag} selectedAct={act.id} selectedMode={mode.id} onRefreshingChange={setMatchesRefreshing} onRefreshComplete={handleMatchRefreshComplete} onMatchesChanged={handleMatchesChanged} />
                </div>
              </div>
            )}
          </div>
        )}
      </main>
      <footer className="page-shell footer">VALSTATS <span>·</span> Unofficial Valorant statistics</footer>
    </div>
  );
}
