import { useEffect, useMemo, useState } from 'react';
import { ChevronDown, Map as MapIcon, Swords, Users } from 'lucide-react';
import { useSidePanel } from './useSidePanel';
import { API_BASE_URL } from './Match/utils/matchUtils';
import type { InsightRow, PartnerRow, PlayerInsightsData } from '../types/player';

type Tab = 'maps' | 'agents' | 'teammates';

const MIN_GAMES_FOR_HIGHLIGHT = 3;
const COLLAPSED_ROWS = 5;

function pct(value: number) {
  return `${value.toFixed(value % 1 === 0 ? 0 : 1)}%`;
}

function record(row: { wins: number; losses: number; draws: number }) {
  return `${row.wins}W ${row.losses}L${row.draws ? ` ${row.draws}D` : ''}`;
}

function rateTone(winRate: number) {
  if (winRate >= 55) return 'good';
  if (winRate <= 45) return 'bad';
  return 'even';
}

function WinRateBar({ value }: { value: number }) {
  return (
    <div className="insight-winrate">
      <span className={`insight-winrate-value ${rateTone(value)}`}>{pct(value)}</span>
      <span className="insight-bar" aria-hidden="true">
        <span className={`insight-bar-fill ${rateTone(value)}`} style={{ width: `${Math.min(100, Math.max(0, value))}%` }} />
      </span>
    </div>
  );
}

function image(kind: 'maps' | 'agents', id: string) {
  if (!id) return undefined;
  return kind === 'maps'
    ? `https://media.valorant-api.com/maps/${id}/listviewicon.png`
    : `https://media.valorant-api.com/agents/${id}/displayicon.png`;
}

/** Best and worst entries among those with enough games to mean something. */
function extremes(rows: InsightRow[]) {
  const eligible = rows.filter((row) => row.games >= MIN_GAMES_FOR_HIGHLIGHT && row.wins + row.losses > 0);
  if (eligible.length < 2) return { best: undefined, worst: undefined };
  const sorted = [...eligible].sort((a, b) => b.winRate - a.winRate || b.games - a.games);
  return { best: sorted[0], worst: sorted[sorted.length - 1] };
}

function BreakdownTable({ kind, rows }: { kind: 'maps' | 'agents'; rows: InsightRow[] }) {
  const { best, worst } = useMemo(() => extremes(rows), [rows]);
  const [expanded, setExpanded] = useState(false);
  const visible = expanded ? rows : rows.slice(0, COLLAPSED_ROWS);
  if (!rows.length) {
    return <p className="insight-empty">No matches for this mode and act yet.</p>;
  }
  return (
    <div className="insight-table" role="table" aria-label={kind === 'maps' ? 'Map statistics' : 'Agent statistics'}>
      <div className="insight-row insight-head" role="row">
        <span role="columnheader">{kind === 'maps' ? 'Map' : 'Agent'}</span>
        <span role="columnheader">Win rate</span>
        <span role="columnheader" className="num">Games</span>
        <span role="columnheader" className="num">K/D</span>
        <span role="columnheader" className="num hide-sm">ACS</span>
        <span role="columnheader" className="num hide-sm">ADR</span>
        <span role="columnheader" className="num hide-sm">HS%</span>
      </div>
      {visible.map((row) => {
        const art = image(kind, row.id);
        const badge = row === best ? 'Best' : row === worst ? 'Worst' : null;
        return (
          <div key={row.id || row.name} className={`insight-row ${kind}`} role="row">
            <span className="insight-name" role="cell">
              {art && (
                kind === 'maps'
                  ? <span className="insight-map-art" style={{ backgroundImage: `url(${art})` }} aria-hidden="true" />
                  : <img className="insight-agent-art" src={art} alt="" loading="lazy" />
              )}
              <span className="insight-label">
                <strong>{row.name || 'Unknown'}</strong>
                <small>{record(row)}</small>
              </span>
              {badge && <span className={`insight-badge ${badge === 'Best' ? 'good' : 'bad'}`}>{badge}</span>}
            </span>
            <span role="cell"><WinRateBar value={row.winRate} /></span>
            <span role="cell" className="num">{row.games}</span>
            <span role="cell" className={`num ${row.kd >= 1 ? 'good' : 'bad'}`}>{row.kd.toFixed(2)}</span>
            <span role="cell" className="num hide-sm">{Math.round(row.acs)}</span>
            <span role="cell" className="num hide-sm">{row.adr.toFixed(0)}</span>
            <span role="cell" className="num hide-sm">{pct(row.headshotPercent)}</span>
          </div>
        );
      })}
      {rows.length > COLLAPSED_ROWS && (
        <button type="button" className="insight-more" aria-expanded={expanded} onClick={() => setExpanded(!expanded)}>
          {expanded ? 'Show less' : `Show all ${rows.length} ${kind}`}
          <ChevronDown size={14} className={expanded ? 'flipped' : undefined} />
        </button>
      )}
    </div>
  );
}

function PartnerList({ title, rows, baseline, onOpenPlayer, showDelta }: {
  title: string;
  rows: PartnerRow[];
  baseline: number;
  onOpenPlayer: (puuid: string) => void;
  showDelta: boolean;
}) {
  return (
    <div className="insight-partners">
      <h4>{title}</h4>
      {!rows.length ? (
        <p className="insight-empty">Nobody shows up twice yet.</p>
      ) : (
        <ul>
          {rows.map((row) => {
            const delta = row.winRate - baseline;
            return (
              <li key={row.puuid}>
                <button type="button" className="insight-partner" onClick={() => onOpenPlayer(row.puuid)}
                        title={`Open ${row.name}#${row.tag}`}>
                  <span className="insight-label">
                    <strong>{row.name || 'Unknown'}<em>#{row.tag}</em></strong>
                    <small>{row.games} games · {record(row)}</small>
                  </span>
                  <span className="insight-partner-rate">
                    <span className={rateTone(row.winRate)}>{pct(row.winRate)}</span>
                    {showDelta && row.wins + row.losses > 0 && (
                      <small className={delta >= 0 ? 'good' : 'bad'}>
                        {delta >= 0 ? '+' : ''}{delta.toFixed(0)} vs your avg
                      </small>
                    )}
                  </span>
                </button>
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}

export function PlayerInsights({ region, name, tag, actId, mode, refreshKey, onOpenPlayer }: {
  region: string;
  name: string;
  tag: string;
  actId: string;
  mode: string;
  refreshKey: number;
  onOpenPlayer: (puuid: string) => void;
}) {
  const [tab, setTab] = useState<Tab>('maps');
  const [data, setData] = useState<PlayerInsightsData | null>(null);
  const [loading, setLoading] = useState(true);
  const [failed, setFailed] = useState(false);
  const panel = useSidePanel();

  useEffect(() => {
    if (!region || !name || !tag) return;
    const controller = new AbortController();
    const params = new URLSearchParams({ seasonId: actId, mode });
    setLoading(true);
    setFailed(false);
    fetch(`${API_BASE_URL}/insights/${encodeURIComponent(region)}/${encodeURIComponent(name)}/${encodeURIComponent(tag)}?${params}`,
      { signal: controller.signal })
      .then((response) => response.ok ? response.json() : Promise.reject(new Error(`Insights failed (${response.status})`)))
      .then((payload) => {
        if (payload?.status !== 200 || !payload.data) throw new Error(payload?.error || 'Insights unavailable');
        setData(payload.data as PlayerInsightsData);
      })
      .catch((error) => {
        if (error?.name === 'AbortError') return;
        console.error('Failed to load player insights', error);
        setFailed(true);
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [region, name, tag, actId, mode, refreshKey]);

  const bestMap = useMemo(() => (data ? extremes(data.maps).best : undefined), [data]);

  const tabs: { id: Tab; label: string; icon: typeof Users; count?: number }[] = [
    { id: 'maps', label: 'Maps', icon: MapIcon, count: data?.maps.length },
    { id: 'agents', label: 'Agents', icon: Swords, count: data?.agents.length },
    { id: 'teammates', label: 'Teammates', icon: Users, count: data?.teammates.length },
  ];

  return (
    <section className={`side-panel insights-panel ${panel.expanded ? 'open' : ''}`}>
      <div className="side-panel-head">
        <button type="button" className="side-panel-title" onClick={panel.toggle} disabled={!panel.collapsible}
                aria-expanded={panel.expanded}>
          <span className="eyebrow">Insights</span>
          {!panel.expanded && bestMap && (
            <span className="rank-summary"><span>Best map</span><strong>{bestMap.name}</strong><span>{pct(bestMap.winRate)}</span></span>
          )}
          {panel.collapsible && <ChevronDown size={15} className="side-panel-chevron" aria-hidden="true" />}
        </button>
      </div>
      {panel.expanded && (<>
      <div className="insight-tabs-row">
        <div className="insight-tabs" role="tablist" aria-label="Insight type">
          {tabs.map((item) => (
            <button key={item.id} type="button" role="tab" aria-selected={tab === item.id}
                    className={`insight-tab ${tab === item.id ? 'active' : ''}`} onClick={() => setTab(item.id)}>
              <item.icon size={13} />{item.label}
              {item.count ? <span className="insight-tab-count">{item.count}</span> : null}
            </button>
          ))}
        </div>
      </div>
      <div className="insight-body side-panel-body">
        {loading && !data ? (
          <div className="insight-skeleton">{[1, 2, 3, 4].map((i) => <div key={i} className="animate-pulse" />)}</div>
        ) : failed && !data ? (
          <p className="insight-empty">Insights could not be loaded right now.</p>
        ) : data && (
          <div className={loading ? 'insight-content is-refreshing' : 'insight-content'}>
            {tab === 'maps' && <BreakdownTable kind="maps" rows={data.maps} />}
            {tab === 'agents' && <BreakdownTable kind="agents" rows={data.agents} />}
            {tab === 'teammates' && (
              <>
                <div className="insight-partners-grid">
                  <PartnerList title="Played with" rows={data.teammates} baseline={data.social.winRate}
                               onOpenPlayer={onOpenPlayer} showDelta />
                  <PartnerList title="Played against" rows={data.opponents} baseline={data.social.winRate}
                               onOpenPlayer={onOpenPlayer} showDelta={false} />
                </div>
                <p className="insight-footnote">
                  Based on {data.social.matchesAnalyzed} of your last {data.social.matchesConsidered} matches
                  with a full scoreboard · players seen at least twice. Coverage grows as more matches are viewed.
                </p>
              </>
            )}
          </div>
        )}
      </div>
      </>)}
    </section>
  );
}
