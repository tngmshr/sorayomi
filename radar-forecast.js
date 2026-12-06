'use strict';

const radarForecast = (() => {
  const HOUR = 3600000;
  const MINUTE = 60000;

  function timestamp(value) {
    if (typeof value !== 'string' || !/^\d{14}$/.test(value)) return NaN;
    const iso = `${value.slice(0, 4)}-${value.slice(4, 6)}-${value.slice(6, 8)}T${value.slice(8, 10)}:${value.slice(10, 12)}:${value.slice(12, 14)}.000Z`;
    const time = Date.parse(iso);
    return Number.isFinite(time) && new Date(time).toISOString() === iso ? time : NaN;
  }

  function selectFrames(entries, nowcastEnd) {
    const cutoff = timestamp(nowcastEnd);
    if (!Array.isArray(entries) || !Number.isFinite(cutoff)) return [];
    const eligible = [];
    for (const frame of entries) {
      if (!Array.isArray(frame?.elements) || !frame.elements.includes('rasrf')) continue;
      const base = timestamp(frame.basetime), valid = timestamp(frame.validtime);
      const lead = (valid - base) / HOUR;
      if (!Number.isInteger(lead) || base > cutoff || valid <= cutoff) continue;
      const short = lead >= 1 && lead <= 6 && (frame.member === 'immed' || frame.member === 'none');
      const long = lead >= 7 && lead <= 15 && frame.member === 'none' && base % HOUR === 0;
      if (short || long) eligible.push({ frame, base, valid, lead });
    }
    eligible.sort((a, b) => b.base - a.base || (b.frame.member === 'immed') - (a.frame.member === 'immed'));
    const byTime = new Map(), nearByLead = new Map();
    for (const entry of eligible) {
      if (!byTime.has(entry.valid)) byTime.set(entry.valid, entry);
      if (entry.lead <= 6 && !nearByLead.has(entry.lead)) nearByLead.set(entry.lead, entry);
    }
    const candidates = [...byTime.values()].sort((a, b) => a.valid - b.valid);
    const near = [...new Set([...nearByLead.values()].map((entry) => entry.valid))].sort((a, b) => a - b);
    const far = candidates.filter((entry) => entry.valid > (near.at(-1) ?? cutoff)).map((entry) => entry.valid);
    const selected = [];
    let previous = cutoff;
    for (const valid of [...near, ...far]) {
      // 発表途中などで1時間を超える間隔は、間に配信済みのコマを挟んでつなぐ。
      while (valid - previous > HOUR) {
        const between = candidates.filter((entry) => entry.valid > previous && entry.valid < valid);
        const bridge = between.filter((entry) => entry.valid <= previous + HOUR).at(-1) ?? between[0];
        if (!bridge) break;
        selected.push(bridge);
        previous = bridge.valid;
      }
      selected.push(byTime.get(valid));
      previous = valid;
    }
    return selected.map(({ frame }) => ({ ...frame, source: 'rasrf', future: true }));
  }

  function nowcastFrames(entries, element) {
    const byTime = new Map();
    for (const frame of Array.isArray(entries) ? entries : []) {
      if (!Array.isArray(frame?.elements) || !frame.elements.includes(element) ||
          !Number.isFinite(timestamp(frame.basetime)) || !Number.isFinite(timestamp(frame.validtime))) continue;
      const existing = byTime.get(frame.validtime);
      if (!existing || frame.basetime > existing.basetime) byTime.set(frame.validtime, frame);
    }
    return [...byTime.values()].sort((a, b) => a.validtime.localeCompare(b.validtime));
  }

  function recentObservations(entries) {
    const frames = nowcastFrames(entries, 'hrpns');
    const latest = timestamp(frames.at(-1)?.validtime);
    return frames.filter((frame) => timestamp(frame.validtime) >= latest - HOUR);
  }

  function closestFrameIndex(frames, target, tolerance = Infinity) {
    if (!Number.isFinite(target)) return -1;
    let index = -1, distance = Infinity;
    for (let i = 0; i < frames.length; i++) {
      const delta = Math.abs(timestamp(frames[i].validtime) - target);
      if (delta <= tolerance && (delta < distance || (delta === distance && frames[i].basetime > frames[index]?.basetime))) {
        index = i;
        distance = delta;
      }
    }
    return index;
  }

  function jumpFrameIndex(frames, target, tolerance) {
    const nowcast = frames.filter((frame) => frame.source !== 'rasrf');
    if (target <= timestamp(nowcast.at(-1)?.validtime)) {
      const nearest = closestFrameIndex(nowcast, target, tolerance);
      return nearest < 0 ? -1 : frames.indexOf(nowcast[nearest]);
    }
    // 短時間予報の有効時刻は1時間積算の終端。重なる場合は終端が先に来る区間を使う。
    const containing = frames.findIndex((frame) => {
      if (frame.source !== 'rasrf') return false;
      const end = timestamp(frame.validtime);
      return end - HOUR < target && target <= end;
    });
    return containing >= 0 ? containing : closestFrameIndex(frames, target, tolerance);
  }

  function isRecentObservation(frame, now = Date.now()) {
    const age = now - timestamp(frame?.validtime);
    return age >= 0 && age <= 15 * MINUTE;
  }

  return { timestamp, selectFrames, nowcastFrames, recentObservations, closestFrameIndex, jumpFrameIndex, isRecentObservation };
})();

if (typeof module !== 'undefined' && module.exports) module.exports = radarForecast;
