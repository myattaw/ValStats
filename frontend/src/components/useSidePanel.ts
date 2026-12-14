import { useEffect, useState } from 'react';

/** Wide screens show the sidebar beside match history; narrower ones stack it above. */
export const SIDEBAR_QUERY = '(min-width: 1200px)';

/**
 * Open/closed state for a sidebar panel. Beside match history the panels are always
 * open; stacked above it they start collapsed so recent matches stay near the top.
 */
export function useSidePanel() {
  const [wide, setWide] = useState(() => typeof window === 'undefined' || window.matchMedia(SIDEBAR_QUERY).matches);
  const [open, setOpen] = useState(false);

  useEffect(() => {
    const query = window.matchMedia(SIDEBAR_QUERY);
    const update = () => setWide(query.matches);
    query.addEventListener('change', update);
    return () => query.removeEventListener('change', update);
  }, []);

  return { expanded: wide || open, collapsible: !wide, toggle: () => setOpen((value) => !value) };
}
