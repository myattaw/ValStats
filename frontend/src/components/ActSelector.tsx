import { useEffect, useRef, useState } from 'react';
import type { MmrData } from '../types/player';
import { Calendar } from 'lucide-react';
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "./ui/select";

import { API_BASE_URL } from "./Match/utils/matchUtils";

interface Act {
    /** Season UUID: the id stored matches, stats and MMR lookups are keyed by. */
    value: string;
    label: string;
    /** Henrik's short key (e.g. "e11a3"), used to read MMR by_season. */
    seasonKey?: string;
}

interface ActSelectorProps {
    selectedAct: string;
    onActChange: (id: string, label: string, seasonKey?: string) => void;
    /** Called once per player when the default act has been decided. */
    onDefaultResolved?: () => void;
    region: string;
    name: string;
    tag: string;
    mmr?: MmrData | null;
    mmrLoading?: boolean;
}

const ALL_ACTS: Act = { value: 'all', label: 'All Acts' };

function seasonKeyOf(text: string) {
    const compact = text.match(/e(\d+)a(\d+)/i);
    if (compact) return `e${compact[1]}a${compact[2]}`;
    const long = text.match(/episode\s*(\d+).*act\s*(\d+)/i);
    return long ? `e${long[1]}a${long[2]}` : undefined;
}

export function ActSelector({
                                selectedAct,
                                onActChange,
                                onDefaultResolved,
                                region,
                                name,
                                tag,
                                mmr,
                                mmrLoading = false
                            }: ActSelectorProps) {
    // Acts the player has stored matches in, newest game first (from the API).
    const [acts, setActs] = useState<Act[] | null>(null);
    const defaultDecided = useRef(false);

    // Reset when the player changes.
    useEffect(() => {
        defaultDecided.current = false;
        setActs(null);
        onActChange(ALL_ACTS.value, ALL_ACTS.label);
    }, [region, name, tag]);

    useEffect(() => {
        if (!region || !name || !tag) return;
        const controller = new AbortController();
        fetch(`${API_BASE_URL}/acts/${encodeURIComponent(region)}/${encodeURIComponent(name)}/${encodeURIComponent(tag)}`,
            { signal: controller.signal })
            .then((res) => res.ok ? res.json() : Promise.reject(new Error(`Failed to fetch acts (${res.status})`)))
            .then((payload) => {
                const rows: Array<Act & { key?: string; code?: string }> =
                    Array.isArray(payload?.data) ? payload.data : Array.isArray(payload) ? payload : [];
                setActs(rows.filter((act) => act?.value).map((act) => ({
                    value: act.value,
                    label: act.label,
                    seasonKey: act.seasonKey || act.key || act.code || seasonKeyOf(`${act.value} ${act.label}`),
                })));
            })
            .catch((error) => {
                if (error?.name === 'AbortError') return;
                console.error("Failed to load acts", error);
                setActs([]);
            });
        return () => controller.abort();
    }, [region, name, tag]);

    // Default once per player to the newest act the player played ranked in
    // that also has stored matches; otherwise their newest act; else All Acts.
    useEffect(() => {
        if (defaultDecided.current || acts === null || mmrLoading) return;
        defaultDecided.current = true;
        const rankedKeys = new Set(Object.entries(mmr?.by_season ?? {})
            .filter(([, season]) => !season.error)
            .map(([key]) => key.toLowerCase()));
        const choice = acts.find((act) => act.seasonKey && rankedKeys.has(act.seasonKey.toLowerCase())) ?? acts[0];
        if (choice && selectedAct === ALL_ACTS.value) onActChange(choice.value, choice.label, choice.seasonKey);
        onDefaultResolved?.();
    }, [acts, mmr, mmrLoading, selectedAct]);

    const options = [ALL_ACTS, ...(acts ?? [])];

    return (
        <div className="filter-control">
            <span>Act</span>
            <Select
                value={selectedAct}
                onValueChange={(value) => {
                    const selected = options.find(a => a.value === value);
                    onActChange(value, selected?.label || ALL_ACTS.label, selected?.seasonKey);
                }}
            >
                <SelectTrigger
                    className="filter-trigger"
                >
                    <Calendar className="w-3.5 h-3.5" />
                    <SelectValue
                        placeholder="Select Act"
                        className="truncate text-sm"
                    />
                </SelectTrigger>

                <SelectContent compact className="bg-[#1a1a1a] border-[#2a2a2a]">
                    {options.map((act) => (
                        <SelectItem
                            key={act.value}
                            value={act.value}
                            className="text-sm text-white hover:bg-[#242424] focus:bg-[#242424] focus:text-white"
                        >
                            {act.label}
                        </SelectItem>
                    ))}
                </SelectContent>
            </Select>
        </div>
    );
}
