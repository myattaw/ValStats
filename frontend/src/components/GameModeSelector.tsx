import { useEffect, useState } from 'react';
import { Gamepad2 } from 'lucide-react';
import { API_BASE_URL } from './Match/utils/matchUtils';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from './ui/select';

type GameMode = { value: string; label: string };

const ALL_MODES: GameMode = { value: 'all', label: 'All Modes' };
const COMPETITIVE: GameMode = { value: 'competitive', label: 'Competitive' };
const DEFAULT_MODES = [ALL_MODES, COMPETITIVE];
const RETRY_DELAYS = [2000, 5000, 10000];

const cacheKey = (region: string, name: string, tag: string) =>
  `valstats:modes:${region}:${name}#${tag}`.toLowerCase();

function readCachedModes(key: string): GameMode[] {
  try {
    const parsed = JSON.parse(localStorage.getItem(key) ?? '[]');
    return Array.isArray(parsed) ? parsed.filter((mode) => mode?.value && mode?.label) : [];
  } catch {
    return [];
  }
}

/** Union of mode lists: a short or failed response never removes modes already known. */
function mergeModes(...lists: GameMode[][]): GameMode[] {
  const byValue = new Map<string, GameMode>();
  for (const list of lists) for (const mode of list) {
    if (mode.value !== ALL_MODES.value && !byValue.has(mode.value)) byValue.set(mode.value, mode);
  }
  const rest = [...byValue.values()]
    .filter((mode) => mode.value !== COMPETITIVE.value)
    .sort((a, b) => a.label.localeCompare(b.label));
  return [ALL_MODES, byValue.get(COMPETITIVE.value) ?? COMPETITIVE, ...rest];
}

export function GameModeSelector({ value, onChange, region, name, tag, refreshKey = 0 }: {
  value: string;
  onChange: (value: string, label: string) => void;
  region: string;
  name: string;
  tag: string;
  refreshKey?: number;
}) {
  const [modes, setModes] = useState<GameMode[]>(DEFAULT_MODES);

  // Show the last known list for this player immediately on load.
  useEffect(() => {
    setModes(region && name && tag ? mergeModes(readCachedModes(cacheKey(region, name, tag))) : DEFAULT_MODES);
  }, [region, name, tag]);

  useEffect(() => {
    if (!region || !name || !tag) return;
    const key = cacheKey(region, name, tag);
    const controller = new AbortController();
    let timer: number | undefined;

    const load = async (attempt: number) => {
      try {
        const response = await fetch(
          `${API_BASE_URL}/modes/${encodeURIComponent(region)}/${encodeURIComponent(name)}/${encodeURIComponent(tag)}`,
          { signal: controller.signal });
        if (!response.ok) throw new Error(`Failed to load modes (${response.status})`);
        const data = await response.json();
        if (!Array.isArray(data)) throw new Error('Invalid modes response');
        const merged = mergeModes(readCachedModes(key), data);
        localStorage.setItem(key, JSON.stringify(merged.filter((mode) => mode.value !== ALL_MODES.value)));
        setModes(merged);
      } catch (error: any) {
        if (error?.name === 'AbortError') return;
        console.error('Failed to load game modes', error);
        if (attempt < RETRY_DELAYS.length) {
          timer = window.setTimeout(() => void load(attempt + 1), RETRY_DELAYS[attempt]);
        }
      }
    };

    void load(0);
    return () => {
      controller.abort();
      if (timer) window.clearTimeout(timer);
    };
  }, [region, name, tag, refreshKey]);

  // Keep the current selection visible even before its mode appears in the list.
  const options = modes.some((mode) => mode.value === value)
    ? modes
    : [...modes, { value, label: value.replace(/^\w/, (c) => c.toUpperCase()) }];

  return (
    <div className="filter-control">
      <span>Game mode</span>
      <Select value={value} onValueChange={(next) => {
        const selected = options.find((mode) => mode.value === next);
        onChange(next, selected?.label ?? next);
      }}>
        <SelectTrigger className="filter-trigger mode-selector"><Gamepad2 size={14}/><SelectValue placeholder="Game mode"/></SelectTrigger>
        <SelectContent compact className="bg-[#1a1a1a] border-[#2a2a2a]">
          {options.map((mode) => <SelectItem key={mode.value} value={mode.value}>{mode.label}</SelectItem>)}
        </SelectContent>
      </Select>
    </div>
  );
}
