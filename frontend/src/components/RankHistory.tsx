import { useEffect, useMemo, useRef, useState } from 'react';
import type { KeyboardEvent, PointerEvent } from 'react';
import { ChevronDown, LineChart, Table2, TrendingDown, TrendingUp } from 'lucide-react';
import { API_BASE_URL } from './Match/utils/matchUtils';
import type { RankHistoryData, RankPoint } from '../types/player';
import { useSidePanel } from './useSidePanel';

const TIER_SET = '03621f52-342b-cf4e-4f86-9350a49c6d04';
const TIER_NAMES = [
  'Unrated', '', '', 'Iron 1', 'Iron 2', 'Iron 3', 'Bronze 1', 'Bronze 2', 'Bronze 3',
  'Silver 1', 'Silver 2', 'Silver 3', 'Gold 1', 'Gold 2', 'Gold 3', 'Platinum 1', 'Platinum 2', 'Platinum 3',
  'Diamond 1', 'Diamond 2', 'Diamond 3', 'Ascendant 1', 'Ascendant 2', 'Ascendant 3',
  'Immortal 1', 'Immortal 2', 'Immortal 3', 'Radiant',
];
const SHORT: Record<string, string> = {
  Iron: 'Iron', Bronze: 'Brz', Silver: 'Silv', Gold: 'Gold', Platinum: 'Plat',
  Diamond: 'Dia', Ascendant: 'Asc', Immortal: 'Imm', Radiant: 'Rad',
};

const HEIGHT = 176;
const PAD = { top: 12, right: 14, bottom: 24, left: 58 };

function shortTier(name: string) {
  const [word, level] = name.split(' ');
  return `${SHORT[word] ?? word}${level ? ` ${level}` : ''}`;
}

function tierIcon(tier: number) {
  return `https://media.valorant-api.com/competitivetiers/${TIER_SET}/${tier}/smallicon.png`;
}

/** Season ids are UUIDs; anything else (Henrik sometimes sends "0") means unknown. */
function validSeason(id: string | undefined) {
  return Boolean(id && id.length >= 32);
}

function signed(value: number) {
  return `${value > 0 ? '+' : value < 0 ? '−' : '±'}${Math.abs(value)}`;
}

function axisDate(seconds: number, longRange: boolean) {
  return new Date(seconds * 1000).toLocaleDateString(undefined, longRange ? { month: 'short', year: 'numeric' } : { month: 'short', day: 'numeric' });
}

function formatDate(seconds: number, withTime = false) {
  return new Date(seconds * 1000).toLocaleString(undefined, withTime
    ? { month: 'short', day: 'numeric', year: 'numeric', hour: 'numeric', minute: '2-digit' }
    : { month: 'short', day: 'numeric' });
}

function resultLabel(point: RankPoint) {
  const word = point.result === 'win' ? 'Win' : point.result === 'loss' ? 'Loss' : point.result === 'draw' ? 'Draw' : '';
  return [word, point.score].filter(Boolean).join(' ');
}

function Delta({ value }: { value: number }) {
  const Icon = value >= 0 ? TrendingUp : TrendingDown;
  return (
    <span className={`rank-delta ${value > 0 ? 'good' : value < 0 ? 'bad' : ''}`}>
      <Icon size={12} aria-hidden="true" />{signed(value)} RR
    </span>
  );
}

function useWidth<T extends HTMLElement>() {
  const ref = useRef<T>(null);
  const [width, setWidth] = useState(0);
  useEffect(() => {
    if (!ref.current) return;
    const observer = new ResizeObserver(([entry]) => setWidth(Math.round(entry.contentRect.width)));
    observer.observe(ref.current);
    return () => observer.disconnect();
  }, []);
  return [ref, width] as const;
}

function RankChart({ points }: { points: RankPoint[] }) {
  const [frameRef, width] = useWidth<HTMLDivElement>();
  const [active, setActive] = useState<number | null>(null);

  const geometry = useMemo(() => {
    if (!width || !points.length) return null;
    const plotW = width - PAD.left - PAD.right;
    const plotH = HEIGHT - PAD.top - PAD.bottom;
    const elos = points.map((point) => point.elo);
    let lo = Math.floor(Math.min(...elos) / 100) * 100;
    let hi = Math.ceil((Math.max(...elos) + 1) / 100) * 100;
    if (hi - lo < 200) { lo = Math.max(0, lo - 100); hi = Math.max(hi, lo + 200); }
    const x = (i: number) => PAD.left + (points.length === 1 ? plotW / 2 : (i * plotW) / (points.length - 1));
    const inset = 4; // keep the 2px line off the top and bottom edges
    const y = (elo: number) => PAD.top + inset + (plotH - inset * 2) * (1 - (elo - lo) / (hi - lo));

    // One band per tier (100 RR). Name each band the way the player's own games
    // named it, so older episodes (before Ascendant existed) read correctly.
    const namesByTier = new Map<number, string>();
    points.forEach((point) => namesByTier.set(point.tier, point.tierName));
    const bandCount = (hi - lo) / 100;
    const bandPx = plotH / bandCount;
    const labelEvery = Math.max(1, Math.ceil(18 / bandPx));
    const bands = Array.from({ length: bandCount }, (_, i) => {
      const start = lo + i * 100;
      const tier = Math.min(27, Math.floor(start / 100) + 3);
      return {
        start, tier, y: y(start + 50), showLabel: i % labelEvery === 0,
        name: namesByTier.get(tier) || TIER_NAMES[tier] || '',
      };
    });

    const line = points.map((point, i) => `${i ? 'L' : 'M'}${x(i).toFixed(1)},${y(point.elo).toFixed(1)}`).join('');
    const area = `${line}L${x(points.length - 1).toFixed(1)},${PAD.top + plotH}L${x(0).toFixed(1)},${PAD.top + plotH}Z`;

    // Act boundaries: a hairline where the act changes, labelled when there is room.
    // Games with no recorded act are skipped, so a gap in the data never reads as a new act.
    const acts: { x: number; label: string; showLabel: boolean }[] = [];
    const shortNames = new Map<string, string>();
    points.forEach((point) => {
      if (validSeason(point.seasonId) && point.seasonShort) shortNames.set(point.seasonId, point.seasonShort);
    });
    let currentAct = '';
    let currentIndex = -1;
    points.forEach((point, i) => {
      const act = validSeason(point.seasonId) ? point.seasonId : point.seasonShort;
      if (!act) return;
      if (currentAct && act !== currentAct) {
        const label = point.seasonShort || shortNames.get(point.seasonId) || '';
        acts.push({ x: (x(currentIndex) + x(i)) / 2, label, showLabel: false });
      }
      currentAct = act;
      currentIndex = i;
    });
    acts.forEach((act, i) => {
      const next = acts[i + 1]?.x ?? PAD.left + plotW;
      act.showLabel = Boolean(act.label) && next - act.x > 40;
    });

    return { plotW, plotH, lo, hi, x, y, bands, line, area, acts };
  }, [points, width]);

  const pick = (event: PointerEvent<SVGSVGElement>) => {
    if (!geometry || points.length === 0) return;
    const box = event.currentTarget.getBoundingClientRect();
    const px = event.clientX - box.left - PAD.left;
    const step = points.length === 1 ? 1 : geometry.plotW / (points.length - 1);
    setActive(Math.max(0, Math.min(points.length - 1, Math.round(px / step))));
  };

  const onKey = (event: KeyboardEvent<SVGSVGElement>) => {
    if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
      event.preventDefault();
      const delta = event.key === 'ArrowLeft' ? -1 : 1;
      setActive((current) => Math.max(0, Math.min(points.length - 1, (current ?? points.length - 1) + delta)));
    } else if (event.key === 'Escape') {
      setActive(null);
    }
  };

  const last = points[points.length - 1];
  const longRange = last.timestamp - points[0].timestamp > 300 * 86400;
  const focus = active === null ? null : points[active];
  const tipLeft = geometry && active !== null ? geometry.x(active) : 0;

  return (
    <div className="rank-chart" ref={frameRef}>
      {geometry && (
        <svg width={width} height={HEIGHT} role="img" tabIndex={0}
             aria-label={`Rank rating over ${points.length} games, now ${last.tierName} ${last.rankingInTier} RR. Use left and right arrow keys to step through games.`}
             onPointerMove={pick} onPointerDown={pick} onPointerLeave={() => setActive(null)}
             onKeyDown={onKey} onBlur={() => setActive(null)}>
          <defs>
            <clipPath id="rank-plot-clip">
              <rect x={PAD.left} y={PAD.top - 6} width={geometry.plotW} height={geometry.plotH + 12} />
            </clipPath>
          </defs>
          {geometry.bands.map((band) => (
            <g key={band.start}>
              <line className="rank-grid" x1={PAD.left} x2={PAD.left + geometry.plotW}
                    y1={geometry.y(band.start)} y2={geometry.y(band.start)} />
              {band.showLabel && (
                <>
                  <image href={tierIcon(band.tier)} x={4} y={band.y - 7} width={14} height={14} />
                  <text className="rank-axis" x={22} y={band.y} dominantBaseline="middle">{shortTier(band.name)}</text>
                </>
              )}
            </g>
          ))}
          <line className="rank-grid" x1={PAD.left} x2={PAD.left + geometry.plotW}
                y1={geometry.y(geometry.hi)} y2={geometry.y(geometry.hi)} />
          {geometry.acts.map((act) => (
            <g key={act.x}>
              <line className="rank-act" x1={act.x} x2={act.x} y1={PAD.top} y2={PAD.top + geometry.plotH} />
              {act.showLabel && <text className="rank-axis" x={act.x + 4} y={PAD.top + 8}>{act.label.toUpperCase()}</text>}
            </g>
          ))}
          <g clipPath="url(#rank-plot-clip)">
            <path className="rank-area" d={geometry.area} />
            <path className="rank-line" d={geometry.line} />
          </g>
          <text className="rank-axis" x={PAD.left} y={HEIGHT - 6}>{axisDate(points[0].timestamp, longRange)}</text>
          <text className="rank-axis" x={PAD.left + geometry.plotW} y={HEIGHT - 6} textAnchor="end">
            {axisDate(last.timestamp, longRange)}
          </text>
          {active !== null && (
            <line className="rank-crosshair" x1={tipLeft} x2={tipLeft} y1={PAD.top} y2={PAD.top + geometry.plotH} />
          )}
          {(active === null ? [points.length - 1] : [active]).map((i) => (
            <circle key={i} className="rank-dot" cx={geometry.x(i)} cy={geometry.y(points[i].elo)} r={4} />
          ))}
        </svg>
      )}
      {geometry && focus && (
        <div className={`rank-tooltip ${tipLeft > width / 2 ? 'left' : ''}`} style={{ left: tipLeft }} role="status">
          <div className="rank-tooltip-head">
            <img src={tierIcon(focus.tier)} alt="" />
            <strong>{focus.tierName} · {focus.rankingInTier} RR</strong>
          </div>
          <Delta value={focus.rrChange} />
          <span>{[focus.map, focus.agentName, resultLabel(focus)].filter(Boolean).join(' · ')}</span>
          <small>{formatDate(focus.timestamp, true)}</small>
        </div>
      )}
    </div>
  );
}

function RankTable({ points }: { points: RankPoint[] }) {
  return (
    <div className="rank-table-wrap">
      <table className="rank-table">
        <thead>
          <tr><th>Date</th><th>Game</th><th className="num">RR</th><th>Rank after</th></tr>
        </thead>
        <tbody>
          {[...points].reverse().map((point) => (
            <tr key={point.matchId}>
              <td>{formatDate(point.timestamp)}</td>
              <td>{[point.map, resultLabel(point)].filter(Boolean).join(' · ') || '—'}</td>
              <td className="num"><Delta value={point.rrChange} /></td>
              <td>{shortTier(point.tierName)} · {point.rankingInTier}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export function RankHistory({ region, name, tag, actId, refreshKey }: {
  region: string;
  name: string;
  tag: string;
  actId: string;
  refreshKey: number;
}) {
  const [data, setData] = useState<RankHistoryData | null>(null);
  const [loading, setLoading] = useState(true);
  const [failed, setFailed] = useState(false);
  const [view, setView] = useState<'graph' | 'table'>('graph');
  const panel = useSidePanel();

  useEffect(() => {
    if (!region || !name || !tag) return;
    const controller = new AbortController();
    setLoading(true);
    setFailed(false);
    fetch(`${API_BASE_URL}/rank-history/${encodeURIComponent(region)}/${encodeURIComponent(name)}/${encodeURIComponent(tag)}?${new URLSearchParams({ seasonId: actId })}`,
      { signal: controller.signal })
      .then((response) => response.ok ? response.json() : Promise.reject(new Error(`Rank history failed (${response.status})`)))
      .then((payload) => {
        if (payload?.status !== 200 || !payload.data) throw new Error(payload?.error || 'Rank history unavailable');
        setData(payload.data as RankHistoryData);
      })
      .catch((error) => {
        if (error?.name === 'AbortError') return;
        console.error('Failed to load rank history', error);
        setFailed(true);
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [region, name, tag, actId, refreshKey]);

  const points = data?.points ?? [];
  const last = points[points.length - 1];
  const net = points.reduce((sum, point) => sum + point.rrChange, 0);

  const summary = last ? (
    <span className="rank-summary">
      <img src={tierIcon(last.tier)} alt="" />
      <strong>{last.tierName}</strong>
      <span>{last.rankingInTier} RR</span>
      {points.length > 1 && <Delta value={net} />}
    </span>
  ) : null;

  return (
    <section className={`side-panel rank-panel ${panel.expanded ? 'open' : ''}`}>
      <div className="side-panel-head">
        <button type="button" className="side-panel-title" onClick={panel.toggle} disabled={!panel.collapsible}
                aria-expanded={panel.expanded}>
          <span className="eyebrow">Rank rating</span>
          {!panel.expanded && summary}
          {panel.collapsible && <ChevronDown size={15} className="side-panel-chevron" aria-hidden="true" />}
        </button>
        {panel.expanded && points.length > 0 && (
          <button type="button" className="rank-view-toggle" onClick={() => setView(view === 'graph' ? 'table' : 'graph')}
                  aria-label={view === 'graph' ? 'Show games as a table' : 'Show games as a graph'}>
            {view === 'graph' ? <Table2 size={13} /> : <LineChart size={13} />}
            {view === 'graph' ? 'Table' : 'Graph'}
          </button>
        )}
      </div>
      {panel.expanded && (
        <div className="side-panel-body">
          {loading && !data ? (
            <div className="rank-skeleton animate-pulse" />
          ) : failed && !data ? (
            <p className="insight-empty">Rank history could not be loaded right now.</p>
          ) : !points.length ? (
            <p className="insight-empty">No ranked games with RR data for this act yet. New games appear after they finish syncing.</p>
          ) : (
            <div className={loading ? 'insight-content is-refreshing' : 'insight-content'}>
              <div className="rank-headline">
                {summary}
                {points.length > 1 && <small>over {points.length} games</small>}
              </div>
              {view === 'graph' ? <RankChart points={points} /> : <RankTable points={points} />}
            </div>
          )}
        </div>
      )}
    </section>
  );
}
