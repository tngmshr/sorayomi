'use strict';

const radarForecast = (() => {
  const HOUR = 3600000;
  const MINUTE = 60000;
  const NOWCAST_ZOOM = 10;
  const NOWCAST_TILE_SIZE = 256;
  const NOWCAST_THRESHOLD_MM = 1;
  const NOWCAST_MAX_AGE_MS = 20 * MINUTE;
  const NOWCAST_MAX_HORIZON_MS = 60 * MINUTE;
  const NOWCAST_LEVELS = Object.freeze([
    Object.freeze({ level: 0, minMm: 0, label: '降水なし', color: null }),
    Object.freeze({ level: 1, minMm: 0, label: '0〜1mm/h未満', color: '#f2f2ff', rgb: Object.freeze([242, 242, 255]) }),
    Object.freeze({ level: 2, minMm: 1, label: '1〜5mm/h', color: '#a0d2ff', rgb: Object.freeze([160, 210, 255]) }),
    Object.freeze({ level: 3, minMm: 5, label: '5〜10mm/h', color: '#218cff', rgb: Object.freeze([33, 140, 255]) }),
    Object.freeze({ level: 4, minMm: 10, label: '10〜20mm/h', color: '#0041ff', rgb: Object.freeze([0, 65, 255]) }),
    Object.freeze({ level: 5, minMm: 20, label: '20〜30mm/h', color: '#faf500', rgb: Object.freeze([250, 245, 0]) }),
    Object.freeze({ level: 6, minMm: 30, label: '30〜50mm/h', color: '#ff9900', rgb: Object.freeze([255, 153, 0]) }),
    Object.freeze({ level: 7, minMm: 50, label: '50〜80mm/h', color: '#ff2800', rgb: Object.freeze([255, 40, 0]) }),
    Object.freeze({ level: 8, minMm: 80, label: '80mm/h以上', color: '#b40068', rgb: Object.freeze([180, 0, 104]) }),
  ]);
  const NOWCAST_COLOR_MAP = new Map(
    NOWCAST_LEVELS.slice(1).map((entry) => [(entry.rgb[0] << 16) | (entry.rgb[1] << 8) | entry.rgb[2], entry])
  );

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

  function isByte(value) {
    return Number.isInteger(value) && value >= 0 && value <= 255;
  }

  function classifyNowcastPixel(r, g, b, a) {
    if (!isByte(r) || !isByte(g) || !isByte(b) || !isByte(a)) return null;
    if (a === 0) return NOWCAST_LEVELS[0];
    if (a !== 255) return null;
    return NOWCAST_COLOR_MAP.get((r << 16) | (g << 8) | b) ?? null;
  }

  function latLonToNowcastTile(lat, lon) {
    if (!Number.isFinite(lat) || !Number.isFinite(lon) || Math.abs(lat) > 85.05112878 || Math.abs(lon) > 180) {
      return null;
    }
    const n = 1 << NOWCAST_ZOOM;
    const xFloat = ((lon + 180) / 360) * n;
    const latRad = (lat * Math.PI) / 180;
    const yFloat = ((1 - Math.log(Math.tan(latRad) + 1 / Math.cos(latRad)) / Math.PI) / 2) * n;
    const x = Math.min(n - 1, Math.max(0, Math.floor(xFloat)));
    const y = Math.min(n - 1, Math.max(0, Math.floor(yFloat)));
    const px = Math.min(NOWCAST_TILE_SIZE - 1, Math.max(0, Math.floor((xFloat - x) * NOWCAST_TILE_SIZE)));
    const py = Math.min(NOWCAST_TILE_SIZE - 1, Math.max(0, Math.floor((yFloat - y) * NOWCAST_TILE_SIZE)));
    return { z: NOWCAST_ZOOM, x, y, px, py };
  }

  function selectNowcastPointFrames(n1Entries, n2Entries) {
    const latestN1 = nowcastFrames(n1Entries, 'hrpns').at(-1) ?? null;
    const n2 = nowcastFrames(n2Entries, 'hrpns').filter((frame) => {
      const lead = timestamp(frame.validtime) - timestamp(frame.basetime);
      return lead >= 0 && lead <= NOWCAST_MAX_HORIZON_MS;
    });
    const combined = nowcastFrames([...(latestN1 ? [latestN1] : []), ...n2], 'hrpns');
    return latestN1 ? combined.filter((frame) => frame.validtime >= latestN1.validtime) : combined;
  }

  function evaluateNowcastOutlook(frames, levels, now = Date.now()) {
    if (!Array.isArray(frames) || !Array.isArray(levels) || !frames.length || frames.length !== levels.length || !Number.isFinite(now)) {
      return { kind: 'unknown' };
    }
    const byValid = new Map();
    let latestBase = -Infinity;
    for (let i = 0; i < frames.length; i++) {
      const frame = frames[i];
      const base = timestamp(frame?.basetime);
      const valid = timestamp(frame?.validtime);
      if (!Number.isFinite(base) || !Number.isFinite(valid)) return { kind: 'unknown' };
      if (base > latestBase) latestBase = base;
      const entry = { frame, level: levels[i], base, valid };
      const existing = byValid.get(valid);
      if (!existing || base >= existing.base) byValid.set(valid, entry);
    }
    if (!Number.isFinite(latestBase) || now - latestBase > NOWCAST_MAX_AGE_MS) return { kind: 'unknown' };
    const entries = [...byValid.values()].sort((a, b) => a.valid - b.valid);
    let current = null;
    for (const entry of entries) {
      if (entry.valid <= now) current = entry;
      else break;
    }
    if (!current) return { kind: 'unknown' };
    const future = entries.filter((entry) => entry.valid > now && entry.valid <= now + NOWCAST_MAX_HORIZON_MS && entry.valid - entry.base <= NOWCAST_MAX_HORIZON_MS);
    if (!future.length) return { kind: 'unknown' };
    const timeline = [current, ...future];
    if (timeline.some((entry) => !entry.level || typeof entry.level.minMm !== 'number')) return { kind: 'unknown' };
    const basetime = timeline.reduce((latest, entry) => (entry.base > latest.base ? entry : latest)).frame.basetime;
    const isWet = (level) => level.minMm >= NOWCAST_THRESHOLD_MM;
    const baseResult = { basetime, current, future, timeline, thresholdMm: NOWCAST_THRESHOLD_MM };
    if (!isWet(current.level)) {
      const hit = future.find((entry) => isWet(entry.level));
      if (hit) {
        return {
          kind: 'start',
          ...baseResult,
          targetTime: hit.valid,
          targetValidtime: hit.frame.validtime,
          minutesAfter: Math.max(1, Math.round((hit.valid - now) / MINUTE)),
        };
      }
      const last = future.at(-1);
      return { kind: 'none', ...baseResult, untilTime: last.valid, untilValidtime: last.frame.validtime };
    }
    const hit = future.find((entry) => !isWet(entry.level));
    if (hit) {
      return {
        kind: 'stop',
        ...baseResult,
        targetTime: hit.valid,
        targetValidtime: hit.frame.validtime,
        minutesAfter: Math.max(1, Math.round((hit.valid - now) / MINUTE)),
      };
    }
    const last = future.at(-1);
    return { kind: 'continues', ...baseResult, untilTime: last.valid, untilValidtime: last.frame.validtime };
  }

  function formatNowcastTime(ms) {
    if (!Number.isFinite(ms)) return '--:--';
    const jst = new Date(ms + 9 * HOUR);
    return `${String(jst.getUTCHours()).padStart(2, '0')}:${String(jst.getUTCMinutes()).padStart(2, '0')}`;
  }

  function formatNowcastMessage(result) {
    switch (result?.kind) {
      case 'outside':
        return 'この地点は降水ナウキャストの対象外です（国外など）';
      case 'loading':
        return '雨雲の予測を読み込み中…';
      case 'start':
        return `${formatNowcastTime(result.targetTime)}（約${result.minutesAfter}分後）に雨や雪が降り出す見込み`;
      case 'stop':
        return `${formatNowcastTime(result.targetTime)}（約${result.minutesAfter}分後）に1mm/h未満になる見込み`;
      case 'none':
        return `${formatNowcastTime(result.untilTime)}まで、1mm/h以上の予測はありません`;
      case 'continues':
        return `${formatNowcastTime(result.untilTime)}まで、1mm/h以上の雨や雪が続く予測です`;
      default:
        return '雨雲の予測を取得できませんでした';
    }
  }

  return {
    timestamp, selectFrames, nowcastFrames, recentObservations, closestFrameIndex, jumpFrameIndex, isRecentObservation,
    NOWCAST_THRESHOLD_MM, NOWCAST_LEVELS, classifyNowcastPixel, latLonToNowcastTile,
    selectNowcastPointFrames, evaluateNowcastOutlook, formatNowcastTime, formatNowcastMessage,
  };
})();

if (typeof module !== 'undefined' && module.exports) module.exports = radarForecast;
