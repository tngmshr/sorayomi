/* そらよみ — 無料の天気予報 PWA
   予報: Open-Meteo・気象庁 / 警報・雨雲・雷: 気象庁 / 地名: 国土地理院 */
'use strict';

const VERSION = '1.16.0';
const STALE_MS = 10 * 60 * 1000;
const FORECAST_AGE_MS = 30 * 60 * 1000;
const HOUR_MS = 60 * 60 * 1000;
const RADAR_REFRESH_MS = 5 * 60 * 1000;
const CHART_STEP = 57;
const ANDROID = window.SorayomiAndroid;
const MOCK_RASRF = ['localhost', '127.0.0.1', '[::1]'].includes(location.hostname) && location.hash === '#mock-rasrf';
const PUBLIC_APP_URL = 'https://tngmshr.github.io/sorayomi/';
const $ = (id) => document.getElementById(id);

/* ---------- 保存（端末内のみ） ---------- */
const store = {
  get(key, fallback) {
    try { const v = localStorage.getItem('sorayomi:' + key); return v ? JSON.parse(v) : fallback; }
    catch (e) { return fallback; }
  },
  set(key, value) {
    try { localStorage.setItem('sorayomi:' + key, JSON.stringify(value)); return true; }
    catch (e) { if (e.name === 'QuotaExceededError') return false; }
  },
};

const state = {
  places: loadPlaces(store.get('places', [])),
  currentId: store.get('currentId', null),
  defaultId: store.get('defaultId', null),
  cacheById: Object.assign(Object.create(null), store.get('cacheById', {})),
  view: store.get('view', 'now'),
  hourlyPage: 0,
  forecast: null,
  jmaForecast: null,
  warnings: null,
  pm25: null,
  amedas: null,
  typhoons: null,
  sources: {},
  cachedWarnings: false,
  fetchedAt: 0,
  jmaFetchedAt: 0,
};

function loadPlaces(places) {
  return Array.isArray(places) ? places.map((p) => ({ ...p, label: typeof p.label === 'string' ? p.label : '' })) : [];
}

/* ---------- 天気コード（WMO）→ 日本語・絵文字 ---------- */
const WMO = {
  0: ['快晴', '☀️', '🌙'], 1: ['晴れ', '🌤️', '🌙'], 2: ['晴れ時々くもり', '⛅', '☁️'], 3: ['くもり', '☁️', '☁️'],
  45: ['霧', '🌫️'], 48: ['霧（着氷）', '🌫️'],
  51: ['弱い霧雨', '🌦️', '🌧️'], 53: ['霧雨', '🌦️', '🌧️'], 55: ['強い霧雨', '🌧️'],
  56: ['着氷性の霧雨', '🌧️'], 57: ['着氷性の霧雨', '🌧️'],
  61: ['小雨', '🌧️'], 63: ['雨', '🌧️'], 65: ['強い雨', '🌧️'],
  66: ['着氷性の雨', '🌧️'], 67: ['強い着氷性の雨', '🌧️'],
  71: ['小雪', '🌨️'], 73: ['雪', '🌨️'], 75: ['大雪', '❄️'], 77: ['霧雪', '🌨️'],
  80: ['にわか雨', '🌦️', '🌧️'], 81: ['にわか雨', '🌧️'], 82: ['激しいにわか雨', '⛈️'],
  85: ['にわか雪', '🌨️'], 86: ['強いにわか雪', '❄️'],
  95: ['雷雨', '⛈️'], 96: ['ひょうを伴う雷雨', '⛈️'], 99: ['強いひょうを伴う雷雨', '⛈️'],
};
function wx(code, night) {
  const w = WMO[code] || ['—', '❔'];
  return { label: w[0], icon: night && w[2] ? w[2] : w[1] };
}

const DAY_WEATHER_NAMES = { sun: '晴れ', cloud: 'くもり', rain: '雨', snow: '雪' };
const DAY_WEATHER_ICONS = { sun: '☀️', cloud: '☁️', rain: '🌧️', snow: '❄️' };

function dayWeatherKind(code) {
  if (!Number.isFinite(code)) return null;
  if (code === 0 || code === 1 || code === 2) return 'sun';
  if (code === 3 || code === 45 || code === 48) return 'cloud';
  if ((code >= 71 && code <= 77) || code === 85 || code === 86) return 'snow';
  if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82) || (code >= 95 && code <= 99)) return 'rain';
  return null;
}

function dayWeather(codes) {
  if (!Array.isArray(codes)) return null;
  const items = codes.slice(0, 18);
  const kinds = items.map(dayWeatherKind);
  const countKinds = (list) => {
    const counts = { sun: 0, cloud: 0, rain: 0, snow: 0, valid: 0 };
    for (const k of list) {
      if (!k) continue;
      counts[k]++;
      counts.valid++;
    }
    return counts;
  };
  const total = countKinds(kinds);
  if (total.valid < 6) return null;
  const halfKind = (counts) => {
    if (!counts.valid) return null;
    if (counts.rain + counts.snow >= 3) return counts.snow >= counts.rain ? 'snow' : 'rain';
    return counts.sun >= counts.cloud ? 'sun' : 'cloud';
  };
  let first = halfKind(countKinds(kinds.slice(0, 9)));
  let second = halfKind(countKinds(kinds.slice(9, 18)));
  if (!first) first = second;
  if (!second) second = first;
  const isSky = (k) => k === 'sun' || k === 'cloud';
  let main, join = null, sub = null;
  if (isSky(first) && isSky(second) && total.rain + total.snow >= 1) {
    main = total.sun >= total.cloud ? 'sun' : 'cloud';
    join = '一時';
    sub = total.snow >= total.rain ? 'snow' : 'rain';
  } else if (first !== second) {
    main = first;
    join = 'のち';
    sub = second;
  } else if (isSky(first)) {
    main = first;
    const other = first === 'sun' ? 'cloud' : 'sun';
    if (total[other] >= 4) { join = '時々'; sub = other; }
  } else {
    main = first;
    const other = first === 'rain' ? 'snow' : 'rain';
    if (total[other] >= 2) { join = '時々'; sub = other; }
  }
  const thunder = items.some((c) => Number.isFinite(c) && c >= 95 && c <= 99);
  const label = sub ? `${DAY_WEATHER_NAMES[main]}${join}${DAY_WEATHER_NAMES[sub]}` : DAY_WEATHER_NAMES[main];
  return { main, join, sub, thunder, label, speechLabel: thunder ? `${label}、雷の可能性` : label };
}

function dayHourlyCodes(h, date) {
  const codes = Array(18).fill(null);
  if (!h?.time?.length || !h?.weather_code?.length || !date) return codes;
  for (let i = 0; i < h.time.length; i++) {
    const time = h.time[i];
    if (typeof time !== 'string' || time.slice(0, 10) !== date) continue;
    const { hh } = parseLocal(time);
    if (hh < 6 || hh > 23) continue;
    const code = precipitationWeatherCode(h, i);
    // 量は0でも降水確率が高い時間は、快晴に見せずくもりとして数える。
    codes[hh - 6] = code >= 0 && code <= 2 && h.precipitation_probability?.[i] >= 50 ? 3 : code;
  }
  return codes;
}

function dayWeatherSummary(d, h, i) {
  const summarized = dayWeather(dayHourlyCodes(h, d.time[i]));
  if (summarized) return summarized;
  const fallback = wx(d.weather_code[i], false);
  return { main: null, join: null, sub: null, thunder: false, icon: fallback.icon, label: fallback.label, speechLabel: fallback.label };
}

function dayWeatherIconsHtml(summary) {
  if (!summary.main) return `<span class="w-icon-main">${summary.icon}</span>`;
  if (!summary.sub) return `<span class="w-icon-main">${DAY_WEATHER_ICONS[summary.main]}</span>`;
  const sep = summary.join === 'のち' ? '›' : '/';
  return `<span class="w-icon-main">${DAY_WEATHER_ICONS[summary.main]}</span><span class="w-icon-sep">${sep}</span><span class="w-icon-sub">${DAY_WEATHER_ICONS[summary.sub]}</span>`;
}

function formatSnowCm(snow) {
  return Math.round(snow * 10) >= 10 ? `${r0(snow)}cm` : `${r1(Math.max(0.1, snow))}cm`;
}

function formatHourlyPrecip(series, i) {
  const value = (key) => i === undefined ? series[key] : series[key]?.[i];
  const rain = value('rain'), showers = value('showers'), snow = value('snowfall'), mm = value('precipitation');
  if (Number.isFinite(snow) && snow > 0) {
    const sleet = (Number.isFinite(rain) && rain >= 0.1) || (Number.isFinite(showers) && showers >= 0.1);
    if (sleet) {
      const amount = Number.isFinite(mm) ? mm : (Number.isFinite(rain) ? rain : 0) + (Number.isFinite(showers) ? showers : 0);
      return { text: `雨雪 ${r1(amount)}mm`, kind: 'snow' };
    }
    return { text: `雪 ${formatSnowCm(snow)}`, kind: 'snow' };
  }
  if (!Number.isFinite(mm)) return { text: '—', kind: 'none' };
  if (mm < 0.05) return { text: '0', kind: 'zero' };
  return { text: `${r1(mm)}mm`, kind: 'rain' };
}

/* ---------- 気象庁 警報・注意報（2026年5月からの新形式）のコード表 ----------
   気象庁 bosai/warning ページの表（elem・level）をもとにした。level: 20=注意報, 30=警報, 40=危険警報, 50=特別警報 */
const JMA_KINDS = {
  '10': ['レベル2 大雨注意報', 20], '03': ['レベル3 大雨警報', 30], '43': ['レベル4 大雨危険警報', 40], '33': ['レベル5 大雨特別警報', 50],
  '29': ['レベル2 土砂災害注意報', 20], '09': ['レベル3 土砂災害警報', 30], '49': ['レベル4 土砂災害危険警報', 40], '39': ['レベル5 土砂災害特別警報', 50],
  '19': ['レベル2 高潮注意報', 20], '08': ['レベル3 高潮警報', 30], '48': ['レベル4 高潮危険警報', 40], '38': ['レベル5 高潮特別警報', 50],
  '15': ['強風注意報', 20], '05': ['暴風警報', 30], '35': ['暴風特別警報', 50],
  '13': ['風雪注意報', 20], '02': ['暴風雪警報', 30], '32': ['暴風雪特別警報', 50],
  '12': ['大雪注意報', 20], '06': ['大雪警報', 30], '36': ['大雪特別警報', 50],
  '16': ['波浪注意報', 20], '07': ['波浪警報', 30], '37': ['波浪特別警報', 50],
  '14': ['雷注意報', 20], '17': ['融雪注意報', 20], '20': ['濃霧注意報', 20], '21': ['乾燥注意報', 20],
  '22': ['なだれ注意報', 20], '23': ['低温注意報', 20], '24': ['霜注意報', 20], '25': ['着氷注意報', 20], '26': ['着雪注意報', 20],
};
const INACTIVE = ['解除', '発表警報・注意報はなし'];

/* ---------- 通信 ---------- */
// 一瞬の切断や配信元の一時的な不調は、画面にエラーを出す前に一度だけ取り直す。
async function getData(url, format, timeoutMs) {
  try { return await requestData(url, format, timeoutMs); }
  catch (error) {
    const temporary = error instanceof TypeError || [502, 503, 504].includes(error.status);
    if (!temporary || navigator.onLine === false) throw error;
    await new Promise((resolve) => setTimeout(resolve, 700));
    return requestData(url, format, timeoutMs);
  }
}

async function requestData(url, format, timeoutMs) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const res = await fetch(url, { signal: ctl.signal, cache: 'no-store' });
    if (!res.ok) throw Object.assign(new Error('HTTP ' + res.status), { status: res.status });
    return await res[format]();
  } finally { clearTimeout(timer); }
}

function getJSON(url, timeoutMs = 15000) {
  return getData(url, 'json', timeoutMs);
}

async function fetchForecast(p) {
  const q = new URLSearchParams({
    latitude: p.lat.toFixed(4), longitude: p.lon.toFixed(4), timezone: 'auto', forecast_days: '8', past_days: '1', wind_speed_unit: 'ms',
    current: 'temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,precipitation,rain,showers,snowfall,is_day',
    hourly: 'temperature_2m,precipitation_probability,precipitation,rain,showers,snowfall,weather_code,wind_speed_10m,wind_gusts_10m,wind_direction_10m,is_day,relative_humidity_2m,pressure_msl',
    daily: 'weather_code,temperature_2m_max,temperature_2m_min,apparent_temperature_max,apparent_temperature_min,precipitation_probability_max,precipitation_sum,snowfall_sum,sunrise,sunset,sunshine_duration,uv_index_max,wind_speed_10m_max,wind_gusts_10m_max',
  });
  const forecast = await getJSON('https://api.open-meteo.com/v1/forecast?' + q);
  if (!forecast.current?.time || !forecast.hourly?.time?.length || !forecast.daily?.time?.length) {
    throw new Error('予報データなし');
  }
  return forecast;
}

// 地点の管理に並べる今日の天気。全地点を1回の通信でまとめて取得する。
const PLACE_SUMMARY_LIMIT = 50;
async function fetchPlaceSummaries(places) {
  const q = new URLSearchParams({
    latitude: places.map((p) => p.lat.toFixed(4)).join(','), longitude: places.map((p) => p.lon.toFixed(4)).join(','),
    timezone: 'auto', forecast_days: '1', daily: 'weather_code,temperature_2m_max,temperature_2m_min',
  });
  const data = await getJSON('https://api.open-meteo.com/v1/forecast?' + q, 8000);
  const list = Array.isArray(data) ? data : [data];
  if (list.length !== places.length) throw new Error('地点の天気データなし');
  return list.map(({ daily }) => ({
    code: daily?.weather_code?.[0], high: daily?.temperature_2m_max?.[0], low: daily?.temperature_2m_min?.[0],
  }));
}

async function fetchPm25(p) {
  const q = new URLSearchParams({
    latitude: p.lat.toFixed(4), longitude: p.lon.toFixed(4), timezone: 'auto', forecast_days: '1', hourly: 'pm2_5',
  });
  const { hourly } = await getJSON('https://air-quality-api.open-meteo.com/v1/air-quality?' + q, 6000);
  const values = hourly?.pm2_5;
  if (values?.length !== 24 || !values.every(Number.isFinite) || !hourly.time?.[0]) throw new Error('大気質データなし');
  return { date: hourly.time[0].slice(0, 10), mean: values.reduce((sum, v) => sum + v, 0) / values.length };
}

/* 地点 → 気象庁の市町村コード・府県予報区 */
const locationKey = (p) => `${p.lat.toFixed(3)},${p.lon.toFixed(3)}`;
let areaJsonPromise = null;
function loadAreaJson() {
  if (!areaJsonPromise) {
    areaJsonPromise = getJSON('https://www.jma.go.jp/bosai/common/const/area.json', 30000)
      .catch((e) => { areaJsonPromise = null; throw e; });
  }
  return areaJsonPromise;
}
function jmaForecastArea(area, code) {
  let parent = area.class20s[code]?.parent, class10 = null;
  for (let i = 0; i < 4 && parent; i++) {
    if (area.offices[parent]) return { office: parent, class10, officeName: area.offices[parent].name };
    if (area.class10s[parent]) class10 = parent;
    parent = (area.class15s[parent] || area.class10s[parent])?.parent;
  }
  return null;
}

const jmaRequests = new WeakMap();
const verifiedJmaAreas = new WeakMap();

function warningAreaCodes(class20s, muni) {
  const m5 = String(muni).padStart(5, '0');
  const n = Number(m5);
  // 政令市で区のコードが見つからないときは、市のコードも照合する。
  const candidates = new Set([m5, String(n - n % 10).padStart(5, '0'), String(n - n % 100).padStart(5, '0')]);
  for (const candidate of candidates) {
    const exact = candidate + '00';
    if (candidate === m5 && class20s[exact]) return [exact];
    const matches = Object.keys(class20s).filter((code) => code.startsWith(candidate));
    if (matches.length) return matches;
  }
  return [];
}

function resolveJma(p) {
  const key = locationKey(p);
  const verified = verifiedJmaAreas.get(p);
  if (verified?.key === key) return Promise.resolve(verified.area);
  const inFlight = jmaRequests.get(p);
  if (inFlight?.key === key) return inFlight.promise;
  const promise = resolveJmaArea(p, key).finally(() => {
    if (jmaRequests.get(p)?.promise === promise) jmaRequests.delete(p);
  });
  jmaRequests.set(p, { key, promise });
  return promise;
}

async function resolveJmaArea(p, key) {
  // 保存された旧版のコードは、複数候補から選ばれていた可能性がある。
  const rev = await getJSON(`https://mreversegeocoder.gsi.go.jp/reverse-geocoder/LonLatToAddress?lat=${p.lat}&lon=${p.lon}`);
  const muni = rev && rev.results && rev.results.muniCd;
  let jma = false; // false = 国内の市町村が見つからない（海外・海上など）
  if (muni) {
    const area = await loadAreaJson();
    const codes = warningAreaCodes(area.class20s, muni);
    const districts = codes.map((code) => jmaForecastArea(area, code));
    const district = districts[0], town = rev.results.lv01Nm || '';
    if (codes.length === 1 && district) {
      const code = codes[0];
      jma = { code, ...district, name: area.class20s[code].name, town };
    } else {
      const shared = district && districts.every((d) => d?.office === district.office && d?.class10 === district.class10);
      jma = { ambiguous: true, ...(shared ? district : {}), town };
    }
  }
  if (key === locationKey(p) && state.places.includes(p)) {
    verifiedJmaAreas.set(p, { key, area: jma });
    if (jma?.ambiguous) {
      delete p.jma;
      delete p.jmaFor;
      const cache = state.cacheById[p.id];
      if (cache?.key === key) {
        delete cache.warnings;
        persistCache();
      }
      if (currentPlace() === p) {
        state.warnings = { ambiguous: true };
        state.cachedWarnings = false;
        renderWarnings();
      }
    } else {
      p.jma = jma;
      p.jmaFor = key;
    }
    savePlaces();
  }
  return jma;
}

async function fetchWarnings(jma) {
  if (jma?.ambiguous) return { ambiguous: true };
  if (!jma) return { outside: true };
  const data = await getJSON(`https://www.jma.go.jp/bosai/warning/data/r8/${jma.office}.json`);
  return formatWarnings(data, jma);
}

function warningDetails(kind) {
  const details = new Set(kind.additions || []);
  for (const property of kind.properties || []) {
    for (const local of property.significancyPart?.locals || []) {
      const code = local.code;
      if (property.type && (local.name || code != null)) {
        details.add(`${property.type}${local.areaName ? `（${local.areaName}）` : ''} ${local.name || `コード ${code}`}`);
      }
      for (const addition of local.additions || []) details.add(addition);
    }
  }
  return [...details];
}

function formatWarnings(data, jma) {
  const reports = (Array.isArray(data) ? data : [data])
    .filter((report) => Array.isArray(report?.warning?.class20Items))
    .sort((a, b) => (Date.parse(b.reportDatetime) || 0) - (Date.parse(a.reportDatetime) || 0));
  if (!reports.length && (!Array.isArray(data) || data.length)) throw new Error('警報データなし');
  const found = new Map();
  const headlines = [], products = new Set();
  for (const r of reports) {
    // 同じ電文種別の古い発表で、解除済みの警報が復活しないようにする。
    if (r.dataTypeCode && products.has(r.dataTypeCode)) continue;
    if (r.dataTypeCode) products.add(r.dataTypeCode);
    const items = r.warning.class20Items;
    const active = (k) => k.code && k.status && !INACTIVE.includes(k.status);
    if (r.headlineText?.trim() && r.reportDatetime && items.some((it) => it.kinds?.some(active))) {
      headlines.push({ text: r.headlineText.trim(), at: r.reportDatetime });
    }
    const item = items.find((it) => it.areaCode === jma.code);
    if (!item) continue;
    for (const k of item.kinds || []) {
      if (!k.code || found.has(k.code)) continue;
      const def = JMA_KINDS[k.code] || [`警報・注意報（コード${k.code}）`, 20];
      found.set(k.code, { code: k.code, status: k.status, name: def[0], level: def[1], details: warningDetails(k), at: r.reportDatetime });
    }
  }
  const list = [...found.values()]
    .filter((k) => k.status !== '発表警報・注意報はなし')
    .sort((a, b) => Number(INACTIVE.includes(a.status)) - Number(INACTIVE.includes(b.status))
      || b.level - a.level || a.code.localeCompare(b.code));
  return { list, headlines, area: jma, reportDatetime: reports[0]?.reportDatetime };
}

const JMA_FORECAST_OFFICES = { '014030': '014100', '460040': '460100' };
// 気象庁が週間予報で統合している一次細分区域。
const JMA_WEEKLY_REGIONS = [
  ['014000', '014010', '014020', '014030'], // 釧路・根室・十勝
  ['020100', '020010', '020020'], // 津軽・下北
  ['030100', '030020', '030030'], // 沿岸
  ['070100', '070010', '070020'], // 中通り・浜通り
  ['200100', '200020', '200030'], // 中部・南部
  ['420100', '420010', '420020', '420040'], // 南部・北部・五島
];
const jmaForecastOffice = (office) => JMA_FORECAST_OFFICES[office] ?? office;

async function fetchJmaForecast(jma) {
  if (!jma?.office) return jma?.ambiguous ? { days: [], reliabilities: {} } : null;
  const base = 'https://www.jma.go.jp/bosai/forecast/data';
  const office = jmaForecastOffice(jma.office);
  const [forecast, overview] = await Promise.all([
    getJSON(`${base}/forecast/${office}.json`),
    getJSON(`${base}/overview_forecast/${office}.json`, 6000).catch(() => null),
  ]);
  if (!forecast[0]?.timeSeries?.length) throw new Error('気象庁の予報データなし');
  const result = formatJmaForecast(forecast, overview, jma);
  return { ...result, overviewUnavailable: result.days.length > 0 && !overview };
}

function selectJmaForecastArea(areas, jma, weekly = false) {
  const broader = weekly ? JMA_WEEKLY_REGIONS.find(([, ...children]) => children.includes(jma.class10))?.[0] : null;
  return (jma.class10 ? areas.find(({ area }) => area?.code === jma.class10) : null)
    ?? (jma.office ? areas.find(({ area }) => area?.code === jma.office) : null)
    ?? (broader ? areas.find(({ area }) => area?.code === broader) : null)
    ?? (areas.length === 1 ? areas[0] : null);
}

function weeklyReliability(forecast, jma) {
  const series = forecast[1]?.timeSeries?.[0];
  const area = selectJmaForecastArea(series?.areas ?? [], jma, true);
  return Object.fromEntries((series?.timeDefines ?? []).flatMap((time, i) => {
    const grade = area?.reliabilities?.[i];
    return ['A', 'B', 'C'].includes(grade) ? [[time.slice(0, 10), grade]] : [];
  }));
}

function formatJmaForecast(forecast, overview, jma) {
  const reliabilities = weeklyReliability(forecast, jma);
  const { office } = jma; // 気象庁サイトのリンクは府県予報区を指定する。
  const report = forecast[0];
  const weather = report?.timeSeries?.find((s) => s.areas.some((a) => a.weathers));
  const rain = report?.timeSeries?.find((s) => s.areas.some((a) => a.pops));
  const area = selectJmaForecastArea(weather?.areas ?? [], jma);
  if (!area) return { days: [], reliabilities, office };
  const pops = rain?.areas.find((a) => a.area.code === area.area.code)?.pops ?? [];
  const days = new Map();
  weather.timeDefines.forEach((time, i) => {
    const date = time.slice(0, 10);
    if (!days.has(date)) days.set(date, { date, text: area.weathers[i]?.replace(/\s+/g, ' ').trim(), slots: [] });
  });
  (rain?.timeDefines ?? []).forEach((time, i) => {
    if (!/^\d+$/.test(pops[i] ?? '')) return;
    const date = time.slice(0, 10), start = Number(time.slice(11, 13));
    if (!days.has(date)) days.set(date, { date, slots: [] });
    days.get(date).slots.push({ label: `${pad(start)}–${pad(start + 6)}時`, value: Number(pops[i]) });
  });
  return { days: [...days.values()], reliabilities, name: area.area.name, office, issuedAt: report.reportDatetime, overview: overview?.text?.trim() };
}

/* ---------- アメダス・台風 ---------- */
const AMEDAS = 'https://www.jma.go.jp/bosai/amedas';
const AMEDAS_TABLE_MS = 24 * 60 * 60 * 1000;
const AMEDAS_TEMPERATURE_AGE_MS = 40 * 60 * 1000;
const amedasByPlace = new WeakMap();
const TYPHOON_DATA = 'https://www.jma.go.jp/bosai/typhoon/data';
const TYPHOON_LINK = 'https://www.jma.go.jp/bosai/map.html#contents=typhoon';

// 地点が変わっても同じ全国データを取得中・有効期間内なら共用する。
function timedData(load, maxAge, timestamp = Date.now) {
  let inFlight, value, loadedAt = 0;
  return (force = false) => {
    if (inFlight) return inFlight;
    if (!force && Date.now() - loadedAt < maxAge) return Promise.resolve(value);
    inFlight = load().then((data) => {
      value = data;
      loadedAt = timestamp(data);
      return value;
    }).finally(() => { inFlight = null; });
    return inFlight;
  };
}

const loadAmedasTable = timedData(async () => {
  const key = 'sorayomi:amedasTable';
  try {
    const saved = JSON.parse(sessionStorage.getItem(key));
    if (saved?.data && Date.now() - saved.at < AMEDAS_TABLE_MS) return saved;
  } catch (e) { /* セッションストレージが使えない場合はメモリに保存 */ }
  const data = await getJSON(`${AMEDAS}/const/amedastable.json`);
  if (!data || Array.isArray(data) || !Object.values(data).some((station) => amedasCoordinates(station))) {
    throw new Error('アメダス地点表なし');
  }
  const entry = { at: Date.now(), data };
  try { sessionStorage.setItem(key, JSON.stringify(entry)); } catch (e) {}
  return entry;
}, AMEDAS_TABLE_MS, (entry) => entry.at);

const loadAmedasMap = timedData(async () => {
  const time = (await getData(`${AMEDAS}/data/latest_time.txt`, 'text', 10000)).trim();
  const stamp = time.match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):\d{2}\+09:00$/);
  if (!stamp || !Number.isFinite(Date.parse(time))) throw new Error('アメダスの観測時刻なし');
  const map = await getJSON(`${AMEDAS}/data/map/${stamp.slice(1).join('')}00.json`);
  if (!map || Array.isArray(map) || !Object.keys(map).length) throw new Error('アメダス観測データなし');
  return { map, time };
}, STALE_MS);

function amedasCoordinates(station) {
  const degrees = (value) => Array.isArray(value) && value.length >= 2 && value.slice(0, 2).every(Number.isFinite)
    ? value[0] + value[1] / 60 : null;
  const point = { lat: degrees(station?.lat), lon: degrees(station?.lon) };
  return validCoordinates(point) ? point : null;
}

function amedasValue(pair) {
  return Array.isArray(pair) && pair[1] === 0 && Number.isFinite(pair[0]) ? pair[0] : null;
}

function amedasWindDirection(value) {
  const directions = ['静穏', '北北東', '北東', '東北東', '東', '東南東', '南東', '南南東', '南',
    '南南西', '南西', '西南西', '西', '西北西', '北西', '北北西', '北'];
  return Number.isInteger(value) ? directions[value] ?? null : null;
}

function nearestAmedas(table, map, place) {
  let nearest = null, withTemperature = null;
  for (const [id, station] of Object.entries(table)) {
    const point = amedasCoordinates(station);
    if (!point || !station.kjName) continue;
    const distance = distanceMeters(place, point);
    const values = map[id];
    const observation = { id, name: station.kjName, distance, alt: station.alt, values };
    if (!nearest || distance < nearest.distance) nearest = observation;
    if (amedasValue(values?.temp) !== null && (!withTemperature || distance < withTemperature.distance)) {
      withTemperature = observation;
    }
  }
  if (!nearest) throw new Error('アメダス観測点なし');
  // 降水量だけの地点などでは、近隣の気温を別の観測点として表示する。
  return [nearest, amedasValue(nearest.values?.temp) === null ? withTemperature : null].filter(Boolean);
}

async function fetchAmedas({ lat, lon }, force) {
  const [{ data: table }, { map, time }] = await Promise.all([loadAmedasTable(), loadAmedasMap(force)]);
  return { time, lat, lon, stations: nearestAmedas(table, map, { lat, lon }) };
}

function selectAmedasTemperature(amedas, elevation, now) {
  const observedAt = Date.parse(amedas?.time);
  const age = now - observedAt;
  if (!Number.isFinite(age) || age < 0 || age > AMEDAS_TEMPERATURE_AGE_MS || !Number.isFinite(elevation)) return null;
  for (const { name, distance, alt, values } of amedas.stations ?? []) {
    const temperature = amedasValue(values?.temp);
    if (temperature !== null && Number.isFinite(distance) && distance >= 0 && distance <= 10000
        && Number.isFinite(alt) && Math.abs(alt - elevation) <= 75) {
      return { temperature, observedAt, name, distance };
    }
  }
  return null;
}

function amedasAtPlace(place, data) {
  return data?.lat === place?.lat && data?.lon === place?.lon ? data : null;
}

function typhoonDataRoot() {
  const local = location.hostname === 'localhost' || location.hostname === '127.0.0.1';
  return local && location.hash === '#mock-typhoon' ? './dev-samples/typhoon_mock' : TYPHOON_DATA;
}

function typhoonTargetIds(data) {
  const targets = Array.isArray(data) ? data : data?.tropicalCyclones ?? data?.targets;
  if (!Array.isArray(targets)) return null;
  const ids = [...new Set(targets.map((item) => typeof item === 'string' ? item : item?.tropicalCyclone ?? item?.id)
    .filter((id) => typeof id === 'string' && /^[a-zA-Z0-9_-]{1,40}$/.test(id)))];
  return ids.length || !targets.length ? ids : null;
}

function typhoonCoordinates(value) {
  if (typeof value === 'string') {
    const match = value.match(/^([+-]\d{1,2}(?:\.\d+)?)([+-]\d{1,3}(?:\.\d+)?)\/?$/);
    value = match && { lat: match[1], lon: match[2] };
  }
  const number = (v) => typeof v === 'string' && v.trim() ? Number(v) : v;
  const point = { lat: number(value?.lat ?? value?.latitude), lon: number(value?.lon ?? value?.longitude) };
  return validCoordinates(point) ? point : null;
}

function parseTyphoon(specification, forecast) {
  const text = (...values) => values.find((v) => typeof v === 'string' && v.trim())?.trim();
  const number = (...values) => values.map((v) => v?.value ?? v)
    .find((v) => Number.isFinite(v) || (typeof v === 'string' && /^\d+(\.\d+)?$/.test(v)));
  const spec = specification?.specifications ?? specification;
  const entry = Array.isArray(spec) ? spec.find((v) => v && typeof v === 'object') : spec;
  const now = entry?.analysis ?? entry?.current ?? entry;
  const meta = entry?.typhoon ?? entry;
  const position = typhoonCoordinates(now?.center?.coordinate ?? now?.center ?? now?.coordinate ?? now);
  const positionName = text(now?.center?.location, now?.center?.areaName, now?.location, now?.positionName);
  const rawNumber = number(meta?.number, meta?.typhoonNumber);
  const title = text(meta?.title, meta?.name?.title);
  const typhoonNumber = title?.match(/台風第\s*(\d{1,2})\s*号/)?.[1] ?? rawNumber;
  const name = text(meta?.name?.ja, meta?.name?.kana, meta?.name?.en, meta?.name);
  const pressure = number(now?.centralPressure, now?.pressure, now?.center?.pressure);
  const wind = now?.maximumWindSpeed ?? now?.maxWindSpeed ?? now?.wind?.maximumWindSpeed;
  const windSpeed = typeof wind === 'object' && wind?.unit && !['m/s', 'mps'].includes(wind.unit)
    ? undefined : number(wind);
  const movement = now?.movement ?? now?.moving;
  const direction = text(movement?.direction?.name, movement?.direction, movement, now?.direction);
  const forecastData = forecast?.forecasts ?? forecast?.forecast ?? forecast;
  const next = (Array.isArray(forecastData) ? forecastData : [forecastData]).find((item) =>
    text(item?.center?.location, item?.location) || typhoonCoordinates(item?.center?.coordinate ?? item?.center ?? item?.coordinate));
  const nextName = text(next?.center?.location, next?.location);
  const nextPosition = typhoonCoordinates(next?.center?.coordinate ?? next?.center ?? next?.coordinate);
  if ([typhoonNumber, name, positionName, position, pressure, windSpeed, direction, nextName, nextPosition].every((v) => v == null)) {
    return null;
  }
  return { typhoonNumber, name, positionName, position, pressure, windSpeed, direction, nextName, nextPosition, nextTime: text(next?.validTime, next?.time) };
}

function typhoonLoader(root) {
  return timedData(async () => {
    const ids = typhoonTargetIds(await getJSON(`${root}/targetTc.json`));
    if (!ids) return { items: [], unreadable: true };
    const entries = await Promise.all(ids.map(async (id) => {
      const [spec, forecast] = await Promise.all([
        getJSON(`${root}/${id}/specifications.json`).catch(() => null),
        getJSON(`${root}/${id}/forecast.json`).catch(() => null),
      ]);
      const item = parseTyphoon(spec, forecast);
      return { item, incomplete: !spec || !forecast };
    }));
    return {
      items: entries.map(({ item }) => item).filter(Boolean),
      incomplete: entries.some(({ incomplete }) => incomplete),
      unreadable: entries.some(({ item, incomplete }) => !item && !incomplete),
    };
  }, STALE_MS);
}

const loadTyphoons = typhoonLoader(TYPHOON_DATA);
const loadMockTyphoons = typhoonLoader('./dev-samples/typhoon_mock');

/* ---------- 表示 ---------- */
const DOW = ['日', '月', '火', '水', '木', '金', '土'];
const pad = (n) => String(n).padStart(2, '0');
function parseLocal(s) { // "2026-11-28T10:00" を地点の現地時刻として扱う
  const [d, t = '00:00'] = s.split('T');
  const [y, m, dd] = d.split('-').map(Number);
  const [hh, mi] = t.split(':').map(Number);
  return { y, m, d: dd, hh, mi, dow: new Date(Date.UTC(y, m - 1, dd)).getUTCDay() };
}
function windDir(deg) {
  const n = ['北', '北北東', '北東', '東北東', '東', '東南東', '南東', '南南東', '南', '南南西', '南西', '西南西', '西', '西北西', '北西', '北北西'];
  return Number.isFinite(deg) ? n[Math.round(((deg % 360) + 360) % 360 / 22.5) % 16] : '—';
}
const r0 = (v) => (v == null || Number.isNaN(v) ? '-' : Math.round(v));
const r1 = (v) => (v == null || Number.isNaN(v) ? '-' : (Math.round(v * 10) / 10).toFixed(1));
function esc(s) { return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])); }

function currentPlace() {
  return state.places.find((p) => p.id === state.currentId) || state.places[0] || null;
}

function forecastLocalTime(f, now = Date.now()) {
  return Number.isFinite(f.utc_offset_seconds)
    ? new Date(now + f.utc_offset_seconds * 1000).toISOString().slice(0, 16)
    : f.current.time;
}

function hourIndexNow(f, reference = forecastLocalTime(f)) {
  const nowKey = reference.slice(0, 13);
  return f.hourly.time.findIndex((t) => t.slice(0, 13) >= nowKey);
}

function todayIndex(f, reference = forecastLocalTime(f)) {
  return f.daily.time.indexOf(reference.slice(0, 10));
}

// API の時刻は積算区間の終端。翌日0時の値は前日23時台に当たる。
function hourlyIntervalStart(time) {
  return Date.parse(time + 'Z') - HOUR_MS;
}

function hourlyPeriods(hourly, from, until) {
  const periods = [];
  for (let i = 0; i < hourly.time.length; i++) {
    const start = hourlyIntervalStart(hourly.time[i]);
    if (start >= until) break;
    if (start < until && start + HOUR_MS > from) {
      periods.push({ start, i, ...precipitationTypes(hourly, i), prob: hourly.precipitation_probability?.[i] });
    }
  }
  return periods;
}

function completePrecipitation(periods, from, until) {
  const first = Math.floor(from / HOUR_MS) * HOUR_MS;
  const count = Math.ceil((until - first) / HOUR_MS);
  return count > 0 && periods.length === count && periods.every((p, i) =>
    p.start === first + i * HOUR_MS && Number.isFinite(p.rain) && Number.isFinite(p.snow) && Number.isFinite(p.prob));
}

function knownMaximum(values) {
  const known = values.filter(Number.isFinite);
  return known.length ? Math.max(...known) : null;
}

function dayPrecipitationMaximum(periods, start, dailyMaximum) {
  const known = knownMaximum(periods.map((p) => p.prob));
  if (periods.length === 24 && periods.every((p, i) =>
    p.start === start + i * HOUR_MS && Number.isFinite(p.prob))) return known;
  // 時間別データが欠ける場合は日別値を使い、確認できた時間帯の最大値を下回らないようにする。
  return Number.isFinite(dailyMaximum) ? knownMaximum([known, dailyMaximum]) : null;
}

function todayPrecipitation(f, today = todayIndex(f), reference = forecastLocalTime(f)) {
  const day = f.daily.time[today];
  if (!day) return { remaining: null, allDay: null, rain: null, snow: null, rainProbability: null };
  const start = Date.parse(day + 'T00:00:00Z'), end = start + 24 * HOUR_MS;
  const now = Date.parse(reference + 'Z');
  const allPeriods = hourlyPeriods(f.hourly, start, end);
  const periods = allPeriods.filter((p) => p.start + HOUR_MS > now);
  return {
    remaining: knownMaximum(periods.map((p) => p.prob)),
    allDay: dayPrecipitationMaximum(allPeriods, start, f.daily.precipitation_probability_max[today]),
    rain: knownMaximum(periods.map((p) => p.rain)),
    snow: knownMaximum(periods.map((p) => p.snow)),
    rainProbability: knownMaximum(periods.filter((p) => p.rain >= 0.1).map((p) => p.prob)),
    complete: completePrecipitation(periods, now, end),
  };
}
const percent = (value) => Number.isFinite(value) ? `${r0(value)}%` : '—';
const todayPopText = ({ remaining, allDay }) => `降水確率 これから ${percent(remaining)} ／ 1日 ${percent(allDay)}`;

function compareYesterday(daily, today) {
  const date = new Date(daily.time[today] + 'T00:00:00Z');
  date.setUTCDate(date.getUTCDate() - 1);
  const yesterday = daily.time.indexOf(date.toISOString().slice(0, 10));
  if (yesterday < 0) return '';
  const compare = (values) => {
    if (!Number.isFinite(values[today]) || !Number.isFinite(values[yesterday])) return '';
    const delta = values[today] - values[yesterday];
    return Math.abs(delta) < 1 - 1e-9 ? '同じくらい' : `${Math.round(Math.abs(delta))}℃ ${delta > 0 ? '高い' : '低い'}`;
  };
  return [['最高', daily.temperature_2m_max], ['最低', daily.temperature_2m_min]]
    .map(([label, values]) => [label, compare(values)])
    .filter(([, value]) => value)
    .map(([label, value]) => `${label} ${value}`).join(' ／ ');
}

let amedasExpiryTimer;
function renderCurrentTemperature(now = Date.now()) {
  const forecast = state.forecast, data = amedasAtPlace(currentPlace(), state.amedas);
  const detail = $('nowTempObservation');
  const observation = detail ? selectAmedasTemperature(data, forecast?.elevation, now) : null;
  const value = observation?.temperature ?? forecast?.current.temperature_2m;
  const temperature = Number.isFinite(value) ? String(r0(value)) : '—';
  $('nowTemp').textContent = temperature + '°';
  if (detail) {
    detail.hidden = !observation;
    detail.textContent = '';
  }
  clearTimeout(amedasExpiryTimer);
  if (observation) {
    const { observedAt, name, distance } = observation;
    const local = new Date(observedAt + 9 * HOUR_MS);
    detail.textContent = `実測 ${local.getUTCHours()}:${pad(local.getUTCMinutes())} ${name}（${r1(distance / 1000)}km）`;
    amedasExpiryTimer = setTimeout(renderCurrentTemperature, observedAt + AMEDAS_TEMPERATURE_AGE_MS + 1 - now);
  }
  return temperature;
}

function renderForecast() {
  const f = state.forecast;
  drawnForecastTime = f ? forecastLocalTime(f) : '';
  $('todayWeather').hidden = !f;
  $('shareWeather').hidden = !f || todayIndex(f, drawnForecastTime) < 0;
  renderCurrentTemperature();
  renderWeatherCat();
  if (!f) {
    $('nextHours').hidden = true;
    $('tomorrowCard').hidden = true;
    $('nowGrid').replaceChildren();
    $('hourChart').hidden = true;
    $('lifeGuide').hidden = true;
    $('hourlyAccumulation').hidden = true;
    $('hourlyPages').hidden = true;
    $('hourlyPages').replaceChildren();
    $('hourlyList').replaceChildren();
    $('weekList').replaceChildren();
    $('weekGuide').hidden = true;
    $('weekReliability').hidden = true;
    return;
  }
  const c = f.current, h = f.hourly, d = f.daily;
  const today = todayIndex(f, drawnForecastTime);
  const night = c.is_day === 0;
  const w = wx(precipitationWeatherCode(c), night);
  $('nowIcon').textContent = w.icon;
  $('nowLabel').textContent = w.label;
  document.querySelector('.now-card').classList.toggle('night', night);
  const precipitation = todayPrecipitation(f, today, drawnForecastTime);
  $('nowHiLo').innerHTML = `<span class="hi">最高 ${r0(d.temperature_2m_max[today])}°</span><span>最低 ${r0(d.temperature_2m_min[today])}°</span>`;
  $('nowPop').textContent = todayPopText(precipitation);
  const comparison = today >= 0 ? compareYesterday(d, today) : '';

  const i0 = hourIndexNow(f, drawnForecastTime);
  renderNextHours(f, i0);
  renderTomorrow(f, today + 1);
  const sunrise = d.sunrise?.[today], sunset = d.sunset?.[today];
  const sr = sunrise?.slice(11, 16) ?? '—';
  const ss = sunset?.slice(11, 16) ?? '—';
  const daylight = Math.round((Date.parse(sunset + 'Z') - Date.parse(sunrise + 'Z')) / 60000);
  const cells = [
    ['体感温度', `${r0(c.apparent_temperature)}<small>℃</small>`],
    ['湿度', `${r0(c.relative_humidity_2m)}<small>%</small>`],
    ['風', `${r1(c.wind_speed_10m)}<small>m/s</small>`],
    ['風向き', windDir(c.wind_direction_10m)],
    ...(Number.isFinite(h.pressure_msl?.[i0]) ? [['気圧', `${r0(h.pressure_msl[i0])}<small>hPa</small>`]] : []),
    ['今日の降水量', `${r1(d.precipitation_sum[today])}<small>mm</small>`],
    ['UV指数', r0(d.uv_index_max[today])],
    ['日の出・入り', `<small>${sr}<br>${ss}</small>`],
  ];
  if (daylight > 0 && daylight < 1440) {
    cells.push(['昼の長さ', `<small>${Math.floor(daylight / 60)}時間${daylight % 60}分</small>`]);
  }
  $('nowGrid').innerHTML = `${comparison ? `<p class="now-compare">昨日比　${comparison}</p>` : ''}`
    + cells.map(([k, v]) => `<div class="cell"><div class="k">${k}</div><div class="v">${v}</div></div>`).join('');
  renderHourChart(h, i0);
  updateHourChartNow(f);
  renderLifeGuide(f, today, precipitation);
  renderHourly(h, i0);
  renderWeek(d, h, today);
}

const isWetCode = (code) => RAIN_CODES.includes(code) || SNOW_CODES.includes(code);

// 3時間ごとの見通し。間の1時間だけ降る場合も見落とさないよう、天気と降水確率は次の枠までを見る。
function nextHourSlots(f, start, count = 6) {
  const h = f.hourly, slots = [];
  for (let i = start; i >= 0 && slots.length < count && i < h.time.length; i += 3) {
    // 降水の値は直前1時間の積算なので、枠の開始より後の3件が対象。
    const ahead = [i + 1, i + 2, i + 3].filter((n) => n < h.time.length);
    const wet = ahead.find((n) => h.precipitation[n] >= 0.1 && isWetCode(precipitationWeatherCode(h, n)));
    // 枠の開始と同時にやむ雨は、次の1時間の天気を出す。
    const shown = wet ?? (isWetCode(precipitationWeatherCode(h, i)) && ahead.length ? ahead[0] : i);
    slots.push({
      time: h.time[i], temperature: h.temperature_2m[i],
      weather: wx(precipitationWeatherCode(h, shown), h.is_day[i] === 0),
      probability: knownMaximum(ahead.map((n) => h.precipitation_probability[n])),
    });
  }
  return slots;
}

function renderNextHours(f, start) {
  const box = $('nextHours'), slots = nextHourSlots(f, start);
  box.hidden = !slots.length;
  $('nextHoursList').innerHTML = slots.map(({ time, temperature, weather, probability }, i) => {
    const { hh } = parseLocal(time), nextDay = i > 0 && time.slice(0, 10) !== slots[i - 1].time.slice(0, 10);
    return `<li><time datetime="${esc(time)}">${nextDay ? '翌' : ''}${hh}時</time><span class="week-slot-icon" role="img" aria-label="${weather.label}">${weather.icon}</span>
      <strong>${r0(temperature)}°</strong><span class="week-pop${probability >= 50 ? ' wet' : ''}" aria-label="降水確率 ${percent(probability)}">${percent(probability)}</span></li>`;
  }).join('');
}

function renderTomorrow(f, i) {
  const d = f.daily, card = $('tomorrowCard'), date = i > 0 ? d.time[i] : null;
  card.hidden = !date;
  if (!date) return;
  const { m, d: day, dow } = parseLocal(date), weather = dayWeatherSummary(d, f.hourly, i);
  const start = Date.parse(date + 'T00:00:00Z');
  const probability = dayPrecipitationMaximum(hourlyPeriods(f.hourly, start, start + 24 * HOUR_MS), start, d.precipitation_probability_max[i]);
  const comparison = compareYesterday(d, i);
  card.dataset.date = date;
  card.innerHTML = `<span class="d">明日<small>${m}/${day}（${DOW[dow]}）</small></span>
    <span class="i w-icons" aria-hidden="true">${dayWeatherIconsHtml(weather)}</span>
    <span class="w">${weather.label}${weather.thunder ? '<span class="visually-hidden">、雷の可能性</span>' : ''}<small>降水確率 ${percent(probability)}</small></span>
    <span class="tmp"><span class="hi"><span class="visually-hidden">最高</span>${r0(d.temperature_2m_max[i])}°</span> <span class="lo"><span class="visually-hidden">最低</span>${r0(d.temperature_2m_min[i])}°</span></span>
    <span class="go" aria-hidden="true">›</span>
    ${comparison ? `<small class="tomorrow-compare">今日と比べて　${comparison}</small>` : ''}`;
}

function openWeekDay(date) {
  setView('week');
  const row = $('weekList').querySelector(`[data-date="${date}"]`);
  if (!row) return;
  if (row.getAttribute('aria-expanded') !== 'true') row.click();
  row.focus({ preventScroll: true });
}

let drawnForecastTime = '';
let drawnJmaDate = '';
const jmaDate = (now = Date.now(), days = 0) => new Date(now + (9 + 24 * days) * HOUR_MS).toISOString().slice(0, 10);

function updateForecastClock() {
  updateForecastAge();
  renderNowcastOutlook();
  if (drawnJmaDate !== jmaDate()) renderJmaForecast(state.jmaForecast);
  const f = state.forecast;
  if (!f) return;
  const time = forecastLocalTime(f);
  if (time.slice(0, 10) !== drawnForecastTime.slice(0, 10)) {
    renderForecast();
    return;
  }
  if (time !== drawnForecastTime) {
    drawnForecastTime = time;
    const today = todayIndex(f, time);
    const precipitation = todayPrecipitation(f, today, time);
    $('nowPop').textContent = todayPopText(precipitation);
    renderNextHours(f, hourIndexNow(f, time));
    updateUmbrella(precipitation);
  }
  renderCurrentTemperature();
  updateHourChartNow(f);
  markCurrentHour(f);
}

let pendingWeatherCat = null;

function renderWeatherCat() {
  const f = state.forecast;
  const container = $('weatherCat');
  container.hidden = !f || !$('showCat').checked || typeof weatherCat === 'undefined';
  if (container.hidden) {
    pendingWeatherCat = null;
    return;
  }
  const mood = weatherCat.catMood({
    code: precipitationWeatherCode(f.current),
    high: f.daily.temperature_2m_max[todayIndex(f)],
    wind: f.current.wind_speed_10m,
    night: f.current.is_day === 0,
    warning: state.warnings?.list?.some((k) => k.level >= 30 && !INACTIVE.includes(k.status)),
  });
  const art = $('catArt');
  const phraseKey = mood + ':' + forecastLocalTime(f).slice(0, 10);
  if (art.dataset.phraseKey === phraseKey) {
    pendingWeatherCat = null;
    return;
  }
  if (pendingWeatherCat?.phraseKey === phraseKey) return;
  const image = weatherCat.createImage(mood);
  const pending = { phraseKey };
  pendingWeatherCat = pending;
  // 読み込み中は今の絵を残し、デコード済みの絵と一言を同時に表示する。
  image.decode().then(() => {
    if (pendingWeatherCat !== pending) return;
    const { lines } = weatherCat.poses[mood];
    art.replaceChildren(image);
    $('catLine').textContent = lines[Math.floor(Math.random() * lines.length)];
    art.dataset.phraseKey = phraseKey;
  }, () => {
    // 一時的な読み込み失敗は、次の描画で再試行できるようにする。
  }).finally(() => {
    if (pendingWeatherCat === pending) pendingWeatherCat = null;
  });
}

const SNOW_CODES = [71, 73, 75, 77, 85, 86];
const RAIN_CODES = [51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82, 95, 96, 99];

function precipitationTypes(series, i) {
  const value = (key) => i === undefined ? series[key] : series[key]?.[i];
  const rain = value('rain'), showers = value('showers'), snow = value('snowfall');
  const legacy = !('rain' in series) && !('showers' in series) && !('snowfall' in series);
  const dry = legacy && value('precipitation') === 0;
  const legacySnow = legacy && SNOW_CODES.includes(value('weather_code'));
  return {
    rain: Number.isFinite(rain) && Number.isFinite(showers) ? rain + showers : dry || legacySnow ? 0 : null,
    snow: Number.isFinite(snow) ? snow : dry ? 0 : legacySnow ? 0.1 : null,
  };
}

function precipitationWeatherCode(series, i) {
  const code = i === undefined ? series.weather_code : series.weather_code[i];
  if (!RAIN_CODES.includes(code)) return code;
  const { rain, snow } = precipitationTypes(series, i);
  return rain === 0 && snow > 0 ? 73 : code;
}

function outlookTime(start, reference) {
  const { y, m, d, hh } = parseLocal(new Date(start).toISOString());
  const date = `${y}-${pad(m)}-${pad(d)}`;
  return `${date === reference.slice(0, 10) ? '' : '明日'}${hh}時`;
}

const nowcastPoint = {
  generation: 0,
  placeKey: '',
  status: 'idle', // 'idle' | 'loading' | 'ready' | 'outside' | 'error'
  data: null,
  inFlight: null,
  attemptedAt: 0,
  loadedAt: 0,
};

let nowcastCanvas = null;
async function readNowcastTilePixel(url, px, py, timeoutMs = 10000) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  let bitmap = null;
  try {
    const res = await fetch(url, { mode: 'cors', signal: ctl.signal, cache: 'no-store' });
    if (res.status !== 200) return null;
    const blob = await res.blob();
    bitmap = await createImageBitmap(blob, { colorSpaceConversion: 'none', premultiplyAlpha: 'none' });
    if (bitmap.width !== 256 || bitmap.height !== 256) return null;
    if (!nowcastCanvas) {
      nowcastCanvas = document.createElement('canvas');
      nowcastCanvas.width = 256;
      nowcastCanvas.height = 256;
    }
    const ctx = nowcastCanvas.getContext('2d', { willReadFrequently: true });
    if (!ctx) return null;
    ctx.clearRect(0, 0, 256, 256);
    ctx.drawImage(bitmap, 0, 0);
    const { data } = ctx.getImageData(px, py, 1, 1);
    return radarForecast.classifyNowcastPixel(data[0], data[1], data[2], data[3]);
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
    bitmap?.close?.();
  }
}

async function fetchNowcastPoint(place) {
  const area = await resolveJma(place);
  if (area === false) return { outside: true };
  const tile = radarForecast.latLonToNowcastTile(place.lat, place.lon);
  if (!tile) return { frames: [], levels: [] };
  const [n1, n2] = await Promise.all([
    getJSON(`${NOWCAST}/targetTimes_N1.json`, 10000),
    getJSON(`${NOWCAST}/targetTimes_N2.json`, 10000),
  ]);
  const frames = radarForecast.selectNowcastPointFrames(n1, n2);
  if (!frames.length) return { frames: [], levels: [] };
  const levels = await Promise.all(
    frames.map((frame) => readNowcastTilePixel(
      `${NOWCAST}/${frame.basetime}/none/${frame.validtime}/surf/hrpns/10/${tile.x}/${tile.y}.png`,
      tile.px,
      tile.py
    ))
  );
  return { frames, levels };
}

function resetNowcastPoint(place) {
  nowcastPoint.generation++;
  nowcastPoint.inFlight = null;
  nowcastPoint.data = null;
  nowcastPoint.attemptedAt = 0;
  nowcastPoint.loadedAt = 0;
  nowcastPoint.placeKey = validCoordinates(place) ? locationKey(place) : '';
  nowcastPoint.status = !validCoordinates(place) ? 'idle' : navigator.onLine === false ? 'error' : 'loading';
  renderNowcastOutlook();
}

function refreshNowcastPoint(place = currentPlace(), force = false) {
  if (document.visibilityState === 'hidden' || navigator.onLine === false) return;
  if (!validCoordinates(place) || currentPlace() !== place) return;
  const key = locationKey(place);
  if (nowcastPoint.inFlight && nowcastPoint.inFlight.place === place && nowcastPoint.inFlight.key === key) {
    return nowcastPoint.inFlight.promise;
  }
  if (!force && nowcastPoint.placeKey === key && nowcastPoint.status !== 'idle'
      && nowcastPoint.attemptedAt > 0 && Date.now() - nowcastPoint.attemptedAt < RADAR_REFRESH_MS) {
    return;
  }
  const generation = ++nowcastPoint.generation;
  nowcastPoint.placeKey = key;
  nowcastPoint.attemptedAt = Date.now();
  if (!nowcastPoint.data && nowcastPoint.status !== 'outside') {
    nowcastPoint.status = 'loading';
    renderNowcastOutlook();
  }
  const promise = fetchNowcastPoint(place).then((result) => {
    if (generation !== nowcastPoint.generation || currentPlace() !== place || locationKey(place) !== key) return;
    if (result.outside) {
      nowcastPoint.status = 'outside';
      nowcastPoint.data = null;
    } else {
      nowcastPoint.status = 'ready';
      nowcastPoint.data = { frames: result.frames, levels: result.levels };
    }
    nowcastPoint.loadedAt = Date.now();
    renderNowcastOutlook();
  }).catch(() => {
    if (generation !== nowcastPoint.generation || currentPlace() !== place || locationKey(place) !== key) return;
    if (!nowcastPoint.data) nowcastPoint.status = 'error';
    renderNowcastOutlook();
  }).finally(() => {
    if (nowcastPoint.inFlight?.promise === promise) nowcastPoint.inFlight = null;
  });
  nowcastPoint.inFlight = { place, key, promise };
  return promise;
}

function renderNowcastOutlook(now = Date.now()) {
  const soon = $('rainSoon'), meta = $('rainSoonMeta'), detail = $('nowcastDetail'), list = $('nowcastList');
  if (nowcastPoint.status === 'idle') {
    soon.textContent = '';
    meta.hidden = true;
    detail.hidden = true;
    list.replaceChildren();
    return;
  }
  if (nowcastPoint.status === 'loading' || nowcastPoint.status === 'outside') {
    soon.textContent = radarForecast.formatNowcastMessage({ kind: nowcastPoint.status });
    meta.hidden = true;
    detail.hidden = true;
    list.replaceChildren();
    return;
  }
  const result = nowcastPoint.status === 'ready' && nowcastPoint.data
    ? radarForecast.evaluateNowcastOutlook(nowcastPoint.data.frames, nowcastPoint.data.levels, now)
    : { kind: 'unknown' };
  soon.textContent = radarForecast.formatNowcastMessage(result);
  const valid = result.kind !== 'unknown';
  const issued = valid ? `（${radarForecast.formatNowcastTime(radarForecast.timestamp(result.basetime))}発表）` : '';
  meta.innerHTML = `出典: <a href="https://www.jma.go.jp/bosai/nowc/" target="_blank" rel="noopener">気象庁 降水ナウキャスト</a>${issued}・1mm/h以上を「雨や雪」としています`;
  meta.hidden = false;
  if (!valid) {
    detail.hidden = true;
    list.replaceChildren();
    return;
  }
  detail.hidden = false;
  list.innerHTML = result.timeline.map((entry, i) => {
    const time = radarForecast.formatNowcastTime(entry.valid);
    const wet = entry.level.minMm >= radarForecast.NOWCAST_THRESHOLD_MM;
    const bg = entry.level.color || 'transparent';
    return `<li><span class="nowcast-time"><time>${time}</time>${i === 0 ? '<span class="nowcast-tag">現在</span>' : ''}</span><span class="nowcast-val${wet ? ' wet' : ''}"><i class="nowcast-swatch" style="background:${bg}" aria-hidden="true"></i><span>${esc(entry.level.label)}</span></span></li>`;
  }).join('');
}

const chartX = (time, start) => ((time - start) / HOUR_MS + 0.5) * CHART_STEP;

function renderHourChart(h, start) {
  $('hourChart').hidden = start < 0;
  if (start < 0) return;
  const end = Math.min(start + 48, h.time.length);
  const step = CHART_STEP;
  const startTime = Date.parse(h.time[start] + 'Z');
  const width = chartX(Date.parse(h.time[end - 1] + 'Z'), startTime) + step / 2;
  const temps = h.temperature_2m.slice(start, end).filter(Number.isFinite);
  const min = Math.min(...temps), range = Math.max(4, Math.max(...temps) - min);
  const maxRain = Math.max(1, ...h.precipitation.slice(start, end).filter(Number.isFinite));
  const baseline = 198;
  let series = '', line = '', probabilityLine = '', previousTemp = false, previousProbability = false;
  for (let i = start; i < end; i++) {
    const x = chartX(Date.parse(h.time[i] + 'Z'), startTime);
    const t = parseLocal(h.time[i]);
    const w = wx(precipitationWeatherCode(h, i), h.is_day[i] === 0);
    const temp = h.temperature_2m[i], rain = h.precipitation[i], probability = h.precipitation_probability[i];
    const y = Number.isFinite(temp) ? Math.round(132 - (temp - min) / range * 44) : null;
    const probabilityY = Number.isFinite(probability) ? baseline - probability / 100 * 48 : null;
    const bar = rain > 0 ? Math.max(2, Math.round(rain / maxRain * 48)) : 0;
    const date = i === start || h.time[i].slice(0, 10) !== h.time[i - 1].slice(0, 10);
    series += `<g>
      <title>${t.m}/${t.d} ${t.hh}時 ${w.label}、気温 ${r0(temp)}℃、降水量 ${Number.isFinite(rain) ? `${r1(rain)}mm` : 'データなし'}、降水確率 ${percent(probability)}</title>
      ${date ? `<line x1="${x - step / 2}" x2="${x - step / 2}" y1="2" y2="${baseline}" class="chart-midnight"/>
      <text x="${x}" y="16" class="chart-date">${t.m}/${t.d}</text>` : ''}
      <text x="${x}" y="36" class="chart-time">${t.hh}時</text>
      <text x="${x}" y="62" class="chart-icon">${w.icon}</text>
      ${y === null ? '' : `<circle cx="${x}" cy="${y}" r="3.5" class="chart-dot"/><text x="${x}" y="${y - 10}" class="chart-temp">${r0(temp)}°</text>`}
      ${bar ? `<rect x="${x - 11}" y="${baseline - bar}" width="22" height="${bar}" rx="2" class="chart-rain"/>
        <text x="${x}" y="216" class="chart-rain-label">${r1(rain)}</text>`
        : Number.isFinite(rain) ? '' : `<text x="${x}" y="216" class="chart-rain-label">—</text>`}
      ${probabilityY === null ? '' : `<circle cx="${x}" cy="${probabilityY}" r="2.5" class="chart-prob-dot"/>
      <text x="${x}" y="235" class="chart-prob-label">${percent(probability)}</text>`}
    </g>`;
    if (y !== null) line += `${previousTemp ? 'L' : 'M'}${x},${y} `;
    if (probabilityY !== null) probabilityLine += `${previousProbability ? 'L' : 'M'}${x},${probabilityY} `;
    previousTemp = y !== null;
    previousProbability = probabilityY !== null;
  }
  $('hourChartScroll').innerHTML = `<svg width="${width}" height="244" role="img" aria-label="最大48時間の気温・降水量・降水確率">
    <line x1="0" x2="${width}" y1="${baseline}" y2="${baseline}" class="chart-baseline"/>
    <line y1="41" y2="${baseline}" class="chart-now" data-start="${startTime}" data-width="${width}" hidden=""/>
    <path d="${line}" class="chart-line"/>${series}
    <path d="${probabilityLine}" class="chart-prob-line"/>
  </svg>`;
}

function updateHourChartNow(f) {
  const marker = $('hourChartScroll').querySelector('.chart-now');
  if (!marker || !f) return;
  const now = Number.isFinite(f.utc_offset_seconds) ? Date.now() + f.utc_offset_seconds * 1000 : Date.parse(f.current.time + 'Z');
  const x = chartX(now, Number(marker.dataset.start));
  const visible = x >= 0 && x < Number(marker.dataset.width);
  marker.toggleAttribute('hidden', !visible);
  if (visible) {
    marker.setAttribute('x1', x);
    marker.setAttribute('x2', x);
  }
}

function umbrellaGuide({ rain, snow, rainProbability, complete }) {
  if (snow > 0 && !(rain >= 0.1)) return ['❄️', '外出', '雪に備えて', '滑りにくい靴・防寒を'];
  if (!(rain >= 0.1) && !complete) return ['🌦️', '外出', '予報なし', '今日の残り時間'];
  const umbrella = rainProbability >= 70 || rain >= 1 ? '必要' : rainProbability >= 40 || rain >= 0.1 ? '折りたたみ' : '不要';
  const detail = rain >= 0.1 ? `雨量 1時間最大 ${r1(rain)}mm` : '今日の残り時間';
  return ['☂️', '傘', umbrella, snow > 0 ? `${detail} ／ 雪も予測` : detail];
}

function updateUmbrella(precipitation) {
  const card = $('umbrellaGuide');
  if (!card || $('lifeGuide').hidden) return;
  const [icon, label, value, detail] = umbrellaGuide(precipitation);
  card.querySelector('h3 span').textContent = icon;
  card.querySelector('h3 b').textContent = label;
  card.querySelector('strong').textContent = value;
  card.querySelector('p').textContent = detail;
}

// この先24時間（終端の時刻表記で1〜24時間後）の時間別データ。
function next24Hours(f) {
  const start = hourIndexNow(f, drawnForecastTime || forecastLocalTime(f));
  return start < 0 ? [] : Array.from({ length: 25 }, (_, n) => start + n).filter((i) => i < f.hourly.time.length);
}
const guideTime = (time) => outlookTime(Date.parse(time + 'Z'), drawnForecastTime);

function freezeGuide(f) {
  const h = f.hourly;
  const coldest = next24Hours(f).filter((i) => Number.isFinite(h.temperature_2m[i]))
    .reduce((best, i) => best === null || h.temperature_2m[i] < h.temperature_2m[best] ? i : best, null);
  if (coldest === null || h.temperature_2m[coldest] > 3) return null;
  const low = h.temperature_2m[coldest];
  return ['🧊', '凍結', low <= -4 ? '水道・路面に注意' : low <= 0 ? '路面に注意' : '霜に注意',
    `この先24時間の最低 ${r0(low)}℃（${guideTime(h.time[coldest])}ごろ）`];
}

function gustGuide(f) {
  const h = f.hourly;
  const strongest = next24Hours(f).filter((i) => Number.isFinite(h.wind_gusts_10m?.[i]))
    .reduce((best, i) => best === null || h.wind_gusts_10m[i] > h.wind_gusts_10m[best] ? i : best, null);
  if (strongest === null || h.wind_gusts_10m[strongest] < 15) return null;
  const gust = h.wind_gusts_10m[strongest];
  return ['💨', '強い風', gust >= 25 ? '外出は慎重に' : gust >= 20 ? '飛ばされる物に注意' : '傘・洗濯物に注意',
    `最大瞬間 ${r0(gust)}m/s（${guideTime(h.time[strongest])}ごろ）`];
}

function pressureGuide(f) {
  const h = f.hourly, hours = next24Hours(f).filter((i) => Number.isFinite(h.pressure_msl?.[i]));
  if (hours.length < 7) return null;
  let change = 0, from = hours[0], to = hours.at(-1);
  // 6時間以内の変化が最も大きいところを探す。
  for (const i of hours) for (let j = i + 1; j <= i + 6 && j <= hours.at(-1); j++) {
    const delta = h.pressure_msl[j] - h.pressure_msl[i];
    if (Math.abs(delta) > Math.abs(change)) { change = delta; from = i; to = j; }
  }
  const size = Math.abs(change);
  const label = size < 4 ? '変化は小さめ' : `${size >= 7 ? '大きく' : 'やや'}${change < 0 ? '下がる' : '上がる'}`;
  const detail = size < 4 ? `いま ${r0(h.pressure_msl[hours[0]])}hPa`
    : `${guideTime(h.time[from])} ${r0(h.pressure_msl[from])} → ${guideTime(h.time[to])} ${r0(h.pressure_msl[to])}hPa`;
  return ['🧭', '気圧', label, detail];
}

function lifeGuides(f, today, precipitation) {
  const h = f.hourly, d = f.daily;
  const dayIndices = h.time.flatMap((t, i) => t.startsWith(d.time[today]) ? [i] : []);
  const daylight = dayIndices.filter((i) => h.is_day[i] === 1);
  const maxFor = (indices, values) => Math.max(-Infinity, ...indices.map((i) => values[i]).filter(Number.isFinite));

  const hi = d.apparent_temperature_max?.[today], lo = d.apparent_temperature_min?.[today];
  // 朝晩の寒さも取り込むため、最低体感温度にやや重みを置く
  const feel = hi * 0.4 + lo * 0.6;
  const clothes = !Number.isFinite(hi) || !Number.isFinite(lo) ? '予報なし'
    : feel >= 24 ? '半袖' : feel >= 19 ? '薄手の長袖' : feel >= 14 ? '軽い上着' : feel >= 8 ? '厚手の上着' : 'コート';
  const clothesDetail = Number.isFinite(feel) ? `体感 ${r0(lo)}〜${r0(hi)}℃` : '今日の体感温度';

  const humidity = daylight.map((i) => h.relative_humidity_2m?.[i]).filter(Number.isFinite);
  const meanHumidity = humidity.length ? humidity.reduce((sum, value) => sum + value, 0) / humidity.length : NaN;
  const sunshine = d.sunshine_duration?.[today];
  const dayPop = maxFor(daylight, h.precipitation_probability), dayRain = maxFor(daylight, h.precipitation);
  const laundry = dayPop >= 60 || dayRain >= 0.3 ? '部屋干し向き'
    : !Number.isFinite(meanHumidity) || !Number.isFinite(sunshine) ? '予報なし'
    : meanHumidity <= 70 && sunshine >= 4 * 3600 ? '乾きやすい' : '乾きにくい';
  const laundryDetail = Number.isFinite(sunshine) ? `日照 約${r1(sunshine / 3600)}時間` : '日中の降水・湿度・日照';

  // 気温と同じ時刻の湿度から水蒸気圧を求め、簡易式で一日の最大を推定
  const wbgt = Math.max(-Infinity, ...dayIndices.map((i) => {
    const temp = h.temperature_2m[i], rh = h.relative_humidity_2m?.[i];
    if (!Number.isFinite(temp) || !Number.isFinite(rh)) return -Infinity;
    const pressure = (rh / 100) * 6.105 * Math.exp(17.27 * temp / (237.7 + temp));
    return 0.567 * temp + 0.393 * pressure + 3.94;
  }));
  const heat = !Number.isFinite(wbgt) ? '予報なし' : wbgt < 21 ? 'ほぼ安全'
    : wbgt < 25 ? '注意' : wbgt < 28 ? '警戒' : wbgt < 31 ? '厳重警戒' : '危険';
  const heatDetail = Number.isFinite(wbgt) ? `簡易WBGT ${r1(wbgt)}` : '簡易WBGT';

  const uv = d.uv_index_max[today];
  const uvBand = Math.round(uv);
  const uvLevel = !Number.isFinite(uv) ? '予報なし' : uvBand < 3 ? '弱い'
    : uvBand < 6 ? '中程度' : uvBand < 8 ? '強い' : uvBand < 11 ? '非常に強い' : '極端に強い';
  const pm25 = state.pm25?.date === d.time[today] ? state.pm25.mean : null;
  // 熱中症の心配がない寒い日は、代わりに凍結の目安を出す。
  const freeze = freezeGuide(f);
  const showHeat = !freeze || wbgt >= 21;
  return [
    umbrellaGuide(precipitation),
    ['👕', '服装', clothes, clothesDetail],
    ['🧺', '洗濯', laundry, laundryDetail],
    ...(freeze ? [freeze] : []),
    ...(showHeat ? [['🌡️', '熱中症', heat, heatDetail]] : []),
    ...[gustGuide(f), pressureGuide(f)].filter(Boolean),
    ['☀️', '紫外線', uvLevel, Number.isFinite(uv) ? `UV指数 ${r1(uv)}` : '今日の最大UV指数'],
    ...(Number.isFinite(pm25) ? [[
      '🌫️', 'PM2.5', pm25 <= 35 ? '良い' : pm25 <= 70 ? 'やや高い' : '高い',
      `今日の平均予測 ${r1(pm25)} µg/m³`, '環境省の基準・指針を参考にしたアプリの目安',
    ]] : []),
  ];
}

function renderLifeGuide(f, today, precipitation) {
  $('lifeGuide').hidden = today < 0;
  if (today < 0) return;
  const pmNotice = sourceNotice('pm25');
  const hasPm = state.pm25?.date === f.daily.time[today];
  $('lifeCards').innerHTML = lifeGuides(f, today, precipitation).map(([icon, label, value, detail, note = 'アプリの目安'], i) => `
    <article class="life-card"${i === 0 ? ' id="umbrellaGuide"' : ''}>
      <h3><span aria-hidden="true">${icon}</span> <b>${label}</b></h3>
      <strong>${value}</strong><p>${detail}</p><small>${note}</small>
      ${label === 'PM2.5' && state.sources.pm25 === 'error' ? pmNotice : ''}
    </article>`).join('') + (!hasPm && pmNotice ? `<article class="life-card"><h3>PM2.5</h3>${pmNotice}</article>` : '');
}

function hourlyPages(h, i0, reference = drawnForecastTime || (state.forecast ? forecastLocalTime(state.forecast) : '')) {
  if (!h?.time?.length || i0 < 0 || i0 >= h.time.length) return [];
  const endAll = Math.min(i0 + 48, h.time.length);
  const todayStr = reference ? reference.slice(0, 10) : '';
  const tomorrowStr = todayStr ? new Date(Date.parse(todayStr + 'T00:00:00Z') + 24 * HOUR_MS).toISOString().slice(0, 10) : '';
  const pages = [];
  for (let start = i0; start < endAll && pages.length < 4; start += 12) {
    const end = Math.min(start + 12, endAll);
    const first = parseLocal(h.time[start]);
    const last = parseLocal(h.time[end - 1]);
    const dateStr = h.time[start].slice(0, 10);
    const dayLabel = dateStr === todayStr ? '今日' : dateStr === tomorrowStr ? '明日' : `${first.m}/${first.d}`;
    pages.push({ start, end, dayLabel, rangeLabel: `${first.hh}〜${last.hh}時` });
  }
  return pages;
}

function renderHourly(h, i0) {
  const pages = hourlyPages(h, i0);
  const pager = $('hourlyPages');
  $('hourlyAccumulation').hidden = !pages.length;
  pager.hidden = !pages.length;
  if (!pages.length) {
    pager.replaceChildren();
    $('hourlyList').replaceChildren();
    syncListHeight();
    return;
  }
  state.hourlyPage = Math.max(0, Math.min(pages.length - 1, Number.isInteger(state.hourlyPage) ? state.hourlyPage : 0));
  pager.innerHTML = pages.map((p, idx) => `<button type="button" class="hourly-page-btn" data-page="${idx}" aria-pressed="${idx === state.hourlyPage}"><span class="hp-day">${p.dayLabel}</span><span class="hp-range">${p.rangeLabel}</span></button>`).join('');
  const page = pages[state.hourlyPage];
  let rows = '';
  for (let i = page.start; i < page.end; i++) {
    const t = parseLocal(h.time[i]);
    const ww = wx(precipitationWeatherCode(h, i), h.is_day[i] === 0);
    const prob = h.precipitation_probability[i], mm = h.precipitation[i];
    const precip = formatHourlyPrecip(h, i);
    const direction = h.wind_direction_10m?.[i], speed = h.wind_speed_10m[i], gust = h.wind_gusts_10m?.[i];
    const isGust = Number.isFinite(gust) && gust >= 10;
    const arrowDeg = Number.isFinite(direction) ? Math.round(((direction % 360) + 360) % 360 + 180) : null;
    const arrow = arrowDeg !== null
      ? `<svg class="wind-arrow" viewBox="0 0 12 12" style="transform:rotate(${arrowDeg}deg)" aria-hidden="true"><path d="M6 1.5l3.5 7.5L6 7.2 2.5 9z" fill="currentColor"/></svg>`
      : '';
    const windText = Number.isFinite(direction) ? `${windDir(direction)}の風` : '風向不明';
    const speedSpeech = Number.isFinite(speed) ? ` ${r1(speed)}メートル` : ' 風速不明';
    const gustSpeech = isGust ? `、瞬間風速 ${r0(gust)}メートル` : '';
    const dayStart = t.hh === 0 && i > page.start;
    const dateBadge = t.hh === 0 ? `<small class="hdate">${t.d}日</small>` : '';
    rows += `<div class="hrow${prob >= 50 || mm >= 0.5 ? ' rainy' : ''}${dayStart ? ' day-start' : ''}" data-hour="${esc(h.time[i].slice(0, 13))}">
      <span class="t">${dateBadge}${t.hh}時<span class="hnow"> 現在</span></span>
      <span class="weather"><span class="i" aria-hidden="true">${ww.icon}</span><span class="visually-hidden">${ww.label}</span></span>
      <span class="tp">${r0(h.temperature_2m[i])}°</span>
      <span class="p${prob >= 50 ? ' high' : ''}">${percent(prob)}</span>
      <span class="mm ${precip.kind}">${precip.text}</span>
      <span class="wd"><span class="visually-hidden">${windText}${speedSpeech}${gustSpeech}</span>${arrow}<span class="ws${isGust ? ' gust' : ''}" aria-hidden="true">${Number.isFinite(speed) ? `${r1(speed)}` : '—'}</span>${isGust ? `<small class="gust-tag" aria-hidden="true">瞬間${r0(gust)}</small>` : ''}</span></div>`;
  }
  $('hourlyList').innerHTML = `<div class="hourly-table"><div class="hhead"><span>時刻</span><span>天気</span><span>気温</span><span><span class="visually-hidden">降水</span>確率</span><span>降水量</span><span>風 m/s</span></div><div class="hrows">${rows}</div></div>`;
  markCurrentHour(state.forecast);
  syncListHeight();
}

function markCurrentHour(f) {
  if (!f) return;
  const hour = forecastLocalTime(f).slice(0, 13);
  const rows = $('hourlyList');
  const previous = rows.querySelector('[aria-current="time"]');
  if (previous?.dataset.hour === hour) return;
  previous?.removeAttribute('aria-current');
  rows.querySelector(`[data-hour="${hour}"]`)?.setAttribute('aria-current', 'time');
}

function renderWeek(d, h, today) {
  const list = $('weekList');
  const expanded = new Set([...list.querySelectorAll('[aria-expanded="true"]')].map((b) => b.dataset.date));
  const end = Math.min(today + 7, d.time.length);
  const tmin = Math.min(...d.temperature_2m_min.slice(today, end).filter(Number.isFinite));
  const tmax = Math.max(...d.temperature_2m_max.slice(today, end).filter(Number.isFinite));
  const span = Math.max(1, tmax - tmin);
  const entries = [];
  let hasReliability = false;
  for (let i = today; i >= 0 && i < end; i++) {
    const date = d.time[i];
    const grade = state.jmaForecast?.reliabilities?.[date];
    const validGrade = ['A', 'B', 'C'].includes(grade) ? grade : null;
    hasReliability ||= Boolean(validGrade);
    entries.push({ i, date, grade: validGrade });
  }
  let wk = '';
  for (const { i, date, grade } of entries) {
    const t = parseLocal(date);
    const weather = dayWeatherSummary(d, h, i);
    const cls = t.dow === 0 ? 'sun' : t.dow === 6 ? 'sat' : '';
    const label = i === today ? '今日' : i === today + 1 ? '明日' : `${DOW[t.dow]}曜`;
    const left = ((d.temperature_2m_min[i] - tmin) / span) * 100;
    const width = ((d.temperature_2m_max[i] - d.temperature_2m_min[i]) / span) * 100;
    const mm = d.precipitation_sum[i];
    const snow = d.snowfall_sum?.[i];
    const isSnow = Number.isFinite(snow) && snow >= 0.1;
    const isRain = !isSnow && Number.isFinite(mm) && mm >= 0.1;
    const id = 'week-' + date, open = expanded.has(date);
    const start = Date.parse(date + 'T00:00:00Z');
    const probability = dayPrecipitationMaximum(hourlyPeriods(h, start, start + 24 * HOUR_MS), start, d.precipitation_probability_max[i]);
    const precipSpeech = isSnow ? `、雪 ${formatSnowCm(snow)}` : isRain ? `、降水量 ${r1(mm)}ミリ` : '';
    const relSpeech = grade ? `、信頼度 ${grade}` : '';
    const summary = `${label} ${t.m}月${t.d}日、${weather.speechLabel}、最高${r0(d.temperature_2m_max[i])}度、最低${r0(d.temperature_2m_min[i])}度、1日の最大降水確率 ${percent(probability)}${precipSpeech}${relSpeech}`;
    const precipHtml = isSnow ? `<small class="w-mm snow">雪 ${formatSnowCm(snow)}</small>`
      : isRain ? `<small class="w-mm rain">${r1(mm)}mm</small>` : '';
    const relCell = hasReliability ? `<span class="w-rel" aria-hidden="true">${grade ? `<span class="reliability">${grade}</span>` : ''}</span>` : '';
    const barInner = Number.isFinite(left) && Number.isFinite(width)
      ? `<i style="left:${left.toFixed(1)}%;width:${Math.min(100 - left, Math.max(2, width)).toFixed(1)}%"></i>` : '';
    wk += `<article class="week-card">
      <button type="button" class="wrow" data-date="${date}" aria-label="${esc(summary)}" aria-expanded="${open}" aria-controls="${id}">
        <span class="d ${cls}">${label}<small>${t.m}/${t.d}</small></span>
        <span class="w-wx"><span class="w-icons" aria-hidden="true">${dayWeatherIconsHtml(weather)}</span><span class="w-label">${weather.label}</span></span>
        <span class="w-rain"><span class="w-pop${isSnow ? ' snow' : ''}">${percent(probability)}</span>${precipHtml}</span>
        <span class="w-temp"><span class="lo">${r0(d.temperature_2m_min[i])}°</span><span class="bar" aria-hidden="true">${barInner}</span><span class="hi">${r0(d.temperature_2m_max[i])}°</span></span>
        ${relCell}
        <span class="week-chevron" aria-hidden="true"></span>
      </button>
      <div id="${id}" class="week-detail"${open ? '' : ' hidden'}>${weekDetail(d, h, i)}</div>
    </article>`;
  }
  list.classList?.toggle?.('has-reliability', hasReliability);
  list.innerHTML = wk;
  const guide = $('weekGuide');
  const hasRange = Boolean(wk) && Number.isFinite(tmin) && Number.isFinite(tmax);
  guide.textContent = hasRange ? `バーは7日間の最低${r0(tmin)}°〜最高${r0(tmax)}°の中での位置` : '';
  guide.hidden = !hasRange;
  $('weekReliability').hidden = !hasReliability;
  syncListHeight();
}

function weekDetail(d, h, day) {
  const date = d.time[day];
  const slots = h.time.map((time, i) => {
    if (time.slice(0, 10) !== date) return '';
    const { hh } = parseLocal(time);
    if (hh % 3) return '';
    const weather = wx(precipitationWeatherCode(h, i), h.is_day[i] === 0);
    return `<li><time datetime="${time}">${pad(hh)}時</time><span class="week-slot-icon" role="img" aria-label="${weather.label}" title="${weather.label}">${weather.icon}</span>
      <strong>${r0(h.temperature_2m[i])}°</strong><span class="week-pop" aria-label="降水確率 ${percent(h.precipitation_probability[i])}">${percent(h.precipitation_probability[i])}</span></li>`;
  }).join('');
  const stats = [
    ['日の出', d.sunrise[day]?.slice(11, 16) ?? '—'],
    ['日の入り', d.sunset[day]?.slice(11, 16) ?? '—'],
    ['最大風速', Number.isFinite(d.wind_speed_10m_max[day]) ? `${r1(d.wind_speed_10m_max[day])} m/s` : '—'],
    ...(Number.isFinite(d.wind_gusts_10m_max?.[day]) ? [['最大瞬間風速', `${r1(d.wind_gusts_10m_max[day])} m/s`]] : []),
    ['UV指数', Number.isFinite(d.uv_index_max[day]) ? r1(d.uv_index_max[day]) : '—'],
    ...(d.snowfall_sum?.[day] >= 0.1 ? [['降雪量', `${r1(d.snowfall_sum[day])} cm`]] : []),
  ];
  return `<ul class="week-slots" aria-label="3時間ごとの天気・気温・降水確率">${slots}</ul>
    <dl class="week-stats">${stats.map(([key, value]) => `<div><dt>${key}</dt><dd>${value}</dd></div>`).join('')}</dl>`;
}

function renderJmaForecast(data) {
  const box = $('jmaForecast');
  const now = Date.now();
  drawnJmaDate = jmaDate(now);
  const tomorrow = jmaDate(now, 1);
  const notice = sourceNotice('jmaForecast', data?.overviewUnavailable ? '天気概況を取得できませんでした。' : undefined);
  box.hidden = !notice && !data;
  const area = data?.office ? `#area_type=offices&area_code=${encodeURIComponent(data.office)}` : '';
  const link = `<a class="jma-source source-link" href="https://www.jma.go.jp/bosai/forecast/${area}" target="_blank" rel="noopener">気象庁で見る</a>`;
  const days = data?.days.filter(({ date }) => date === drawnJmaDate || date === tomorrow)
    .sort((a, b) => a.date.localeCompare(b.date)) ?? [];
  if (!days.length) {
    box.innerHTML = box.hidden ? '' : `<h2 class="sec-title">気象庁の天気予報</h2><div class="jma-card">${notice}${link}</div>`;
    return;
  }
  const daily = days.map(({ date, text, slots }) => {
    const { m, d } = parseLocal(date);
    const day = `${m}月${d}日`;
    return `<div class="jma-day">
      <h3>${day}</h3>
      <p>${text ? esc(text) : '天気の発表なし'}</p>
      ${slots.length ? `<ul class="jma-pops" aria-label="${day}の降水確率">${slots.map((slot) => `<li><span>${slot.label}</span><strong>${slot.value}%</strong></li>`).join('')}</ul>` : ''}
    </div>`;
  }).join('');
  const overview = data.overview ?? '';
  const sentences = overview.match(/[^。！？]+[。！？]?/g) ?? [];
  const preview = sentences.slice(0, 3).join('').trim();
  const open = $('jmaOverviewMore')?.open;
  const issued = parseLocal(data.issuedAt);
  box.innerHTML = `<h2 class="sec-title">気象庁の天気予報</h2>
    <div class="jma-card">
      <div class="jma-heading"><strong>${esc(data.name)}</strong><span>${issued.m}/${issued.d} ${pad(issued.hh)}:${pad(issued.mi)} 発表</span></div>
      ${daily}
      ${overview ? `<div class="jma-overview"><h3>天気概況</h3><p class="jma-preview">${esc(preview || overview)}</p>
        ${sentences.length > 3 ? `<details id="jmaOverviewMore"${open ? ' open' : ''}><summary><span class="more-text">続きを読む</span><span class="less-text">閉じる</span></summary><p>${esc(overview)}</p></details>` : ''}</div>` : ''}
      ${state.sources.jmaForecast === 'loading' ? '' : notice}
      ${link}
    </div>`;
}

function renderWarnings() {
  renderWeatherCat();
  const box = $('warnings');
  const details = $('warningDetails');
  const today = state.view === 'now';
  const w = state.warnings;
  const error = state.sources.warnings === 'error';
  const feedback = sourceNotice('warnings');
  box.classList.remove('warnings-quiet');
  const open = $('warningHeadlines')?.open;
  const warningOpen = $('activeWarningDetails')?.open;
  details.hidden = true;
  details.replaceChildren();
  if (!w) {
    box.hidden = !feedback;
    box.innerHTML = feedback ? `<div class="jma-card"><h2 class="source-heading">警報・注意報</h2>${feedback}
      ${error ? '<a class="source-link" href="https://www.jma.go.jp/bosai/warning/" target="_blank" rel="noopener">気象庁で確認</a>' : ''}</div>` : '';
    return;
  }
  box.hidden = false;
  const retry = error ? feedback : '';
  const place = currentPlace();
  const verified = verifiedJmaAreas.get(place);
  const legacySplit = state.cachedWarnings && w.area?.code && !w.area.code.endsWith('00')
    && !(validCoordinates(place) && verified?.key === locationKey(place) && verified.area?.code === w.area.code);
  if (w.ambiguous || legacySplit) {
    const message = w.ambiguous ? 'この地点の警報区域を一つに絞れません。' : 'この地点の警報区域を再確認できていません。';
    box.innerHTML = `<div class="warn-none">${message} <a href="https://www.jma.go.jp/bosai/warning/" target="_blank" rel="noopener">気象庁で確認</a></div>${retry}`;
    return;
  }
  if (w.outside) { box.innerHTML = `<div class="warn-none">この地点は気象庁の警報・注意報の対象外です（国外など）。</div>${retry}`; return; }
  const link = `https://www.jma.go.jp/bosai/warning/#area_type=class20s&area_code=${w.area.code}&lang=ja`;
  const when = jmaTime(w.reportDatetime);
  const notice = state.cachedWarnings ? '<div class="warn-cache">保存済みの警報・注意報です。最新の発表は気象庁で確認してください。</div>' : '';
  const status = state.cachedWarnings ? '保存時点で発表なし' : '警報・注意報は出ていません';
  const active = w.list.filter((k) => !INACTIVE.includes(k.status));
  const quiet = !active.length;
  box.classList.toggle('warnings-quiet', quiet);
  const empty = quiet ?
    `<div class="warn-none"><a href="${link}" target="_blank" rel="noopener" title="${esc(when)}">${esc(w.area.name)}：${status}</a></div>` : '';
  const renderRows = (list) => list.map((k) =>
    `<a class="warn ${INACTIVE.includes(k.status) ? 'warn-inactive' : `lv${k.level / 10}`}" href="${link}" target="_blank" rel="noopener">
      <div><b>${esc(k.name)}</b><small>${[w.area.name, k.status, jmaTime(k.at ?? w.reportDatetime)].filter(Boolean).map(esc).join('・')}</small>
      ${k.details?.length ? `<small>${k.details.map(esc).join(' ／ ')}</small>` : ''}</div><span class="go" aria-hidden="true">›</span></a>`
  ).join('');
  const inactive = quiet ? renderRows(w.list) : '';
  const rows = quiet ? (inactive && `<details class="jma-card warning-headlines"><summary>この地点で解除された発表（${w.list.length}件）</summary>${inactive}</details>`) : renderRows(w.list);
  const headlines = w.headlines?.length ? `<details class="jma-card warning-headlines" id="warningHeadlines"${open ? ' open' : ''}>
    <summary>${esc(w.area.officeName ? w.area.officeName + 'の発表' : '府県予報区全体の発表')}（${w.headlines.length}件）</summary>
    <ul>${w.headlines.map(({ text, at }) => `<li><time datetime="${esc(at)}">${jmaTime(at)}</time>${esc(text)}</li>`).join('')}</ul></details>` : '';
  const compactView = today || state.view === 'hourly' || state.view === 'week';
  if (compactView && quiet) {
    details.innerHTML = empty + rows + headlines;
    details.hidden = false;
    box.innerHTML = retry;
    box.hidden = !retry;
  } else if (compactView) {
    const highest = Math.max(...active.map((k) => k.level));
    const names = [...new Set(active.slice().sort((a, b) => b.level - a.level).map((k) => k.name))];
    box.innerHTML = `<details id="activeWarningDetails" class="warning-summary lv${highest / 10}"${warningOpen ? ' open' : ''}>
      <summary>${state.cachedWarnings ? '保存時点　' : ''}${names.map(esc).join('・')}</summary>
      <div class="warning-expanded">${notice}${rows}${headlines}</div></details>${retry}`;
  } else {
    box.innerHTML = (quiet ? '' : notice) + empty + rows + headlines + retry;
  }
  syncListHeight();
}

function jmaTime(value) {
  const match = typeof value === 'string' && value.match(/^\d{4}-(\d{2})-(\d{2})T(\d{2}:\d{2})/);
  return match ? `${Number(match[1])}月${Number(match[2])}日 ${match[3]}` : '';
}

function renderAmedas() {
  const box = $('amedas'), data = amedasAtPlace(currentPlace(), state.amedas);
  const notice = sourceNotice('amedas');
  box.hidden = !data && !notice;
  const fields = [
    ['気温', 'temp', (v) => `${r1(v)}℃`],
    ['湿度', 'humidity', (v) => `${v}%`],
    ['1時間降水量', 'precipitation1h', (v) => `${r1(v)} mm`],
    ['風向', 'windDirection', amedasWindDirection],
    ['風速', 'wind', (v) => `${r1(v)} m/s`],
    ['日照（1時間）', 'sun1h', (v) => `${Math.round(v * 60)}分`],
    ['日照（10分間）', 'sun10m', (v) => `${v}分`],
  ];
  const stations = data?.stations.map(({ name, distance, values }, i) => {
    const metrics = fields.flatMap(([label, key, format]) => {
      if (key === 'sun10m' && amedasValue(values?.sun1h) !== null) return [];
      const value = amedasValue(values?.[key]);
      const display = value === null ? null : format(value);
      return display ? [`<div><dt>${label}</dt><dd>${display}</dd></div>`] : [];
    });
    return `<div class="observation-station">
      <h3>${esc(name)} <small>${i === 0 ? '最寄り' : '気温を観測する最寄り'}・${r1(distance / 1000)} km</small></h3>
      ${metrics.length ? `<dl class="source-metrics">${metrics.join('')}</dl>` : '<p class="note">表示できる観測値がありません。</p>'}
    </div>`;
  }).join('') ?? '';
  box.innerHTML = box.hidden ? '' : `<h2 class="sec-title">観測（アメダス）</h2><div class="jma-card">
    ${data ? `<time class="note" datetime="${esc(data.time)}">${jmaTime(data.time)} 観測（日本時間）</time>` : ''}
    ${stations}${!data || state.sources.amedas === 'error' ? notice : ''}
  </div>`;
}

function typhoonPositionText(point) {
  return point ? `${point.lat < 0 ? '南緯' : '北緯'}${r1(Math.abs(point.lat))}°、${point.lon < 0 ? '西経' : '東経'}${r1(Math.abs(point.lon))}°` : '';
}

function renderTyphoons() {
  const box = $('typhoons'), data = state.typhoons, status = state.sources.typhoons;
  const items = status === 'error' ? [] : data?.items ?? [];
  box.hidden = !items.length && status !== 'loading' && status !== 'error' && !(data?.incomplete || data?.unreadable);
  const place = currentPlace();
  const articles = items.map((item) => {
    const fields = [
      ['現在の位置', [item.positionName, typhoonPositionText(item.position)].filter(Boolean).join('・'), 'typhoon-location'],
      ['中心気圧', item.pressure != null ? `${item.pressure} hPa` : ''],
      ['最大風速', item.windSpeed != null ? `${item.windSpeed} m/s` : ''],
      ['進行方向', item.direction],
      ['進路予報', [jmaTime(item.nextTime), item.nextName, typhoonPositionText(item.nextPosition)].filter(Boolean).join('・'), 'typhoon-location'],
      ['選択地点から', item.position && validCoordinates(place) ? `約 ${Math.round(distanceMeters(place, item.position) / 1000)} km` : ''],
    ];
    const title = item.typhoonNumber ? `台風第${item.typhoonNumber}号` : '台風';
    return `<article class="observation-station"><h3>${esc(title)}${item.name ? `（${esc(item.name)}）` : ''}</h3>
      <dl class="source-metrics">${fields.filter(([, value]) => value).map(([key, value, className]) => `
        <div${className ? ` class="${className}"` : ''}><dt>${key}</dt><dd>${esc(value)}</dd></div>`).join('')}</dl></article>`;
  }).join('');
  const notice = status === 'loading' && !items.length ? sourceNotice('typhoons')
    : status === 'error' || data?.incomplete ? retryButton('typhoons') : '';
  box.innerHTML = box.hidden ? '' : `<h2 class="sec-title">台風情報${typhoonDataRoot() !== TYPHOON_DATA ? '（架空の見本）' : ''}</h2>
    <div class="jma-card">${articles}${notice}
      <a class="source-link" href="${TYPHOON_LINK}" target="_blank" rel="noopener">気象庁の台風情報を開く</a>
    </div>`;
}

function forecastAgeMinutes(fetchedAt, now = Date.now()) {
  return fetchedAt > 0 && now - fetchedAt >= FORECAST_AGE_MS ? Math.floor((now - fetchedAt) / 60000) : null;
}

function updateForecastAge() {
  const el = $('updated');
  const t = new Date(state.fetchedAt);
  const updated = state.fetchedAt ? `${pad(t.getHours())}:${pad(t.getMinutes())} 更新` : '';
  const age = forecastAgeMinutes(state.fetchedAt);
  const label = age === null ? updated : `${age}分前の予報`;
  if (el.textContent !== label) el.textContent = label;
  if (el.title !== updated) el.title = updated;
}

function renderHeader() {
  const p = currentPlace();
  $('todayDetails').hidden = !validCoordinates(p);
  $('placeName').textContent = p ? displayPlace(p) : '地点を選ぶ';
  $('placeBtn').setAttribute('aria-label', p ? `${displayPlace(p)}、地点の管理を開く` : '地点を選ぶ');
  updateForecastAge();
  const offline = $('offlineStatus');
  offline.hidden = !p || navigator.onLine !== false;
  if (!offline.hidden) {
    const t = new Date(state.fetchedAt);
    const date = t.toDateString() === new Date().toDateString() ? '' : `${t.getMonth() + 1}月${t.getDate()}日 `;
    offline.textContent = state.forecast
      ? `オフライン：${date}${t.getHours()}時${pad(t.getMinutes())}分の予報を表示中`
      : 'オフライン：この地点の保存済みの予報がありません';
  }
  $('registerGeo').hidden = !p?.geo || !validCoordinates(p);
  $('registerGeoPanel').hidden = $('registerGeo').hidden;
  renderPlaceChips(p);
  syncListHeight();
}

function renderPlaceChips(place) {
  const box = $('placeChips');
  box.hidden = state.places.length < 2 && !state.defaultId;
  if (box.hidden) return;
  const names = JSON.stringify([state.defaultId, state.places.map((p) => [p.id, displayPlace(p)])]);
  if (box.dataset.places !== names) {
    box.dataset.places = names;
    box.innerHTML = state.places.map((p) => {
      const isDefault = p.id === state.defaultId, name = esc(displayPlace(p));
      return `<button type="button" class="place-chip" data-id="${esc(p.id)}" aria-label="${name}${isDefault ? '（起動時に表示）' : ''}">${isDefault ? '<span aria-hidden="true">★</span> ' : ''}${name}</button>`;
    }).join('');
  }
  for (const button of box.children) {
    const selected = button.dataset.id === place?.id;
    const wasSelected = button.getAttribute('aria-pressed') === 'true';
    button.setAttribute('aria-pressed', String(selected));
    if (selected && !wasSelected) {
      const chip = button.getBoundingClientRect(), row = box.getBoundingClientRect();
      if (chip.left < row.left) box.scrollLeft -= row.left - chip.left + 8;
      else if (chip.right > row.right) box.scrollLeft += chip.right - row.right + 8;
    }
  }
}

function showMessage(html) {
  const m = $('message');
  if (!html) { m.hidden = true; m.innerHTML = ''; syncListHeight(); return; }
  m.hidden = false; m.innerHTML = html;
  syncListHeight();
}

let toastTimer;
function toast(text) {
  const el = $('toast');
  el.textContent = text;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 3200);
}

/* ---------- 読み込み ---------- */
const SOURCE_LABELS = {
  forecast: 'Open-Meteoの天気予報', warnings: '警報・注意報', jmaForecast: '気象庁の天気予報',
  pm25: 'PM2.5', amedas: 'アメダス', typhoons: '台風情報', radar: '雨雲レーダー', thunder: '雷データ',
};

function retryButton(source) {
  return `<button type="button" class="small-btn" data-retry="${source}" aria-label="${SOURCE_LABELS[source]}の取得を再試行">再試行</button>`;
}

function failedSource(source, message = '取得できませんでした。') {
  return `<div class="source-feedback"><span>${message}</span>${retryButton(source)}</div>`;
}

function sourceNotice(source, message) {
  const status = state.sources[source];
  if (status === 'loading') return '<div class="skeleton" aria-hidden="true"><span></span><span></span><span></span></div>';
  return status === 'error' || status === 'partial' ? failedSource(source, message) : '';
}

function restoreLegacyCache() {
  const legacy = store.get('cache', null);
  const place = legacy && state.places.find((p) => p.id === legacy.id);
  if (place && !state.cacheById[place.id] && legacy.forecast && validCoordinates(place)) {
    state.cacheById[place.id] = { key: locationKey(place), at: legacy.at, forecast: legacy.forecast };
    persistCache();
  }
}

function persistCache() {
  const cache = { ...state.cacheById };
  const oldest = Object.keys(cache).sort((a, b) => (cache[a].at ?? 0) - (cache[b].at ?? 0));
  let saved = store.set('cacheById', cache);
  // 端末の容量に達したときだけ、古い予報から保存対象を外す。
  while (saved === false && oldest.length) {
    delete cache[oldest.shift()];
    saved = store.set('cacheById', cache);
  }
  if (saved) store.set('cache', null);
}

function applyPlaceCache(p) {
  const cache = p && validCoordinates(p) ? state.cacheById[p.id] : null;
  const entry = cache && cache.key === locationKey(p) ? cache : null;
  state.forecast = entry?.forecast ?? null;
  state.fetchedAt = entry?.at ?? 0;
  state.warnings = entry?.warnings ?? null;
  // 旧形式のキャッシュには、区域選択を確認できない予報が含まれる。
  state.jmaForecast = entry?.jmaAt ? entry.jmaForecast : null;
  state.jmaFetchedAt = entry?.jmaAt ?? 0;
  state.cachedWarnings = Boolean(state.warnings);
  state.pm25 = null;
  state.amedas = p ? amedasAtPlace(p, amedasByPlace.get(p)) : null;
  state.typhoons = null;
  state.sources = {};
  sourceRequests = {};
  sourceAttempts = {};
  renderHeader();
  renderForecast();
  resetNowcastPoint(p);
  renderWarnings();
  renderJmaForecast(state.jmaForecast);
  renderAmedas();
  renderTyphoons();
}

function cachePlaceData(p, data) {
  const key = locationKey(p), previous = state.cacheById[p.id];
  state.cacheById[p.id] = { ...(previous?.key === key ? previous : {}), ...data, key };
  persistCache();
}

let activeRefresh = null, sourceRequests = {}, sourceAttempts = {};
const WEATHER_SOURCES = ['forecast', 'warnings', 'jmaForecast', 'pm25', 'amedas', 'typhoons'];

function renderWeatherSource(source) {
  const f = state.forecast;
  switch (source) {
    case 'forecast':
      showMessage(navigator.onLine === false || (state.sources.forecast === 'loading' && f) ? ''
        : sourceNotice('forecast', f ? 'Open-Meteoの予報を更新できませんでした。前回の予報を表示中です。'
          : 'Open-Meteoの天気予報を取得できませんでした。'));
      renderHeader();
      if (state.sources.forecast !== 'loading') renderForecast();
      break;
    case 'warnings': renderWarnings(); break;
    case 'jmaForecast':
      renderJmaForecast(state.jmaForecast);
      if (f && state.sources.jmaForecast !== 'loading') renderWeek(f.daily, f.hourly, todayIndex(f));
      break;
    case 'pm25':
      if (f) renderLifeGuide(f, todayIndex(f), todayPrecipitation(f));
      break;
    case 'amedas':
      renderAmedas();
      renderCurrentTemperature();
      break;
    case 'typhoons': renderTyphoons(); break;
  }
}

async function refreshSources(place, sources, force) {
  if (navigator.onLine === false || document.visibilityState === 'hidden') return;
  const requests = sourceRequests;
  const isCurrent = () => requests === sourceRequests && currentPlace() === place;
  let jma;
  const resolveArea = () => jma ??= resolveJma(place).then((area) => {
    if (place.geo && isCurrent()) updateGeoName(place, area);
    return area;
  });
  const loaders = {
    forecast: () => fetchForecast(place),
    warnings: () => resolveArea().then(fetchWarnings),
    jmaForecast: () => resolveArea().then(fetchJmaForecast),
    pm25: () => fetchPm25(place),
    amedas: () => fetchAmedas(place, force),
    typhoons: () => (typhoonDataRoot() === TYPHOON_DATA ? loadTyphoons : loadMockTyphoons)(force),
  };
  const updates = sources.filter((source) => !requests[source]);
  if (!updates.length) return;
  $('refreshStatus').textContent = `${updates.map((source) => SOURCE_LABELS[source]).join('、')}を読み込んでいます。`;
  const results = await Promise.all(updates.map(async (source) => {
    const request = requests[source] = {};
    const stillCurrent = () => isCurrent() && requests[source] === request;
    sourceAttempts[source] = Date.now();
    state.sources[source] = 'loading';
    renderWeatherSource(source);
    try {
      const data = await loaders[source]();
      if (!stillCurrent()) return;
      if (source === 'amedas' && !amedasAtPlace(place, data)) {
        delete state.sources[source];
        return;
      }
      state[source] = data;
      state.sources[source] = data?.incomplete || data?.unreadable || data?.overviewUnavailable ? 'partial' : 'ready';
      if (source === 'forecast') {
        state.fetchedAt = Date.now();
        cachePlaceData(place, { at: state.fetchedAt, forecast: data });
      }
      if (source === 'jmaForecast') {
        state.jmaFetchedAt = Date.now();
        cachePlaceData(place, { jmaAt: state.jmaFetchedAt, jmaForecast: data });
      }
      if (source === 'amedas') amedasByPlace.set(place, data);
      if (source === 'warnings') state.cachedWarnings = navigator.onLine === false;
      if (source === 'warnings' && !data?.ambiguous) cachePlaceData(place, { warnings: data });
    } catch (e) {
      if (!stillCurrent()) return;
      state.sources[source] = 'error';
      if (source === 'warnings') state.cachedWarnings = Boolean(state.warnings);
    } finally {
      if (stillCurrent()) {
        delete requests[source];
        renderWeatherSource(source);
      }
    }
    return [source, state.sources[source]];
  }));
  if (!isCurrent()) return;
  const updated = results.filter((result) => result?.[1] === 'ready').map(([source]) => SOURCE_LABELS[source]);
  const failed = results.filter((result) => result && result[1] !== 'ready').map(([source]) => SOURCE_LABELS[source]);
  $('refreshStatus').textContent = [
    updated.length ? `${updated.join('、')}を更新しました。` : '',
    failed.length ? `${failed.join('、')}の一部または全部を取得できませんでした。` : '',
  ].join(' ');
}

async function refresh(force = false, locate = true) {
  if (document.visibilityState === 'hidden') return;
  const p = currentPlace();
  renderHeader();
  if (!p) {
    showMessage('はじめに地点を選んでください。<br><button class="geo-btn" id="firstPick" aria-label="地点を選ぶ">📍 地点を選ぶ</button>');
    $('firstPick').onclick = openPlaces;
    return;
  }
  if (navigator.onLine === false) {
    if (state.warnings && !state.cachedWarnings) {
      state.cachedWarnings = true;
      renderWarnings();
    }
    if (!state.forecast) showMessage('');
    return;
  }
  if (activeRefresh?.place === p) return;
  if (!force && Date.now() - Math.max(state.fetchedAt, sourceAttempts.forecast ?? 0) < STALE_MS) return;
  const request = { place: p };
  activeRefresh = request;
  const isCurrent = () => activeRefresh === request && currentPlace() === p;
  if (!state.forecast) showMessage('<div class="skeleton" aria-hidden="true"><span></span><span></span><span></span></div>');
  $('refreshBtn').classList.add('spin');
  try {
    if (p.geo && (locate === 'auto' ? autoLocateDue(p) : locate)) await getPosition().then((pos) => {
      if (!isCurrent()) return;
      const moved = setGeoCoordinates(p, pos);
      if (moved) applyPlaceCache(p);
    }).catch(() => {});
    if (!isCurrent()) return;
    if (!validCoordinates(p)) {
      showMessage('現在地を取得できませんでした。位置情報の設定を確認するか、地点を検索してください。');
      return;
    }
    if (state.view === 'radar' && p.geo) radar.center(p);
    await Promise.all([refreshSources(p, WEATHER_SOURCES, force), refreshNowcastPoint(p, force)]);
  } finally {
    if (activeRefresh === request) {
      activeRefresh = null;
      $('refreshBtn').classList.remove('spin');
    }
  }
}

function refreshVisibleWeather() {
  if (document.visibilityState !== 'visible' || navigator.onLine === false || activeRefresh) return;
  const place = currentPlace();
  if (!validCoordinates(place)) return;
  const now = Date.now();
  const forecastDate = (time) => state.forecast ? forecastLocalTime(state.forecast, time).slice(0, 10) : jmaDate(time);
  const due = (source, fetchedAt, date) => {
    const today = date(now), attempted = sourceAttempts[source];
    const attemptedYesterday = attempted && date(attempted) !== today;
    const expired = !fetchedAt || now - fetchedAt >= FORECAST_AGE_MS || date(fetchedAt) !== today || attemptedYesterday;
    return expired && (!attempted || now - attempted >= STALE_MS || attemptedYesterday);
  };
  const sources = [];
  if (due('forecast', state.fetchedAt, forecastDate)) sources.push('forecast');
  if (due('jmaForecast', state.jmaFetchedAt, jmaDate)) sources.push('jmaForecast');
  // 警報は開いたままの画面でも古くしない。台風と PM2.5 は変化が遅いので間隔を空ける。
  const elapsed = (source, interval) => now - (sourceAttempts[source] ?? 0) >= interval;
  if (elapsed('warnings', STALE_MS)) sources.push('warnings');
  if (elapsed('amedas', STALE_MS)) sources.push('amedas');
  for (const source of ['pm25', 'typhoons']) if (elapsed(source, FORECAST_AGE_MS)) sources.push(source);
  if (sources.length) return refreshSources(place, sources, true);
}

/* ---------- 見え方と現在地の設定 ---------- */
const THEMES = ['light', 'contrast', 'dark', 'auto'];
const THEME_COLORS = { light: '#2f6fd6', contrast: '#0046b8', dark: '#0f141c' };
const IS_IOS = /iP(hone|ad|od)/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
const GEO_MODES = ['open', 'hour', 'manual'];
const GEO_HOUR_MS = 60 * 60 * 1000;
const GEO_NEARBY_METERS = 3000;
function themeSetting() {
  const t = store.get('theme', 'light');
  return THEMES.includes(t) ? t : 'light';
}
function applyTheme() {
  const t = themeSetting(), root = document.documentElement;
  if (t === 'auto') delete root.dataset.theme; else root.dataset.theme = t;
  if (store.get('textSize', 'normal') === 'large') root.dataset.text = 'large'; else delete root.dataset.text;
  const dark = t === 'dark' || (t === 'auto' && matchMedia('(prefers-color-scheme: dark)').matches);
  document.querySelector('meta[name="theme-color"]')?.setAttribute('content', dark ? THEME_COLORS.dark : THEME_COLORS[t] || THEME_COLORS.light);
  syncListHeight();
}
// iPhone は Web アプリが位置情報を求めるたびに確認を出しやすいので、既定は「更新ボタンを押したときだけ」。
function geoMode() {
  const m = store.get('geoMode', IS_IOS ? 'manual' : 'open');
  return GEO_MODES.includes(m) ? m : 'open';
}
// 自動の更新（起動・画面復帰・回線復帰）で現在地を取り直すか。更新ボタンや「現在地を使う」は常に取り直す。
function autoLocateDue(p) {
  if (!validCoordinates(p)) return true;
  const mode = geoMode();
  if (mode === 'open') return true;
  if (mode === 'manual') return false;
  return Date.now() - (store.get('geoAt', 0) || 0) >= GEO_HOUR_MS;
}
function setupDisplaySettings() {
  const theme = $('themeSelect'), large = $('largeText'), geo = $('geoMode');
  theme.value = themeSetting();
  large.checked = store.get('textSize', 'normal') === 'large';
  geo.value = geoMode();
  $('geoHelpIos').hidden = !IS_IOS || Boolean(ANDROID);
  theme.addEventListener('change', () => { store.set('theme', theme.value); applyTheme(); radar.map?.invalidateSize?.(); });
  large.addEventListener('change', () => { store.set('textSize', large.checked ? 'large' : 'normal'); applyTheme(); radar.map?.invalidateSize?.(); });
  geo.addEventListener('change', () => store.set('geoMode', geo.value));
  matchMedia('(prefers-color-scheme: dark)').addEventListener?.('change', applyTheme);
  applyTheme();
}

function getPosition() {
  // まず低精度（電池にやさしい）で試し、取れなければ GPS を使う高精度でもう一度試す。
  // 電波の弱い場所や、ネットワーク位置が使えない端末では低精度だけだと時間切れになる。
  const once = (opts) => new Promise((resolve, reject) => {
    navigator.geolocation.getCurrentPosition(
      (pos) => { store.set('geoAt', Date.now()); resolve({ lat: pos.coords.latitude, lon: pos.coords.longitude }); },
      (err) => reject(err),
      opts
    );
  });
  const toError = (err) => new Error(err && err.code === 1 ? '位置情報の利用が許可されていません' : '現在地を取得できませんでした');
  if (!navigator.geolocation) return Promise.reject(new Error('この端末では現在地を使えません'));
  return once({ enableHighAccuracy: false, timeout: 10000, maximumAge: 10 * 60 * 1000 })
    .catch((err) => {
      if (err && err.code === 1) throw err;
      return once({ enableHighAccuracy: true, timeout: 20000, maximumAge: 0 });
    })
    .catch((err) => { throw toError(err); });
}
function setGeoCoordinates(p, pos) {
  const moved = !validCoordinates(p) || locationKey(p) !== locationKey(pos);
  if (moved) {
    // 近所への移動では、新しい予報が届くまで直前の予報を出しておく（警報と気象庁の予報は区域が変わるため引き継がない）。
    const cache = state.cacheById[p.id];
    if (cache?.forecast && validCoordinates(p) && cache.key === locationKey(p) && distanceMeters(p, pos) <= GEO_NEARBY_METERS) {
      state.cacheById[p.id] = { key: locationKey(pos), at: cache.at, forecast: cache.forecast };
    }
    delete p.jma;
    delete p.jmaFor;
    if (!p.customName) p.name = '現在地';
  }
  p.lat = pos.lat; p.lon = pos.lon;
  geoFreshKey = locationKey(p);
  savePlaces();
  return moved;
}

function updateGeoName(p, jma) {
  const area = [jma?.name, jma?.town].filter(Boolean).join(' ');
  const name = area ? `現在地（${area}）` : '現在地';
  if (p.customName || p.name === name) return;
  p.name = name;
  savePlaces();
  renderHeader();
  if ($('placeDlg').open) renderPlaceList();
}

/* ---------- 地点の管理 ---------- */
const PLACE_LABELS = new Map([['自宅', '🏠'], ['職場', '🏢'], ['実家', '🏡'], ['学校', '🏫']]);
const PLACE_NAME_LIMIT = 100;
const PLACE_LABEL_LIMIT = 32;

function validCoordinates(p) {
  return Number.isFinite(p?.lat) && Math.abs(p.lat) <= 90 && Number.isFinite(p.lon) && Math.abs(p.lon) <= 180;
}

function displayPlace(p) {
  const name = (p.name ?? '').trim();
  const label = (p.label ?? '').trim();
  if (!label) return (p.geo ? '📍 ' : '') + name;
  const icon = PLACE_LABELS.get(label) ?? '📌';
  return label === name ? `${icon} ${label}` : `${icon} ${label}（${name}）`;
}

function startupPlaceId() {
  return [state.defaultId, state.currentId].find((id) => state.places.some((p) => p.id === id))
    ?? state.places[0]?.id ?? null;
}

function defaultForHome(p) {
  if (p.label === '自宅' && !state.places.some((other) => other.id === state.defaultId)) state.defaultId = p.id;
}

function addPlace(place) {
  const id = 'p-' + Array.from(crypto.getRandomValues(new Uint32Array(2)), (v) => v.toString(36)).join('-');
  const p = { ...place, id };
  state.places.push(p);
  defaultForHome(p);
  return p;
}

function savePlaces() {
  store.set('places', state.places);
  store.set('currentId', state.currentId);
  store.set('defaultId', state.defaultId);
  syncAndroidPlace();
}
function selectPlace(id, locate = true) {
  const changed = state.currentId !== id;
  state.currentId = id; savePlaces();
  if (changed || !locate) {
    if (changed) state.hourlyPage = 0;
    activeRefresh = null;
    $('refreshBtn').classList.remove('spin');
    $('weekList').replaceChildren();
    $('hourChartScroll').scrollLeft = 0;
    applyPlaceCache(currentPlace());
    radar.center(currentPlace());
  }
  return refresh(true, locate);
}

function bindPlaceSwipe() {
  const view = $('view-now');
  let start = null;
  view.addEventListener('touchstart', (e) => {
    const touch = e.touches[0];
    start = e.touches.length === 1 && !e.target.closest('.chart-card, .radar-timeline, button, a, summary, input, select, textarea, label, [contenteditable]')
      ? { x: touch.clientX, y: touch.clientY } : null;
  }, { passive: true });
  view.addEventListener('touchcancel', () => { start = null; }, { passive: true });
  view.addEventListener('touchend', (e) => {
    if (!start) return;
    const touch = e.changedTouches[0];
    const dx = touch.clientX - start.x, dy = touch.clientY - start.y;
    start = null;
    if (Math.abs(dx) < 72 || Math.abs(dx) < 1.6 * Math.abs(dy)) return;
    const i = state.places.indexOf(currentPlace());
    const next = state.places[i + (dx < 0 ? 1 : -1)];
    if (next) selectPlace(next.id);
  }, { passive: true });
}
const placeSummaries = new Map();
function placeSummaryText(p) {
  const saved = validCoordinates(p) ? placeSummaries.get(locationKey(p)) : null;
  if (!saved || Date.now() - saved.at >= FORECAST_AGE_MS || !Number.isFinite(saved.high) || !Number.isFinite(saved.low)) return '';
  const { icon, label } = wx(saved.code);
  return `${icon} ${label}　最高 ${r0(saved.high)}° ／ 最低 ${r0(saved.low)}°`;
}

async function loadPlaceSummaries() {
  if (navigator.onLine === false) return;
  const due = state.places.filter((p) => validCoordinates(p) && !placeSummaryText(p)).slice(0, PLACE_SUMMARY_LIMIT);
  if (!due.length) return;
  const keys = due.map(locationKey);
  try {
    const list = await fetchPlaceSummaries(due);
    list.forEach((summary, i) => placeSummaries.set(keys[i], { ...summary, at: Date.now() }));
  } catch (e) { return; /* 補助の表示なので、取得できないときは何も出さない */ }
  for (const el of $('placeList').querySelectorAll('[data-weather]')) {
    const p = state.places.find((place) => place.id === el.dataset.weather);
    if (p) el.textContent = placeSummaryText(p);
  }
}

function renderPlaceList() {
  const ul = $('placeList');
  $('openSharePlaces').disabled = !state.places.some(validCoordinates);
  $('placeActionsHelp').hidden = !state.places.length;
  if (!state.places.length) { ul.innerHTML = '<li class="empty">まだ地点がありません。現在地を使うか、下で検索して追加してください。</li>'; return; }
  const cur = currentPlace();
  ul.innerHTML = state.places.map((p, i) => {
    const id = esc(p.id), name = esc(displayPlace(p)), isDefault = p.id === state.defaultId;
    return `<li class="${p === cur ? 'current' : ''}">
      <button type="button" class="pick" data-pick="${id}" aria-label="${name}の予報を表示" aria-describedby="placeWeather${i}"${p === cur ? ' aria-current="true"' : ''}>
        ${name}${isDefault ? '<small><span aria-hidden="true">★ </span>起動時に表示</small>' : ''}<span class="place-weather" id="placeWeather${i}" data-weather="${id}">${placeSummaryText(p)}</span></button>
      <div class="place-actions">
        <button type="button" class="mini" data-default="${id}" aria-label="${name}を起動時に表示" aria-pressed="${isDefault}" title="起動時に表示">${isDefault ? '★' : '☆'}</button>
        <button type="button" class="mini" data-edit="${id}" aria-label="${name}を編集" title="名前とラベルを編集">✎</button>
        <button type="button" class="mini" data-move="-1" data-id="${id}" aria-label="${name}を上へ" title="上へ"${i === 0 ? ' disabled' : ''}>↑</button>
        <button type="button" class="mini" data-move="1" data-id="${id}" aria-label="${name}を下へ" title="下へ"${i === state.places.length - 1 ? ' disabled' : ''}>↓</button>
        <button type="button" class="mini" data-del="${id}" aria-label="${name}を削除" title="削除">🗑</button>
      </div></li>`;
  }).join('');
}
function openPlaces() {
  renderPlaceList();
  searchRequest++;
  $('searchInput').value = '';
  $('searchResults').replaceChildren();
  $('placeDlg').showModal();
  loadPlaceSummaries();
}
let placeDraft = null;
function openPlaceEditor(place, existing = false) {
  const dlg = $('placeEditDlg');
  if (dlg.open) return;
  placeDraft = { place, existing };
  $('placeEditTitle').textContent = existing ? '地点を編集' : '地点を登録';
  $('placeEditName').value = place.name;
  const label = place.label || '';
  $('placeLabel').value = !label || PLACE_LABELS.has(label) ? label : 'custom';
  $('placeCustomLabel').value = PLACE_LABELS.has(label) ? '' : label;
  syncCustomLabel();
  dlg.showModal();
}

function syncCustomLabel() {
  const custom = $('placeLabel').value === 'custom';
  $('placeCustomField').hidden = !custom;
  $('placeCustomLabel').required = custom;
}

function registerCurrentLocation() {
  const p = currentPlace();
  if (!p?.geo || !validCoordinates(p)) return;
  const { lat, lon } = p;
  const jma = p.jma && p.jmaFor === locationKey(p) ? { ...p.jma } : null;
  const name = p.customName ? p.name : p.name.match(/^現在地（(.+)）$/u)?.[1] ?? p.name;
  openPlaceEditor({ name, lat, lon, ...(jma ? { jma, jmaFor: p.jmaFor } : {}) });
}

function savePlaceEditor(event) {
  event.preventDefault();
  if (!placeDraft) return;
  const nameInput = $('placeEditName'), customInput = $('placeCustomLabel');
  const name = nameInput.value.trim();
  const label = $('placeLabel').value === 'custom' ? customInput.value.trim() : $('placeLabel').value;
  if (!name) { nameInput.value = ''; nameInput.reportValidity(); return; }
  if ($('placeLabel').value === 'custom' && !label) { customInput.value = ''; customInput.reportValidity(); return; }
  const { place, existing } = placeDraft;
  $('placeEditDlg').close();
  if (!existing) {
    const p = addPlace({ ...place, name, label });
    $('placeDlg').close();
    selectPlace(p.id);
    return;
  }
  if (place.geo && name !== place.name) place.customName = true;
  Object.assign(place, { name, label });
  defaultForHome(place);
  updatePlaceManagement();
}

function updatePlaceManagement() {
  savePlaces();
  renderPlaceList();
  renderHeader();
}

let searchRequest = 0;
async function searchPlaces(q) {
  const out = $('searchResults');
  const request = ++searchRequest;
  out.innerHTML = '<li class="empty">検索中…</li>';
  try {
    const res = await getJSON('https://msearch.gsi.go.jp/address-search/AddressSearch?q=' + encodeURIComponent(q));
    if (request !== searchRequest) return;
    const seen = new Set();
    const items = (res || []).filter((r) => {
      const k = r.properties.title; if (seen.has(k)) return false; seen.add(k); return true;
    }).slice(0, 12);
    if (!items.length) { out.innerHTML = '<li class="empty">見つかりませんでした。市区町村名（例: 新宿区）や駅名で試してください。</li>'; return; }
    out.innerHTML = items.map((r, i) => `<li><button type="button" data-i="${i}" aria-label="${esc(r.properties.title)}を登録">${esc(r.properties.title)}</button></li>`).join('');
    out.querySelectorAll('button').forEach((b) => {
      b.onclick = () => {
        const r = items[Number(b.dataset.i)];
        const [lon, lat] = r.geometry.coordinates;
        const name = r.properties.title.replace(/^(東京都|北海道|(?:京都|大阪)府|.{2,3}県)(?=.)/, '');
        if (validCoordinates({ lat, lon })) openPlaceEditor({ name, lat, lon });
      };
    });
  } catch (e) {
    if (request === searchRequest) out.innerHTML = '<li class="empty">検索できませんでした。通信状態を確かめてください。</li>';
  }
}

/* ---------- 地点の共有（URLのハッシュと端末内だけで処理） ---------- */
const MAX_IMPORT_LENGTH = 65536;

function encodePlaces(places) {
  const selection = places.map(({ name, label, lat, lon }) => ({
    name, label: label || '', lat: Number(lat.toFixed(4)), lon: Number(lon.toFixed(4)),
  }));
  const bytes = new TextEncoder().encode(JSON.stringify(selection));
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function decodePlaces(payload) {
  if (!payload || payload.length > MAX_IMPORT_LENGTH || !/^[\w-]+$/.test(payload)) {
    throw new Error('地点の共有リンクが正しくありません');
  }
  const binary = atob(payload.replace(/-/g, '+').replace(/_/g, '/'));
  const bytes = Uint8Array.from(binary, (ch) => ch.charCodeAt(0));
  const parsed = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes));
  if (!Array.isArray(parsed)) throw new Error('地点の共有リンクが正しくありません');
  const places = parsed.flatMap((p) => {
    if (!validCoordinates(p) || typeof p.name !== 'string' || !p.name.trim() || typeof p.label !== 'string') return [];
    return [{ name: p.name.trim(), label: p.label.trim(), lat: p.lat, lon: p.lon }];
  });
  return { places, invalid: parsed.length - places.length };
}

function distanceMeters(a, b) {
  const rad = Math.PI / 180;
  const sinLat = Math.sin((b.lat - a.lat) * rad / 2);
  const sinLon = Math.sin((b.lon - a.lon) * rad / 2);
  const chord = sinLat ** 2 + Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * sinLon ** 2;
  return 12742000 * Math.asin(Math.sqrt(Math.min(1, chord)));
}

function uniquePlaces(incoming, existing) {
  const known = existing.filter(validCoordinates), added = [];
  for (const p of incoming) {
    if (known.some((other) => distanceMeters(p, other) <= 100)) continue;
    known.push(p);
    added.push(p);
  }
  return added;
}

function appUrl() {
  if (ANDROID) return PUBLIC_APP_URL;
  return location.origin === 'null' ? location.href.split(/[?#]/)[0] : location.origin + location.pathname;
}

async function shareOrCopy(data, clipboardText) {
  if (typeof ANDROID?.share === 'function') {
    try {
      ANDROID.share([data.text, data.url].filter(Boolean).join('\n') || clipboardText);
      return 'shared';
    } catch (e) { /* 共有シートを開けない場合は既存の共有手段を試す */ }
  }
  if (navigator.share) {
    try {
      await navigator.share(data);
      return 'shared';
    } catch (e) {
      if (e.name === 'AbortError') return 'cancelled';
    }
  }
  try {
    await navigator.clipboard.writeText(clipboardText);
    return 'copied';
  } catch (e) { return 'manual'; }
}

function openPlaceSharing() {
  const choices = $('sharePlaceChoices');
  choices.innerHTML = state.places.filter(validCoordinates).map((p) => `
    <label><input type="checkbox" value="${esc(p.id)}"${p.geo ? '' : ' checked'}> <span>${esc(displayPlace(p))}</span></label>`).join('');
  $('sharePlaceStatus').textContent = '';
  $('shareLinkField').hidden = true;
  $('sharePlaceSubmit').disabled = !choices.querySelector(':checked');
  $('sharePlaceDlg').showModal();
}

async function shareSelectedPlaces(event) {
  event.preventDefault();
  const selected = new Set([...$('sharePlaceChoices').querySelectorAll(':checked')].map((input) => input.value));
  const places = state.places.filter((p) => selected.has(p.id) && validCoordinates(p));
  if (!places.length) return;
  const status = $('sharePlaceStatus'), field = $('shareLinkField');
  field.hidden = true;
  const payload = encodePlaces(places);
  if (payload.length > MAX_IMPORT_LENGTH) { status.textContent = '共有リンクが長すぎます。地点を分けて選んでください。'; return; }
  const url = appUrl() + '#import=' + payload;
  status.textContent = '';
  const result = await shareOrCopy({ title: 'そらよみの地点', url }, url);
  if (result === 'copied') status.textContent = '共有リンクをコピーしました。';
  if (result === 'manual') {
    status.textContent = '共有リンクを選択してコピーしてください。';
    field.hidden = false;
    $('shareLink').value = url;
    $('shareLink').select();
  }
}

let pendingImport = null;
function clearImportHash() {
  history.replaceState(null, '', location.pathname + location.search);
}

function checkPlaceImport() {
  if (!location.hash.startsWith('#import=')) {
    pendingImport = null;
    $('importCard').hidden = true;
    return;
  }
  let decoded;
  try { decoded = decodePlaces(location.hash.slice('#import='.length)); }
  catch (e) { decoded = { places: [], invalid: 1 }; }
  const { places, invalid } = decoded;
  pendingImport = places.length ? decoded : null;
  $('importCard').hidden = !pendingImport;
  $('importStatus').textContent = '';
  if (!pendingImport) {
    const status = invalid ? '共有リンクに読み込める地点がありません。不正なデータは追加しませんでした。' : '共有リンクに地点がありません。';
    clearImportHash();
    $('importStatus').textContent = status;
    return;
  }
  $('importTitle').textContent = `${places.length}件の地点を追加しますか？`;
  $('importDetails').textContent = invalid ? `形式が正しくない${invalid}件は除外しました。` : '';
  $('importDetails').hidden = !invalid;
  $('importPlacesList').replaceChildren(...places.map((p) => {
    const li = document.createElement('li');
    li.textContent = displayPlace(p);
    return li;
  }));
}

function finishPlaceImport(accept) {
  if (!pendingImport) return;
  const { places, invalid } = pendingImport;
  pendingImport = null;
  $('importCard').hidden = true;
  if (!accept) {
    clearImportHash();
    $('importStatus').textContent = '地点の追加を取り消しました。';
    return;
  }
  const hadPlace = Boolean(currentPlace());
  const added = uniquePlaces(places, state.places).map(addPlace);
  const duplicates = places.length - added.length;
  $('importStatus').textContent = [
    `${added.length}件の地点を追加しました。`,
    duplicates && `登録済みの地点や、互いに約100m以内の地点 ${duplicates}件は除外しました。`,
    invalid && `形式が正しくない${invalid}件は除外しました。`,
  ].filter(Boolean).join(' ');
  updatePlaceManagement();
  clearImportHash();
  if (!hadPlace && added.length) selectPlace(startupPlaceId());
}

async function shareTodayWeather() {
  const p = currentPlace(), f = state.forecast;
  if (!p || !f) return;
  const today = todayIndex(f);
  if (today < 0) return;
  const precipitation = todayPrecipitation(f, today);
  const temperature = `最高 ${r0(f.daily.temperature_2m_max[today])}℃ ／ 最低 ${r0(f.daily.temperature_2m_min[today])}℃`;
  const date = parseLocal(f.daily.time[today]);
  const weather = dayWeatherSummary(f.daily, f.hourly, today).label;
  const nowTemp = renderCurrentTemperature();
  const text = `${displayPlace(p)}　${date.m}月${date.d}日の天気\n${weather}　${temperature}\n今の気温 ${nowTemp}℃\n${todayPopText(precipitation)}\n${appUrl()}`;
  const result = await shareOrCopy({ title: 'そらよみの天気', text }, text);
  if (result === 'copied') toast('今日の天気をコピーしました。');
  if (result === 'manual') alert(text);
}

/* ---------- 雨雲レーダー（気象庁 降水ナウキャスト） ---------- */
/* 気象庁の雨雲タイルは偶数ズーム（4・6・8・10）にしか無い。
   奇数ズームでは1つ下のズームのタイルを2倍の大きさで並べる */
let leafletLoading = null;
function loadLeaflet() {
  if (leafletLoading) return leafletLoading;
  const base = './vendor/leaflet/leaflet.';
  const css = Object.assign(document.createElement('link'), { rel: 'stylesheet', href: base + 'css' });
  const script = Object.assign(document.createElement('script'), { src: base + 'js' });
  let timeout;
  const load = Promise.all([css, script].map((el) => new Promise((resolve, reject) => {
    el.onload = resolve;
    el.onerror = reject;
    document.head.append(el);
  })));
  const deadline = new Promise((_, reject) => { timeout = setTimeout(reject, 15000); });
  leafletLoading = Promise.race([load, deadline]).catch((error) => {
    css.remove();
    script.remove();
    leafletLoading = null;
    throw error;
  }).finally(() => clearTimeout(timeout));
  return leafletLoading;
}

function evenZoomLayer() {
  return L.TileLayer.extend({
    getTileSize() {
      const s = L.TileLayer.prototype.getTileSize.call(this);
      return this._tileZoom !== undefined && this._tileZoom % 2 === 1 ? s.multiplyBy(2) : s;
    },
    _getZoomForUrl() {
      const z = L.TileLayer.prototype._getZoomForUrl.call(this);
      return z % 2 === 1 ? z - 1 : z;
    },
  });
}

const NOWCAST = 'https://www.jma.go.jp/bosai/jmatile/data/nowc';
const RASRF = 'https://www.jma.go.jp/bosai/jmatile/data/rasrf';
const radarTimestamp = radarForecast.timestamp;
const RADAR_TILE_TIMEOUT = 12000;
const radarClock = new Intl.DateTimeFormat('ja-JP', { hour: '2-digit', minute: '2-digit', timeZone: 'Asia/Tokyo' });
const radarCalendar = new Intl.DateTimeFormat('ja-JP', { month: 'numeric', day: 'numeric', timeZone: 'Asia/Tokyo' });

function radarTimeLabel(v) {
  return radarClock.format(radarTimestamp(v));
}

function radarRelativeLabel(frame, observation, now = Date.now()) {
  const minutes = Math.round((radarTimestamp(frame.validtime) - radarTimestamp(observation.validtime)) / 60000);
  if (!minutes) return radarForecast.isRecentObservation(observation, now) ? '今' : '';
  if (frame.source === 'rasrf') return `+${Math.floor(minutes / 60)}時間${minutes % 60 ? `${minutes % 60}分` : ''}`;
  return `${minutes > 0 ? '+' : '−'}${Math.abs(minutes)}分`;
}

function radarTileFailed({ failures, loaded, pendingSince }, now = Date.now()) {
  return failures >= 3 || (failures > 0 && !loaded && pendingSince === null)
    || (pendingSince !== null && now - pendingSince >= RADAR_TILE_TIMEOUT);
}

const radar = {
  map: null, TileLayer: null, layers: {}, frames: [], idx: 0, timer: null, marker: null, loadedAt: 0,
  refreshTimer: null, loading: false, controlsBound: false, sliderFrame: null,
  metaStatus: '', metaAction: '', tileTimer: null, tileStats: new WeakMap(), baseLayer: null,
  thunderFrames: [], thunderLayer: null, thunderUrl: '', thunderLoading: false, thunderError: false, thunderLoadedAt: 0,
  init() {
    if (this.map) return;
    if (!window.L) { this.setStatus('地図を読み込めませんでした。', 'retry'); return; }
    const EvenZoomTileLayer = evenZoomLayer();
    this.TileLayer = EvenZoomTileLayer;
    this.map = L.map('map', { zoomControl: false, attributionControl: true, minZoom: 4, maxZoom: 13 });
    this.map.attributionControl.setPrefix(false);
    // 背景は文字と線の少ない OSM Japan の maptiler-basic-ja。読めないときは国土地理院の淡色地図に切り替える
    const jma = '<a href="https://www.jma.go.jp/bosai/nowc/" target="_blank" rel="noopener">気象庁</a>';
    const base = L.tileLayer('https://tile.openstreetmap.jp/styles/maptiler-basic-ja/{z}/{x}/{y}.png', {
      maxZoom: 13, maxNativeZoom: 18, className: 'radar-base',
      attribution: '© <a href="https://openmaptiles.org/" target="_blank" rel="noopener">OpenMapTiles</a> © <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener">OpenStreetMap contributors</a> · ' + jma,
    });
    this.baseLayer = this.watchTiles(base).addTo(this.map);
    base.on('tileerror', () => {
      if (this.tileStats.get(base).failures < 4 || !this.map.hasLayer(base)) return;
      this.map.removeLayer(base);
      const fallback = L.tileLayer('https://cyberjapandata.gsi.go.jp/xyz/pale/{z}/{x}/{y}.png', {
        maxZoom: 13, maxNativeZoom: 18, opacity: 0.8, className: 'radar-base',
        attribution: '<a href="https://maps.gsi.go.jp/development/ichiran.html" target="_blank" rel="noopener">国土地理院</a> · ' + jma,
      });
      this.baseLayer = this.watchTiles(fallback);
      fallback.addTo(this.map);
      this.renderStatus();
    });
    const p = currentPlace();
    this.map.setView(validCoordinates(p) ? [p.lat, p.lon] : [35.68, 139.76], 11);
    const syncZoom = () => {
      $('radarZoomIn').disabled = this.map.getZoom() >= this.map.getMaxZoom();
      $('radarZoomOut').disabled = this.map.getZoom() <= this.map.getMinZoom();
    };
    this.map.on('zoomend', syncZoom);
    syncZoom();
    $('radarZoomIn').addEventListener('click', () => this.map.zoomIn());
    $('radarZoomOut').addEventListener('click', () => this.map.zoomOut());
    $('radarLocate').disabled = false;
    $('radarLocate').addEventListener('click', async () => {
      const button = $('radarLocate'), status = $('radarLocationStatus');
      button.disabled = true;
      status.textContent = '現在地を取得中…';
      try {
        const pos = await getPosition();
        if (state.view === 'radar') this.center(pos);
        status.textContent = '';
      } catch (error) {
        status.textContent = error.message + '。';
      } finally {
        button.disabled = false;
      }
    });
    $('radarThunder').addEventListener('change', () => {
      this.showThunder();
      this.renderStatus();
      if ($('radarThunder').checked) this.loadThunder();
    });
  },
  bindControls() {
    if (this.controlsBound) return;
    this.controlsBound = true;
    const slider = $('radarSlider');
    slider.addEventListener('input', () => {
      this.stop();
      this.renderFrameTime(Number(slider.value));
      if (this.sliderFrame !== null) return;
      this.sliderFrame = requestAnimationFrame(() => {
        this.sliderFrame = null;
        this.show(Number(slider.value));
      });
    });
    $('radarPlay').addEventListener('click', () => (this.timer ? this.stop() : this.play()));
    for (const [id, offset] of [['radarPrev', -1], ['radarNext', 1]]) {
      $(id).addEventListener('click', () => {
        this.stop();
        this.show(Number(slider.value) + offset);
        $('radarJumpStatus').textContent = slider.getAttribute('aria-valuetext');
        if ($(id).disabled) slider.focus();
      });
    }
    $('radarJumps').addEventListener('click', (e) => {
      const button = e.target.closest('button[data-hours]');
      if (!button) return;
      this.stop();
      this.show(Number(button.dataset.index));
      $('radarJumpStatus').textContent = $('radarSlider').getAttribute('aria-valuetext');
    });
  },
  center(p) {
    if (!this.map) return;
    if (!validCoordinates(p)) {
      if (this.marker) this.marker.remove();
      this.marker = null;
      return;
    }
    this.map.setView([p.lat, p.lon], Math.max(this.map.getZoom(), 8));
    if (this.marker) this.marker.setLatLng([p.lat, p.lon]);
    else this.marker = L.circleMarker([p.lat, p.lon], { radius: 6, color: '#fff', weight: 2, fillColor: '#2f6fd6', fillOpacity: 1 }).addTo(this.map);
  },
  setStatus(text, action) {
    this.metaStatus = text;
    this.metaAction = action;
    this.renderStatus();
  },
  watchTiles(layer) {
    const stats = { failures: 0, loaded: 0, pendingSince: null };
    this.tileStats.set(layer, stats);
    return layer.on({
      loading: () => {
        Object.assign(stats, { failures: 0, loaded: 0, pendingSince: Date.now() });
        this.renderStatus();
      },
      tileload: () => { stats.loaded++; },
      tileerror: () => { stats.failures++; if (stats.failures <= 3) this.renderStatus(); },
      load: () => { stats.pendingSince = null; this.renderStatus(); },
    });
  },
  currentRainLayer() {
    const frame = this.frames[this.idx];
    return frame ? this.layers[this.layerKey(frame)] : null;
  },
  renderStatus() {
    clearTimeout(this.tileTimer);
    const offline = navigator.onLine === false;
    const rain = this.tileStats.get(this.currentRainLayer());
    const stats = [rain, this.tileStats.get(this.baseLayer), this.tileStats.get(this.thunderLayer)].filter(Boolean);
    const now = Date.now();
    const partial = rain?.loaded > 0 && rain.failures > 0;
    const failed = stats.some((entry) => radarTileFailed(entry, now));
    const missingOffline = this.frames.length && (!rain?.loaded || rain.failures > 0 || rain.pendingSince !== null);
    const deadlines = stats.flatMap(({ pendingSince }) => pendingSince === null ? [] : [pendingSince + RADAR_TILE_TIMEOUT - now]);
    const loading = !offline && deadlines.some((delay) => delay > 0);
    const message = offline ? (missingOffline ? 'オフライン：この時刻の雨雲画像を読み込めません。' : 'オフライン：雨雲画像を更新できません。')
      : partial ? '雨雲画像の一部を読み込めません。' : failed ? '地図または雨雲画像を読み込めませんでした。'
        : this.metaStatus || (loading && !this.timer ? '画像を読み込み中…' : '');
    const status = $('radarStatus');
    if (status.textContent !== message) status.textContent = message;
    status.hidden = !message;
    $('radarRetry').hidden = offline || (!partial && !failed && this.metaAction !== 'retry');
    $('radarSkeleton').hidden = offline || this.metaAction !== 'loading';
    const delay = Math.min(...deadlines.filter((value) => value > 0));
    if (!failed && loading && state.view === 'radar' && document.visibilityState !== 'hidden') {
      this.tileTimer = setTimeout(() => this.renderStatus(), delay);
    }
  },
  retry() {
    if (!this.map) return openRadar();
    this.stop();
    const rainLayer = this.currentRainLayer();
    const failed = [rainLayer, this.baseLayer, this.thunderLayer].filter((layer) => {
      const stats = this.tileStats.get(layer);
      return stats && (radarTileFailed(stats) || (layer === rainLayer && stats.failures > 0));
    });
    for (const layer of failed) {
      Object.assign(this.tileStats.get(layer), { failures: 0, loaded: 0, pendingSince: Date.now() });
      layer.redraw();
    }
    this.renderStatus();
    if (!failed.length || this.metaAction === 'retry') this.load(true);
  },
  activate() {
    if (!this.map || document.visibilityState === 'hidden' || this.refreshTimer) return;
    if (this.frames.length) this.show(this.idx);
    this.update();
    this.refreshTimer = setInterval(() => this.update(true), RADAR_REFRESH_MS);
  },
  deactivate() {
    clearInterval(this.refreshTimer);
    this.refreshTimer = null;
    clearTimeout(this.tileTimer);
    if (this.sliderFrame !== null) cancelAnimationFrame(this.sliderFrame);
    this.sliderFrame = null;
    this.stop();
  },
  update(force = false) {
    if (!this.map) return;
    this.renderStatus();
    if (navigator.onLine === false) return;
    this.load(force);
    if ($('radarThunder').checked) this.loadThunder(force);
  },
  async load(force) {
    if (navigator.onLine === false || this.loading || (!force && Date.now() - this.loadedAt < RADAR_REFRESH_MS)) return;
    const request = this.loading = {};
    if (!this.frames.length) this.setStatus('雨雲データを読み込んでいます…', 'loading');
    const forecast = getJSON(`${RASRF}/targetTimes.json`, 7000).catch(() => null);
    try {
      const future = getJSON(`${NOWCAST}/targetTimes_N2.json`, 7000).catch(() => null);
      const past = await getJSON(`${NOWCAST}/targetTimes_N1.json`);
      if (this.loading !== request) return;
      const pastF = radarForecast.recentObservations(past);
      const latest = pastF.at(-1);
      if (!latest) throw new Error('雨雲データなし');
      if (!this.frames.length) {
        this.setFrames(pastF, [], []);
        this.setStatus('先の雨雲データを読み込んでいます…');
      }
      const fut = await future;
      if (this.loading !== request) return;
      const futF = radarForecast.nowcastFrames(fut, 'hrpns').filter((t) => t.validtime > latest.validtime);
      const cutoff = futF.at(-1)?.validtime ?? latest.validtime;
      const hasLongForecast = this.frames.some((frame) => frame.source === 'rasrf');
      if (!hasLongForecast) this.setFrames(pastF, futF, []);
      this.setStatus(hasLongForecast ? '' : '降水短時間予報を読み込んでいます…');
      const extended = await forecast;
      if (this.loading !== request) return;
      const rasrf = radarForecast.selectFrames(extended, cutoff);
      if (hasLongForecast || rasrf.length) this.setFrames(pastF, futF, rasrf);
      if (!futF.length || !rasrf.length) {
        this.setStatus(!futF.length ? 'ナウキャストの予測を取得できませんでした。' : '降水短時間予報を取得できませんでした。', 'retry');
      } else {
        this.setStatus('');
      }
      this.loadedAt = Date.now();
    } catch (e) {
      if (this.loading !== request) return;
      this.setStatus(this.frames.length ? '雨雲データを更新できませんでした。前回の内容を表示しています。' : '雨雲データを取得できませんでした。', 'retry');
    } finally {
      if (this.loading === request) this.loading = false;
    }
  },
  setFrames(past, future, rasrf) {
    const selectedTime = this.idx === this.nowIdx ? null : this.frames[this.idx]?.validtime;
    this.frames = [...past, ...future.map((frame) => ({ ...frame, future: true })), ...rasrf];
    this.nowIdx = past.length - 1;
    const slider = $('radarSlider');
    slider.max = String(this.frames.length - 1);
    slider.disabled = this.frames.length < 2;
    $('radarPlay').disabled = this.frames.length < 2;
    const track = slider.parentElement;
    const boundary = (start) => `calc(14px + (100% - 28px) * ${(start - 0.5) / (this.frames.length - 1)})`;
    const shortStart = rasrf.length ? boundary(past.length + future.length) : '100%';
    track.style.setProperty('--observed-end', future.length ? boundary(past.length) : shortStart);
    track.style.setProperty('--short-start', shortStart);
    $('radarNowcastBoundary').hidden = !future.length;
    $('radarBoundary').hidden = !rasrf.length;
    $('radarPhases').hidden = false;
    $('radarNowcastPhase').hidden = !future.length;
    $('radarShortPhase').hidden = !rasrf.length;
    const latest = radarTimestamp(past.at(-1).validtime);
    for (const button of $('radarJumps').querySelectorAll('button')) {
      const hours = Number(button.dataset.hours);
      const index = hours ? radarForecast.jumpFrameIndex(this.frames, latest + hours * HOUR_MS, HOUR_MS / 2) : this.nowIdx;
      button.disabled = index < 0;
      button.dataset.index = index;
    }
    const index = radarForecast.closestFrameIndex(this.frames, radarTimestamp(selectedTime), HOUR_MS / 2);
    this.show(index < 0 ? this.nowIdx : index);
  },
  async loadThunder(force = false) {
    if (navigator.onLine === false || this.thunderLoading || (!force && Date.now() - this.thunderLoadedAt < RADAR_REFRESH_MS)) return;
    const request = this.thunderLoading = {};
    this.showThunder();
    try {
      const frames = await getJSON(`${NOWCAST}/targetTimes_N3.json`);
      if (this.thunderLoading !== request) return;
      this.thunderFrames = radarForecast.nowcastFrames(frames, 'thns');
      this.thunderLoadedAt = Date.now();
      this.thunderError = false;
    } catch (e) {
      if (this.thunderLoading !== request) return;
      this.thunderFrames = [];
      this.thunderLoadedAt = 0;
      this.thunderError = true;
    } finally {
      if (this.thunderLoading === request) {
        this.thunderLoading = false;
        this.showThunder();
        this.renderStatus();
      }
    }
  },
  showThunder() {
    if (!this.map || state.view !== 'radar' || document.visibilityState === 'hidden') return;
    const enabled = $('radarThunder').checked;
    $('thunderRetry').hidden = !enabled || this.thunderLoading || !this.thunderError;
    $('thunderLegend').hidden = !enabled;
    const rain = this.frames[this.idx];
    const index = enabled && rain && rain.source !== 'rasrf'
      ? radarForecast.closestFrameIndex(this.thunderFrames, radarTimestamp(rain.validtime), 10 * 60000) : -1;
    const frame = navigator.onLine === false ? null : this.thunderFrames[index];
    const label = $('thunderTime');
    if (!frame) {
      if (this.thunderLayer) this.thunderLayer.remove();
      this.thunderLayer = null;
      this.thunderUrl = '';
      label.textContent = !enabled ? '' : rain?.source === 'rasrf' ? 'この時間帯の雷データなし' : this.thunderLoading ? '読み込み中…'
        : this.thunderError ? '雷データを取得できませんでした'
        : rain ? '雷データなし' : '雨雲データを待っています';
      return;
    }
    const url = `${NOWCAST}/${frame.basetime}/none/${frame.validtime}/surf/thns/{z}/{x}/{y}.png`;
    if (this.thunderLayer && url !== this.thunderUrl) {
      Object.assign(this.tileStats.get(this.thunderLayer), { failures: 0, loaded: 0, pendingSince: Date.now() });
      this.thunderLayer.setUrl(url);
    }
    if (!this.thunderLayer) {
      this.thunderLayer = this.watchTiles(new this.TileLayer(url, {
        opacity: 0.8, maxNativeZoom: 10, minNativeZoom: 4, maxZoom: 13, zIndex: 6,
      }));
      this.thunderLayer.addTo(this.map);
    }
    this.thunderUrl = url;
    const text = `雷 ${radarTimeLabel(frame.validtime)}${frame.validtime > frame.basetime ? ' 予測' : ''}`;
    if (label.textContent !== text) label.textContent = text;
  },
  layerKey(frame) {
    const source = frame.source === 'rasrf' ? `rasrf:${frame.member}` : 'nowcast';
    return `${source}:${frame.basetime}:${frame.validtime}`;
  },
  layer(f) {
    const key = this.layerKey(f);
    if (!this.layers[key]) {
      const rasrf = f.source === 'rasrf';
      const member = rasrf ? f.member : 'none';
      const url = `${rasrf ? RASRF : NOWCAST}/${f.basetime}/${member}/${f.validtime}/surf/${rasrf ? 'rasrf' : 'hrpns'}/{z}/{x}/{y}.png`;
      const options = { opacity: 0, maxNativeZoom: 10, minNativeZoom: 4, maxZoom: 13, zIndex: 5, keepBuffer: 1 };
      // 降水短時間予報には奇数ズームのタイルもある。
      const layer = rasrf ? L.tileLayer(url, options) : new this.TileLayer(url, options);
      this.layers[key] = layer;
      this.watchTiles(layer).addTo(this.map);
    }
    return this.layers[key];
  },
  show(i) {
    if (!this.frames[i]) return;
    if (this.sliderFrame !== null) cancelAnimationFrame(this.sliderFrame);
    this.sliderFrame = null;
    this.idx = i;
    const f = this.frames[i];
    if (this.map && state.view === 'radar' && document.visibilityState !== 'hidden') {
      const nearby = this.frames.slice(Math.max(0, i - 1), i + 2);
      const current = this.layerKey(f);
      const keep = new Set(nearby.map((frame) => this.layerKey(frame)));
      for (const [key, layer] of Object.entries(this.layers)) {
        if (!keep.has(key)) { layer.remove(); delete this.layers[key]; }
        else if (key !== current && layer.options.opacity !== 0) layer.setOpacity(0);
      }
      const online = navigator.onLine !== false;
      const layer = online ? this.layer(f) : this.layers[current];
      // 凡例と同じ色に見えるよう不透明で重ねる（タイルは気象庁の配色そのまま）。「地図を透かす」のときだけ薄くする。
      const opacity = $('radarSeeThrough').checked ? 0.6 : 1;
      if (layer && layer.options.opacity !== opacity) layer.setOpacity(opacity);
      if (online) for (const frame of nearby) this.layer(frame);
      this.showThunder();
    } else if (MOCK_RASRF) {
      $('map').style.setProperty('--mock-rain-position', `${25 + (i * 7) % 57}%`);
    }
    $('radarSlider').value = String(i);
    $('radarPrev').disabled = i === 0;
    $('radarNext').disabled = i === this.frames.length - 1;
    this.renderFrameTime(i);
    this.renderStatus();
  },
  renderFrameTime(i = this.idx) {
    const frame = this.frames[i], observation = this.frames[this.nowIdx];
    if (!frame || !observation) return;
    const clock = MOCK_RASRF ? radarTimestamp(observation.validtime) : Date.now();
    const relative = radarRelativeLabel(frame, observation, clock);
    const time = radarTimeLabel(frame.validtime);
    const end = radarTimestamp(frame.validtime);
    const date = radarCalendar.format(end);
    const observationDate = radarCalendar.format(radarTimestamp(observation.validtime));
    const showDate = date !== observationDate || date !== radarCalendar.format(clock);
    const reading = [relative, showDate ? date : '', time].filter(Boolean).join(' ');
    const mode = frame.source === 'rasrf' ? '降水短時間予報' : frame.future ? 'ナウキャスト' : '実況';
    const hourly = frame.source === 'rasrf';
    const el = $('radarTime');
    if (el.textContent !== reading) el.textContent = reading;
    el.classList.toggle('future', !!frame.future);
    const modeLabel = $('radarMode');
    if (modeLabel.textContent !== mode) modeLabel.textContent = mode;
    const start = end - HOUR_MS, startDate = radarCalendar.format(start);
    const interval = hourly ? `${startDate === date ? '' : `${startDate} `}${radarClock.format(start)}〜${startDate === date ? '' : `${date} `}${time}の積算` : '';
    const intervalLabel = $('radarInterval');
    intervalLabel.textContent = interval;
    intervalLabel.hidden = !hourly;
    $('radarSlider').setAttribute('aria-valuetext', `${mode} ${reading}${hourly ? `、${interval}` : ''}`);
    $('radarUnit').textContent = hourly ? '1時間降水量' : 'mm/h';
    const latest = $('radarLatest');
    const label = radarForecast.isRecentObservation(observation, clock) ? 'いま' : '最新実況';
    if (latest.textContent !== label) latest.textContent = label;
    latest.setAttribute('aria-label', `${label}（最新の実況 ${radarTimeLabel(observation.validtime)}に戻る）`);
  },
  play() {
    if (this.frames.length < 2) return;
    $('radarPlay').textContent = '❚❚'; $('radarPlay').setAttribute('aria-label', '一時停止');
    this.scheduleFrame();
  },
  scheduleFrame() {
    const last = this.idx === this.frames.length - 1;
    const delay = last ? 1800 : this.frames[this.idx].source === 'rasrf' ? 1050 : 400;
    const index = this.idx;
    const shownAt = Date.now();
    const advance = () => {
      const stats = this.tileStats.get(this.currentRainLayer());
      if (stats && radarTileFailed(stats)) {
        this.stop();
        this.renderStatus();
        return;
      }
      const pending = stats?.pendingSince;
      if (navigator.onLine !== false && this.idx === index && pending != null && Date.now() - shownAt < 1600) {
        this.timer = setTimeout(advance, 120);
        return;
      }
      this.show((this.idx + 1) % this.frames.length);
      this.scheduleFrame();
    };
    this.timer = setTimeout(advance, delay);
  },
  stop() {
    clearTimeout(this.timer); this.timer = null;
    $('radarPlay').textContent = '▶'; $('radarPlay').setAttribute('aria-label', '再生');
  },
};

/* ---------- 画面切り替え ---------- */
async function openMockRadar() {
  radar.bindControls();
  document.body.classList.add('mock-rasrf');
  if (radar.frames.length) return;
  try {
    const sample = await getJSON('./dev-samples/rasrf-target-times.json');
    const now = radarTimestamp(sample.nowcastBase);
    const frame = (minutes) => ({
      basetime: sample.nowcastBase,
      validtime: new Date(now + minutes * 60000).toISOString().slice(0, 19).replace(/\D/g, ''),
    });
    const past = Array.from({ length: 13 }, (_, i) => frame((i - 12) * 5));
    const future = Array.from({ length: 12 }, (_, i) => frame((i + 1) * 5));
    radar.setFrames(past, future, radarForecast.selectFrames(sample.targetTimes, future.at(-1).validtime));
    radar.setStatus('見本データ・新宿区（地図と降水域は模式表示）');
  } catch {
    radar.setStatus('見本データを読み込めませんでした。');
  }
}

async function openRadar() {
  radar.bindControls();
  if (!radar.map) {
    radar.setStatus('地図を読み込んでいます…', 'loading');
    try { await loadLeaflet(); }
    catch (e) { radar.setStatus('地図を読み込めませんでした。', 'retry'); return; }
    if (state.view !== 'radar') return;
    radar.init();
  }
  if (!radar.map) return;
  radar.map.invalidateSize();
  radar.center(currentPlace());
  radar.activate();
}

function syncListHeight() {
  if (typeof window === 'undefined' || typeof window.innerHeight !== 'number') return;
  if (state.view === 'hourly') {
    const view = $('view-hourly');
    const rowsEl = view?.querySelector?.('.hrows');
    if (!view?.style?.setProperty || typeof rowsEl?.getBoundingClientRect !== 'function') return;
    const top = Math.ceil(rowsEl.getBoundingClientRect().top + (window.scrollY || 0));
    const note = $('hourlyAccumulation');
    const foot = note && !note.hidden && typeof note.getBoundingClientRect === 'function'
      ? Math.ceil(note.getBoundingClientRect().height) + 4 : 0;
    view.style.setProperty('--rows-top', `${top}px`);
    view.style.setProperty('--rows-foot', `${foot}px`);
  } else if (state.view === 'week') {
    const view = $('view-week');
    const weekEl = $('weekList');
    if (!view?.style?.setProperty || typeof weekEl?.getBoundingClientRect !== 'function') return;
    const top = Math.ceil(weekEl.getBoundingClientRect().top + (window.scrollY || 0));
    const notesEl = $('weekNotes');
    const foot = notesEl && typeof notesEl.getBoundingClientRect === 'function'
      ? Math.ceil(notesEl.getBoundingClientRect().height) : 0;
    view.style.setProperty('--rows-top', `${top}px`);
    view.style.setProperty('--rows-foot', `${foot}px`);
  }
}

function setView(v) {
  $('main').dataset.view = v;
  state.view = v;
  if (!MOCK_RASRF) store.set('view', v);
  document.querySelectorAll('.view').forEach((s) => s.classList.toggle('active', s.id === 'view-' + v));
  document.querySelectorAll('.tabs button').forEach((b) => {
    const active = b.dataset.view === v;
    b.classList.toggle('active', active);
    if (active) b.setAttribute('aria-current', 'page');
    else b.removeAttribute('aria-current');
  });
  $('warnings').style.display = v === 'radar' ? 'none' : '';
  if (v === 'radar') {
    if (MOCK_RASRF) openMockRadar();
    else openRadar();
  }
  else { radar.deactivate(); renderWarnings(); }
  $('radarOptions').open = false;
  window.scrollTo(0, 0);
  syncListHeight();
}

/* ---------- 起動 ---------- */
let androidPlaceSent, androidPlacesSent, androidCurrentPlaceSent, androidAreaLookup, geoFreshKey = null;
function androidDefaultPlace() {
  const fixed = state.places.filter((p) => !p.geo && validCoordinates(p));
  return fixed.find((p) => p.id === state.defaultId) ?? fixed[0];
}

function androidPlacePayload(p) {
  const key = validCoordinates(p) ? locationKey(p) : null;
  if (!key) return null;
  const verified = verifiedJmaAreas.get(p);
  const known = verified?.key === key ? verified.area : p.jmaFor === key ? p.jma : null;
  const area = known?.ambiguous ? null : known;
  return {
    name: p.name, lat: Number(p.lat.toFixed(4)), lon: Number(p.lon.toFixed(4)),
    office: area?.office, class10: area?.class10, code: area?.code,
  };
}

function syncAndroidCurrentPlace() {
  if (typeof ANDROID?.setCurrentPlace !== 'function') return;
  const geo = state.places.find((p) => p.geo && validCoordinates(p));
  if (!geo || !geoFreshKey || locationKey(geo) !== geoFreshKey) return;
  const payloadObj = androidPlacePayload(geo);
  if (!payloadObj) return;
  const payload = JSON.stringify(payloadObj);
  if (payload !== androidCurrentPlaceSent && ANDROID.setCurrentPlace(payload)) androidCurrentPlaceSent = payload;
}

function syncAndroidPlace() {
  syncAndroidCurrentPlace();
  if (!ANDROID?.setDefaultPlace) return;
  const p = androidDefaultPlace();
  const key = validCoordinates(p) ? locationKey(p) : null;
  const payload = JSON.stringify(androidPlacePayload(p));
  if (payload !== androidPlaceSent && ANDROID.setDefaultPlace(payload)) androidPlaceSent = payload;
  if (ANDROID.setPlaces) {
    const places = JSON.stringify(state.places.filter((p) => !p.geo && validCoordinates(p))
      .map((p) => ({ id: p.id, ...androidPlacePayload(p) })));
    if (places !== androidPlacesSent && ANDROID.setPlaces(places)) androidPlacesSent = places;
  }
  if (key && p.jmaFor !== key && navigator.onLine !== false && document.visibilityState !== 'hidden'
      && verifiedJmaAreas.get(p)?.key !== key
      && !(androidAreaLookup?.p === p && androidAreaLookup.key === key)) {
    const lookup = { p, key };
    androidAreaLookup = lookup;
    resolveJma(p).catch(() => {}).finally(() => {
      if (androidAreaLookup === lookup) androidAreaLookup = null;
    });
  }
}

function renderWidgetLocationSettings() {
  const section = $('widgetLocationSection');
  const supported = typeof ANDROID?.getWidgetLocation === 'function' && typeof ANDROID?.setWidgetLocation === 'function';
  section.hidden = !supported;
  if (!supported) return;
  let info;
  try { info = JSON.parse(ANDROID.getWidgetLocation()); }
  catch { section.hidden = true; return; }
  const mode = info?.mode === 'default' ? 'default' : 'current';
  $('widgetLocationMode').value = mode;
  const status = $('widgetLocationStatus');
  const actionWrap = $('widgetLocationActionWrap');
  const action = $('widgetLocationAction');
  if (mode !== 'current') {
    status.hidden = true;
    actionWrap.hidden = true;
    return;
  }
  const permission = info?.permission;
  if (permission === 'always') {
    status.textContent = '閉じている間も約30分ごとに現在地へ切り替えます。';
    status.hidden = false;
    actionWrap.hidden = true;
  } else if (permission === 'foreground') {
    status.textContent = 'アプリを開いたときの現在地を使います。閉じている間も追いかけるには『常に許可』にしてください。';
    status.hidden = false;
    action.textContent = '常に許可の設定を開く';
    action.dataset.action = 'settings';
    actionWrap.hidden = false;
  } else {
    status.textContent = '位置情報が許可されていません。今は起動時の地点を表示しています。';
    status.hidden = false;
    action.textContent = '位置情報を許可';
    action.dataset.action = 'request';
    actionWrap.hidden = false;
  }
}

const NOTIFICATION_SWITCHES = ['warnings', 'rain', 'morning', 'umbrella'];
function renderAndroidSettings() {
  const settings = JSON.parse(ANDROID.getWeatherSettings());
  const blockedChannels = settings.permission === 'granted' ? settings.blockedChannels ?? [] : [];
  for (const name of NOTIFICATION_SWITCHES) {
    $(`notify-${name}`).checked = settings[name] === true;
    $(`channel-${name}`).hidden = !blockedChannels.includes(name);
  }
  $('umbrellaSetting').hidden = typeof settings.umbrella !== 'boolean';
  $('morningTime').value = settings.morningTime;
  const place = androidDefaultPlace();
  $('androidWeatherPlace').textContent = validCoordinates(place)
    ? `通知の対象地点：${displayPlace(place)}` : '地点の管理で天気を表示する地点を登録してください。';
  $('notificationPermission').textContent = {
    granted: '端末の通知：許可されています',
    required: '端末の通知：通知を入にすると許可を確認します',
    denied: '端末の通知：許可されていません',
    blocked: '端末の通知：端末の設定で無効になっています',
  }[settings.permission];
  $('notificationSystemSettings').hidden = !blockedChannels.length && !['denied', 'blocked'].includes(settings.permission);
  if (ANDROID.isBatteryOptimizationIgnored) {
    const ignored = ANDROID.isBatteryOptimizationIgnored();
    $('batteryOptimizationStatus').textContent = ignored
      ? '電池の最適化：制限なし（更新が安定します）'
      : '電池の最適化を外すと更新が安定します。';
  }
  renderWidgetLocationSettings();
}

function isNewerVersion(tag, installed) {
  const parts = (version) => /^v?(\d+)\.(\d+)\.(\d+)$/.exec(version)?.slice(1).map(Number);
  const next = parts(tag), current = parts(installed);
  if (!next?.every(Number.isSafeInteger) || !current?.every(Number.isSafeInteger)) return false;
  const firstDifference = next.findIndex((number, i) => number !== current[i]);
  return firstDifference >= 0 && next[firstDifference] > current[firstDifference];
}

async function showAndroidRelease(installed) {
  const day = new Date().toDateString();
  let check = store.get('androidRelease', null);
  if (check?.day !== day) {
    // 通信に失敗した日は記録しない。次に開いたときに確認し直し、前に見つけた版の案内も残す。
    try {
      const data = await getJSON('https://api.github.com/repos/tngmshr/sorayomi/releases/latest', 7000);
      check = { day };
      if (/^v?\d+\.\d+\.\d+$/.test(data.tag_name)) {
        const url = new URL(data.html_url);
        if (url.origin === 'https://github.com' && !url.username && !url.password
            && url.pathname === '/tngmshr/sorayomi/releases/tag/' + data.tag_name) {
          check.release = { version: data.tag_name.replace(/^v/, ''), url: url.href };
        }
      }
      store.set('androidRelease', check);
    } catch {}
  }
  const release = check?.release;
  const dismissed = store.get('androidReleaseDismissed', []);
  if (!release || !isNewerVersion(release.version, installed) || dismissed.includes(release.version)) return;
  $('androidReleaseLink').href = release.url;
  $('androidReleaseLink').textContent = `新しい版 v${release.version} があります（ダウンロード）`;
  $('androidReleaseDismiss').onclick = () => {
    store.set('androidReleaseDismissed', [...dismissed, release.version]);
    $('androidRelease').hidden = true;
  };
  $('androidRelease').hidden = false;
}

function bootAndroid() {
  if (!ANDROID?.getWeatherSettings) return;
  const version = ANDROID.appVersion();
  $('appVersion').textContent = $('androidVersion').textContent = 'v' + version;
  let settingsOpener;
  for (const [button, parent, opener] of [
    ['androidSettingsBtn', 'placeDlg', 'placeBtn'],
    ['androidSettingsFromGeneral', 'settingsDlg', 'settingsBtn'],
  ]) {
    $(button).hidden = false;
    $(button).addEventListener('click', () => {
      renderAndroidSettings();
      $('widgetUpdateStatus').textContent = '';
      settingsOpener = $(opener);
      $(parent).close();
      $('androidSettings').showModal();
    });
  }
  $('androidSettingsClose').addEventListener('click', () => $('androidSettings').close());
  $('androidSettings').addEventListener('close', () => settingsOpener?.focus());
  $('androidWeatherForm').addEventListener('submit', (e) => e.preventDefault());
  $('androidWeatherForm').addEventListener('change', () => {
    const settings = Object.fromEntries(NOTIFICATION_SWITCHES.map((name) => [name, $(`notify-${name}`).checked]));
    settings.morningTime = $('morningTime').value;
    ANDROID.setWeatherSettings(JSON.stringify(settings));
    renderAndroidSettings();
  });
  $('notificationSystemSettings').addEventListener('click', () => ANDROID.openNotificationSettings());
  if (ANDROID.openBatteryOptimizationSettings) {
    $('batteryOptimizationSection').hidden = false;
    $('batteryOptimizationSettings').addEventListener('click', () => ANDROID.openBatteryOptimizationSettings());
  }
  if (typeof ANDROID.getWidgetLocation === 'function' && typeof ANDROID.setWidgetLocation === 'function') {
    $('widgetLocationMode').addEventListener('change', () => {
      ANDROID.setWidgetLocation($('widgetLocationMode').value);
      renderWidgetLocationSettings();
    });
    $('widgetLocationAction').addEventListener('click', () => {
      if ($('widgetLocationAction').dataset.action === 'request') ANDROID.requestWidgetLocationPermission?.();
      else ANDROID.openLocationPermissionSettings?.();
    });
  }
  $('widgetUpdate').addEventListener('click', () => {
    $('widgetUpdateStatus').textContent = {
      queued: 'ウィジェットの更新を依頼しました。',
      noWidget: 'ホーム画面にそらよみのウィジェットを追加してください。',
      noPlace: '地点の管理で地点を登録してください。',
    }[ANDROID.refreshWeatherWidget()];
  });
  window.sorayomiNotificationPermissionChanged = () => {
    if ($('androidSettings').open) renderAndroidSettings();
  };
  syncAndroidPlace();
  showAndroidRelease(version);
}

window.sorayomiBack = () => {
  const dialog = document.activeElement?.closest('dialog[open]') ?? [...document.querySelectorAll('dialog[open]')].at(-1);
  if (dialog) {
    dialog.close();
    return true;
  }
  const summary = [...document.querySelectorAll('details[open] > summary')]
    .findLast((element) => element.getClientRects().length);
  if (summary) {
    summary.parentElement.open = false;
    summary.focus();
    return true;
  }
  if (state.view === 'now') return false;
  setView('now');
  return true;
};

window.sorayomiOpenWidget = (tab, placeId) => {
  if (!['now', 'week', 'radar'].includes(tab)) return;
  for (const dialog of document.querySelectorAll('dialog[open]')) dialog.close();
  const place = placeId === '@current'
    ? state.places.find((entry) => entry.geo)
    : state.places.find((entry) => entry.id === placeId && !entry.geo);
  const id = place?.id ?? startupPlaceId();
  if (id && id !== state.currentId) selectPlace(id);
  setView(tab);
};

function boot() {
  if (MOCK_RASRF) {
    setView('radar');
    return;
  }
  if (!state.places.some((p) => p.id === state.defaultId)) state.defaultId = null;
  restoreLegacyCache();
  $('appVersion').textContent = 'v' + VERSION;
  $('radarThunder').checked = false;
  const seeThrough = $('radarSeeThrough');
  seeThrough.checked = store.get('radarSeeThrough', false) === true;
  seeThrough.addEventListener('change', () => {
    store.set('radarSeeThrough', seeThrough.checked);
    radar.show(radar.idx);
  });
  const catSetting = $('showCat');
  catSetting.checked = store.get('showCat', true) !== false;
  ANDROID?.setShowCat?.(catSetting.checked);
  catSetting.addEventListener('change', () => {
    store.set('showCat', catSetting.checked);
    renderWeatherCat();
    ANDROID?.setShowCat?.(catSetting.checked);
  });
  setupDisplaySettings();
  $('settingsBtn').addEventListener('click', () => $('settingsDlg').showModal());
  $('settingsClose').addEventListener('click', () => $('settingsDlg').close());
  const radarOptions = $('radarOptions');
  document.addEventListener('click', (e) => {
    if (radarOptions.open && !radarOptions.contains(e.target)) radarOptions.open = false;
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && radarOptions.open) {
      radarOptions.open = false;
      radarOptions.querySelector('summary').focus();
    }
  });
  document.querySelectorAll('.tabs button').forEach((b) => b.addEventListener('click', () => setView(b.dataset.view)));
  $('placeChips').addEventListener('click', (e) => {
    const chip = e.target.closest('.place-chip');
    if (chip) selectPlace(chip.dataset.id);
  });
  bindPlaceSwipe();
  $('hourlyPages').addEventListener('click', (e) => {
    const btn = e.target.closest('.hourly-page-btn');
    if (!btn || !state.forecast) return;
    state.hourlyPage = Number(btn.dataset.page);
    renderHourly(state.forecast.hourly, hourIndexNow(state.forecast, drawnForecastTime || forecastLocalTime(state.forecast)));
  });
  window.addEventListener('resize', syncListHeight);
  window.addEventListener('orientationchange', syncListHeight);
  $('warnings').addEventListener('toggle', syncListHeight, true);
  $('weekList').addEventListener('click', (e) => {
    const row = e.target.closest('.wrow');
    if (!row) return;
    const open = row.getAttribute('aria-expanded') === 'true';
    row.setAttribute('aria-expanded', String(!open));
    $(row.getAttribute('aria-controls')).hidden = open;
  });
  $('tomorrowCard').addEventListener('click', () => openWeekDay($('tomorrowCard').dataset.date));
  $('placeBtn').addEventListener('click', openPlaces);
  $('placeClose').addEventListener('click', () => $('placeDlg').close());
  $('refreshBtn').addEventListener('click', () => {
    syncAndroidPlace();
    refresh(true);
    if (state.view === 'radar') {
      if (radar.map) radar.update(true);
      else openRadar();
    }
  });
  $('main').addEventListener('click', (e) => {
    const source = e.target.closest('button[data-retry]')?.dataset.retry;
    if (!source) return;
    if (source === 'radar') {
      radar.retry();
    } else if (source === 'thunder') radar.loadThunder(true);
    else {
      const place = currentPlace();
      if (source === 'typhoons' || validCoordinates(place)) refreshSources(place, [source], true);
    }
  });
  $('registerGeo').addEventListener('click', registerCurrentLocation);
  $('registerGeoPanel').addEventListener('click', registerCurrentLocation);
  $('placeLabel').addEventListener('change', syncCustomLabel);
  $('placeEditForm').addEventListener('submit', savePlaceEditor);
  $('placeEditCancel').addEventListener('click', () => $('placeEditDlg').close());
  $('searchForm').addEventListener('submit', (e) => { e.preventDefault(); const q = $('searchInput').value.trim(); if (q) searchPlaces(q); });
  $('useGeo').addEventListener('click', async () => {
    const btn = $('useGeo'); btn.disabled = true; btn.textContent = '📍 現在地を取得中…';
    try {
      const pos = await getPosition();
      let p = state.places.find((x) => x.geo);
      if (!p) { p = { id: 'geo', name: '現在地', label: '', geo: true }; state.places.unshift(p); }
      setGeoCoordinates(p, pos);
      $('placeDlg').close();
      selectPlace(p.id, false);
    } catch (e) {
      alert(e.message + '。検索で地点を追加することもできます。');
    } finally { btn.disabled = false; btn.textContent = '📍 現在地を使う'; }
  });
  $('placeList').addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    const { pick, edit, del, move, id, default: defaultId } = b.dataset;
    if (pick) {
      $('placeDlg').close();
      selectPlace(pick);
    } else if (edit) {
      const p = state.places.find((x) => x.id === edit);
      if (p) openPlaceEditor(p, true);
    } else if (defaultId) {
      state.defaultId = defaultId;
      updatePlaceManagement();
    } else if (del) {
      const p = state.places.find((x) => x.id === del);
      if (!p || !confirm(`「${displayPlace(p)}」を削除しますか？`)) return;
      state.places = state.places.filter((x) => x.id !== del);
      delete state.cacheById[del];
      persistCache();
      if (state.defaultId === del) state.defaultId = null;
      if (state.currentId === del) selectPlace(startupPlaceId());
      updatePlaceManagement();
    } else if (move) {
      const i = state.places.findIndex((p) => p.id === id), next = i + Number(move);
      if (i < 0 || next < 0 || next >= state.places.length) return;
      [state.places[next], state.places[i]] = [state.places[i], state.places[next]];
      updatePlaceManagement();
    }
  });
  $('openSharePlaces').addEventListener('click', openPlaceSharing);
  $('sharePlaceClose').addEventListener('click', () => $('sharePlaceDlg').close());
  $('sharePlaceChoices').addEventListener('change', () => {
    $('sharePlaceSubmit').disabled = !$('sharePlaceChoices').querySelector(':checked');
    $('shareLinkField').hidden = true;
    $('sharePlaceStatus').textContent = '';
  });
  $('sharePlaceForm').addEventListener('submit', shareSelectedPlaces);
  $('acceptImport').addEventListener('click', () => finishPlaceImport(true));
  $('cancelImport').addEventListener('click', () => finishPlaceImport(false));
  $('shareWeather').addEventListener('click', shareTodayWeather);
  $('shareBtn').addEventListener('click', async () => {
    const url = appUrl();
    const result = await shareOrCopy({ title: 'そらよみ', text: '登録不要・広告なしの天気予報アプリ', url }, url);
    if (result === 'copied') toast('アドレスをコピーしました。');
    if (result === 'manual') alert(url);
  });
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
      syncAndroidPlace();
      updateForecastClock();
      refresh(false, 'auto');
      refreshVisibleWeather();
      refreshNowcastPoint(currentPlace(), nowcastPoint.status === 'error');
      if (state.view === 'radar') radar.activate();
    } else radar.deactivate();
  });

  window.addEventListener('offline', () => {
    activeRefresh = null;
    sourceRequests = {};
    radar.loading = false;
    radar.thunderLoading = false;
    nowcastPoint.inFlight = null;
    if (nowcastPoint.status === 'loading') {
      nowcastPoint.status = 'error';
      renderNowcastOutlook();
    }
    $('refreshBtn').classList.remove('spin');
    for (const source of WEATHER_SOURCES) {
      if (state.sources[source] !== 'loading') continue;
      state.sources[source] = 'error';
      renderWeatherSource(source);
    }
    if (state.warnings) {
      state.cachedWarnings = true;
      renderWarnings();
    }
    renderHeader();
    if (currentPlace()) showMessage('');
    updateForecastClock();
    if (state.view === 'radar') { radar.stop(); radar.renderStatus(); }
  });
  window.addEventListener('online', () => {
    syncAndroidPlace();
    refresh(true, 'auto');
    if (state.view === 'radar') {
      if (radar.map) {
        radar.show(radar.idx);
        radar.retry();
        radar.update(true);
      }
      else openRadar();
    }
  });
  let typhoonRoot = typhoonDataRoot();
  window.addEventListener('hashchange', () => {
    checkPlaceImport();
    const root = typhoonDataRoot();
    if (typhoonRoot === root) return;
    typhoonRoot = root;
    delete sourceRequests.typhoons;
    state.typhoons = null;
    refreshSources(currentPlace(), ['typhoons'], true);
  });

  const initialPlace = startupPlaceId();
  state.currentId = initialPlace;
  bootAndroid();
  applyPlaceCache(currentPlace());
  // ホーム画面のアイコン長押し（ショートカット）から開いた画面を優先する。
  const params = new URLSearchParams(location.search), requested = params.get('view');
  if (requested !== null) {
    params.delete('view');
    history.replaceState(null, '', location.pathname + (params.size ? '?' + params : '') + location.hash);
  }
  setView([requested, state.view].find((view) => ['now', 'hourly', 'week', 'radar'].includes(view)) ?? 'now');
  checkPlaceImport();
  refresh(true, 'auto');
  if (typhoonRoot !== TYPHOON_DATA && !validCoordinates(currentPlace())) refreshSources(currentPlace(), ['typhoons'], true);
  setInterval(() => {
    if (document.visibilityState !== 'visible') return;
    updateForecastClock();
    if (state.view === 'radar') radar.renderFrameTime();
    refreshVisibleWeather();
    refreshNowcastPoint(currentPlace(), false);
  }, 60000);

  if (!ANDROID && 'serviceWorker' in navigator && location.protocol !== 'file:') {
    navigator.serviceWorker.register('sw.js').catch(() => {});
  }
}
boot();
