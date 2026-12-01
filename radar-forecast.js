'use strict';

const radarForecast = (() => {
  const HOUR = 3600000;

  function timestamp(value) {
    if (typeof value !== 'string' || !/^\d{14}$/.test(value)) return NaN;
    const iso = `${value.slice(0, 4)}-${value.slice(4, 6)}-${value.slice(6, 8)}T${value.slice(8, 10)}:${value.slice(10, 12)}:${value.slice(12, 14)}.000Z`;
    const time = Date.parse(iso);
    return Number.isFinite(time) && new Date(time).toISOString() === iso ? time : NaN;
  }

  function selectFrames(entries, nowcastEnd) {
    const cutoff = timestamp(nowcastEnd);
    if (!Array.isArray(entries) || !Number.isFinite(cutoff)) return [];
    const short = [], long = [];
    for (const frame of entries) {
      if (frame?.member !== 'none' || !Array.isArray(frame.elements) || !frame.elements.includes('rasrf')) continue;
      const base = timestamp(frame.basetime), valid = timestamp(frame.validtime);
      const lead = (valid - base) / HOUR;
      if (!Number.isInteger(lead) || base > cutoff) continue;
      const entry = { frame, base, valid };
      if (lead >= 1 && lead <= 6) short.push(entry);
      if (lead >= 7 && lead <= 15 && base % HOUR === 0) long.push(entry);
    }

    function selectRun(group, first, last, after) {
      if (!group.length) return [];
      const base = Math.max(...group.map((entry) => entry.base));
      const byTime = new Map();
      for (const entry of group) {
        const lead = (entry.valid - base) / HOUR;
        if (!Number.isInteger(lead) || lead < first || lead > last || entry.valid <= after) continue;
        const existing = byTime.get(entry.valid);
        if (!existing || entry.base > existing.base) byTime.set(entry.valid, entry);
      }
      return [...byTime.values()].sort((a, b) => a.valid - b.valid);
    }

    const near = selectRun(short, 2, 6, cutoff);
    const far = selectRun(long, 7, 15, near.at(-1)?.valid ?? cutoff);
    return [...near, ...far].map(({ frame }) => ({ ...frame, source: 'rasrf', future: true }));
  }

  return { timestamp, selectFrames };
})();

if (typeof module !== 'undefined' && module.exports) module.exports = radarForecast;
