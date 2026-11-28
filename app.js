/* そらよみ — 無料の天気予報 PWA
   予報: Open-Meteo・気象庁 / 警報・雨雲・雷: 気象庁 / 地名: 国土地理院 */
'use strict';

const VERSION = '1.2.0';
const STALE_MS = 10 * 60 * 1000;
const RADAR_REFRESH_MS = 5 * 60 * 1000;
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
  forecast: null,
  jmaForecast: null,
  warnings: null,
  pm25: null,
  cachedWarnings: false,
  offline: false,
  fetchedAt: 0,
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
async function getJSON(url, timeoutMs = 15000) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const res = await fetch(url, { signal: ctl.signal });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    return await res.json();
  } finally { clearTimeout(timer); }
}

async function fetchForecast(p) {
  const q = new URLSearchParams({
    latitude: p.lat.toFixed(4), longitude: p.lon.toFixed(4), timezone: 'auto', forecast_days: '8', past_days: '1', wind_speed_unit: 'ms',
    current: 'temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,precipitation,is_day',
    hourly: 'temperature_2m,precipitation_probability,precipitation,weather_code,wind_speed_10m,is_day,relative_humidity_2m',
    daily: 'weather_code,temperature_2m_max,temperature_2m_min,apparent_temperature_max,apparent_temperature_min,precipitation_probability_max,precipitation_sum,sunrise,sunset,sunshine_duration,uv_index_max,wind_speed_10m_max',
    minutely_15: 'precipitation',
    forecast_minutely_15: '11',
  });
  const forecast = await getJSON('https://api.open-meteo.com/v1/forecast?' + q);
  if (!forecast.current?.time || !forecast.hourly?.time?.length || !forecast.daily?.time?.length) {
    throw new Error('予報データなし');
  }
  return forecast;
}

async function fetchPm25(p) {
  const q = new URLSearchParams({
    latitude: p.lat.toFixed(4), longitude: p.lon.toFixed(4), timezone: 'auto', forecast_days: '1', hourly: 'pm2_5',
  });
  const { hourly } = await getJSON('https://air-quality-api.open-meteo.com/v1/air-quality?' + q, 6000);
  const values = hourly?.pm2_5;
  if (values?.length !== 24 || !values.every(Number.isFinite)) return null;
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
    if (area.offices[parent]) return { office: parent, class10 };
    if (area.class10s[parent]) class10 = parent;
    parent = (area.class15s[parent] || area.class10s[parent])?.parent;
  }
  return null;
}

async function resolveJma(p) {
  const key = locationKey(p);
  // false（対象外）は v1.1.0 で政令市の照合を直したため保存値を使わず引き直す
  if (p.jma && p.jmaFor === key) {
    if (p.jma && p.jma.class10 === undefined) {
      // v1.0.0 で保存した市町村コードから一次細分区域を補う
      const area = await loadAreaJson().catch(() => null);
      if (area && key === p.jmaFor) {
        p.jma.class10 = jmaForecastArea(area, p.jma.code)?.class10 ?? null;
        savePlaces();
      }
    }
    return p.jma;
  }
  const rev = await getJSON(`https://mreversegeocoder.gsi.go.jp/reverse-geocoder/LonLatToAddress?lat=${p.lat}&lon=${p.lon}`);
  const muni = rev && rev.results && rev.results.muniCd;
  let jma = false; // false = 国内の市町村が見つからない（海外・海上など）
  if (muni) {
    const area = await loadAreaJson();
    const c20 = area.class20s;
    const m5 = String(muni).padStart(5, '0');
    // 政令市の区（例: 札幌市中央区 01101）は気象庁では市全体（0110000）で扱われるため、市のコードも試す
    const n = Number(m5);
    const cands = [m5, String(n - (n % 10)).padStart(5, '0'), String(n - (n % 100)).padStart(5, '0')];
    let code = cands.map((c) => c + '00').find((c) => c20[c])
      || cands.map((c) => Object.keys(c20).find((k) => k.startsWith(c))).find(Boolean) || null;
    const district = code && jmaForecastArea(area, code);
    if (district) jma = { code, ...district, name: c20[code].name, town: rev.results.lv01Nm || '' };
  }
  if (key === locationKey(p) && state.places.includes(p)) {
    p.jma = jma;
    p.jmaFor = key;
    savePlaces();
  }
  return jma;
}

async function fetchWarnings(jma) {
  if (!jma) return { outside: true };
  const data = await getJSON(`https://www.jma.go.jp/bosai/warning/data/r8/${jma.office}.json`);
  const reports = Array.isArray(data) ? data : [data];
  const found = new Map();
  let latest = null;
  for (const r of reports) {
    if (r.reportDatetime && (!latest || r.reportDatetime > latest)) latest = r.reportDatetime;
    const items = (r.warning && r.warning.class20Items) || [];
    const item = items.find((it) => it.areaCode === jma.code);
    if (!item) continue;
    for (const k of item.kinds || []) {
      if (!k.code || INACTIVE.includes(k.status)) continue;
      const def = JMA_KINDS[k.code] || [`警報・注意報（コード${k.code}）`, 20];
      const prev = found.get(k.code);
      if (!prev) found.set(k.code, { code: k.code, name: def[0], level: def[1], status: k.status });
    }
  }
  const list = [...found.values()].sort((a, b) => b.level - a.level || a.code.localeCompare(b.code));
  return { list, area: jma, reportDatetime: latest };
}

async function fetchJmaForecast(jma) {
  if (!jma) return null;
  const base = 'https://www.jma.go.jp/bosai/forecast/data';
  const [forecast, overview] = await Promise.all([
    getJSON(`${base}/forecast/${jma.office}.json`),
    getJSON(`${base}/overview_forecast/${jma.office}.json`, 6000).catch(() => null),
  ]);
  return formatJmaForecast(forecast, overview, jma);
}

function weeklyReliability(forecast, jma) {
  const series = forecast[1]?.timeSeries?.[0];
  const areas = series?.areas ?? [];
  const area = areas.find((a) => a.area.code === jma.class10)
    ?? areas.find((a) => a.area.code === jma.office) ?? areas[0];
  return Object.fromEntries((series?.timeDefines ?? []).flatMap((time, i) => {
    const grade = area?.reliabilities?.[i];
    return ['A', 'B', 'C'].includes(grade) ? [[time.slice(0, 10), grade]] : [];
  }));
}

function formatJmaForecast(forecast, overview, jma, now = Date.now()) {
  const reliabilities = weeklyReliability(forecast, jma);
  const report = forecast[0];
  const weather = report?.timeSeries?.find((s) => s.areas.some((a) => a.weathers));
  const rain = report?.timeSeries?.find((s) => s.areas.some((a) => a.pops));
  const area = weather?.areas.find((a) => a.area.code === jma.class10) ?? weather?.areas[0];
  if (!area) return { days: [], reliabilities };
  const pops = rain?.areas.find((a) => a.area.code === area.area.code)?.pops ?? [];
  // 気象庁の予報時刻は日本標準時。閲覧端末のタイムゾーンに依存させない
  const jstDate = (offset) => new Date(now + (9 + offset * 24) * 3600000).toISOString().slice(0, 10);
  const days = ['今日', '明日'].map((label, offset) => {
    const date = jstDate(offset);
    const index = weather.timeDefines.findIndex((t) => t.slice(0, 10) === date);
    const slots = (rain?.timeDefines ?? []).flatMap((t, i) => {
      if (t.slice(0, 10) !== date || !/^\d+$/.test(pops[i] ?? '')) return [];
      const start = Number(t.slice(11, 13));
      return [{ label: `${pad(start)}–${pad(start + 6)}時`, value: Number(pops[i]) }];
    });
    return { label, text: area.weathers[index]?.replace(/\s+/g, ' ').trim(), slots };
  });
  return { days, reliabilities, name: area.area.name, office: jma.office, issuedAt: report.reportDatetime, overview: overview?.text?.trim() };
}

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
  return n[Math.round(((deg % 360) + 360) % 360 / 22.5) % 16];
}
const r0 = (v) => (v == null || Number.isNaN(v) ? '-' : Math.round(v));
const r1 = (v) => (v == null ? '-' : (Math.round(v * 10) / 10).toFixed(1));
function esc(s) { return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])); }

function currentPlace() {
  return state.places.find((p) => p.id === state.currentId) || state.places[0] || null;
}

function hourIndexNow(f) {
  const nowKey = f.current.time.slice(0, 13); // YYYY-MM-DDTHH
  return f.hourly.time.findIndex((t) => t.slice(0, 13) >= nowKey);
}

function todayIndex(f) {
  return f.daily.time.indexOf(f.current.time.slice(0, 10));
}

function todayPrecipitation(f, today = todayIndex(f)) {
  const day = f.daily.time[today];
  if (!day) return { remaining: null, allDay: null, rain: null };
  const end = new Date(Date.parse(day + 'T00:00:00Z') + 86400000).toISOString().slice(0, 10) + 'T00:00';
  let remaining = null, rain = null;
  // 時刻は直前1時間の終端。翌日0時の値は今日23時台に当たる。
  f.hourly.time.forEach((time, i) => {
    if (time <= f.current.time || time > end) return;
    const prob = f.hourly.precipitation_probability[i], mm = f.hourly.precipitation[i];
    if (Number.isFinite(prob)) remaining = Math.max(remaining ?? 0, prob);
    if (Number.isFinite(mm)) rain = Math.max(rain ?? 0, mm);
  });
  return { remaining, allDay: f.daily.precipitation_probability_max[today], rain };
}
const percent = (value) => Number.isFinite(value) ? `${r0(value)}%` : '—';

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

function renderForecast() {
  const f = state.forecast;
  $('todayWeather').hidden = !f;
  $('shareWeather').hidden = !f;
  if (!f) {
    $('lifeGuide').hidden = true;
    $('hourlyList').replaceChildren();
    $('weekList').replaceChildren();
    $('weekReliability').hidden = true;
    return;
  }
  const c = f.current, h = f.hourly, d = f.daily;
  const today = todayIndex(f);
  const night = c.is_day === 0;
  const w = wx(c.weather_code, night);
  $('nowIcon').textContent = w.icon;
  $('nowTemp').textContent = r0(c.temperature_2m) + '°';
  $('nowLabel').textContent = `${w.label}・体感 ${r0(c.apparent_temperature)}°`;
  document.querySelector('.now-card').classList.toggle('night', night);
  const precipitation = todayPrecipitation(f, today);
  $('nowHiLo').innerHTML = `今日 <span class="hi">最高 ${r0(d.temperature_2m_max[today])}°</span> / 最低 ${r0(d.temperature_2m_min[today])}°`;
  $('nowPop').textContent = `降水確率 これから ${percent(precipitation.remaining)} ／ 1日 ${percent(precipitation.allDay)}`;
  const comparison = today >= 0 ? compareYesterday(d, today) : '';
  $('yesterdayCompare').textContent = comparison ? `昨日比  ${comparison}` : '';

  const i0 = hourIndexNow(f);
  const outlook = i0 >= 0 ? rainOutlook(f, i0, rainReferenceTime(f, state.fetchedAt)) : '';
  $('rainSoon').textContent = outlook && Date.now() - state.fetchedAt >= STALE_MS ? `取得時点の見通し　${outlook}` : outlook;
  const sr = d.sunrise[today]?.slice(11, 16) ?? '-';
  const ss = d.sunset[today]?.slice(11, 16) ?? '-';
  const cells = [
    ['湿度', `${r0(c.relative_humidity_2m)}<small>%</small>`],
    ['風', `${r1(c.wind_speed_10m)}<small>m/s</small>`],
    ['風向き', windDir(c.wind_direction_10m)],
    ['今日の雨量', `${r1(d.precipitation_sum[today])}<small>mm</small>`],
    ['UV指数', r0(d.uv_index_max[today])],
    ['日の出・入り', `<small>${sr}<br>${ss}</small>`],
  ];
  $('nowGrid').innerHTML = cells.map(([k, v]) => `<div class="cell"><div class="k">${k}</div><div class="v">${v}</div></div>`).join('');
  renderHourChart(h, i0);
  renderLifeGuide(f, today, precipitation);
  renderHourly(h, i0);
  renderWeek(d, h, today);
}

function rainReferenceTime(f, fetchedAt) {
  const current = Date.parse(f.current.time + 'Z');
  const localAt = fetchedAt + f.utc_offset_seconds * 1000;
  return localAt >= current && localAt - current < 15 * 60000
    ? new Date(localAt).toISOString().slice(0, 16) : f.current.time;
}

function minutelyRain(f, reference = f.current.time) {
  const series = f.minutely_15;
  if (!series?.time || !series.precipitation) return null;
  const now = Date.parse(reference + 'Z') / 60000;
  if (!Number.isFinite(now)) return null;
  const step = 15, until = now + 120;
  const firstEnd = Math.floor(now / step) * step + step;
  const first = series.time.indexOf(new Date(firstEnd * 60000).toISOString().slice(0, 16));
  if (first < 0) return null;
  // 降水量は直前15分の合計。欠測や区間の飛びがあれば時間別予報に任せる。
  const periods = [];
  for (let end = firstEnd; end - step < until; end += step) {
    const i = first + (end - firstEnd) / step;
    const mm = series.precipitation[i];
    if (!Number.isFinite(mm) || Date.parse(series.time[i] + 'Z') / 60000 !== end) return null;
    periods.push({ minutes: Math.max(0, end - step - now), wet: mm >= 0.1 });
  }
  const currentMm = f.current.precipitation;
  const wetNow = Number.isFinite(currentMm) ? currentMm >= 0.1 : periods[0].wet;
  const change = periods.find((p) => p.wet !== wetNow);
  if (change) return { kind: wetNow ? 'stop' : 'start', minutes: change.minutes };
  return { kind: wetNow ? 'wet' : 'dry' };
}

function nearRainOutlook(f, near, i0, reference) {
  const messages = {
    start: '雨が降り始めそう', stop: '雨が止みそう',
    wet: 'この先2時間は雨が続きそう', dry: '2時間は雨の心配なし',
  };
  const wait = near.minutes == null ? '' : near.minutes <= 5 ? 'まもなく' : `あと約${Math.round(near.minutes / 5) * 5}分で`;
  const message = `${near.kind === 'dry' ? '☀' : '☂'} ${wait}${messages[near.kind]}。`;
  const now = Date.parse(reference + 'Z');
  const h = f.hourly, cutoff = now + 2 * 3600000;
  // 15分予報に重ならない時間帯から、従来の雨量・確率の判定で探す。
  const later = h.time.findIndex((time, i) => {
    if (i < i0) return false;
    const start = Date.parse(time + 'Z') - 3600000;
    if (start < cutoff || start >= now + 6 * 3600000) return false;
    return hourlyWet(h.precipitation_probability[i] ?? 0, h.precipitation[i] ?? 0);
  });
  if (later < 0) return near.kind === 'dry' ? '☀ この先6時間は雨の心配なし。' : message;
  const t = new Date(Date.parse(h.time[later] + 'Z') - 3600000).getUTCHours();
  return `${message} その後は${t}時ごろに雨の可能性（${percent(h.precipitation_probability[later])}）。`;
}

const hourlyWet = (prob, mm) => (prob >= 50 && mm >= 0.1) || mm >= 0.5;
function rainOutlook(f, i0, reference = f.current.time) {
  const near = minutelyRain(f, reference);
  if (near) return nearRainOutlook(f, near, i0, reference);
  const c = f.current, h = f.hourly;
  // 雨の見通し（6時間以内に 降水確率50%以上 または 0.5mm 以上）
  let msg = '';
  const nowRain = (c.precipitation || 0) >= 0.1 || [51, 53, 55, 61, 63, 65, 80, 81, 82, 95].includes(c.weather_code);
  for (let i = i0; i < Math.min(i0 + 7, h.time.length); i++) {
    const prob = h.precipitation_probability[i] ?? 0, mm = h.precipitation[i] ?? 0;
    // 今の時間帯は実際の雨量で、先の時間は 確率50%以上かつ雨量あり（または0.5mm以上）で判断
    const wet = i === i0 ? mm >= 0.3 || nowRain : hourlyWet(prob, mm);
    if (wet) {
      const t = parseLocal(h.time[i]);
      if (nowRain) {
        msg = '☂ いま雨の予報です。';
      } else {
        msg = i === i0 ? '☂ まもなく雨の予報です。' : `☂ ${t.hh}時ごろから雨の可能性（${h.precipitation_probability[i]}%）`;
      }
      break;
    }
  }
  if (!msg) {
    const maxP = Math.max(0, ...h.precipitation_probability.slice(i0, i0 + 7).map((v) => v ?? 0));
    msg = maxP >= 50
      ? `☁ この先6時間：降水確率は最大 ${maxP}% ですが、雨量はほぼ無い見込みです`
      : `☀ この先6時間は雨の心配は小さめです（最大 ${maxP}%）`;
  }
  return msg;
}

function renderHourChart(h, start) {
  $('hourChart').hidden = start < 0;
  if (start < 0) return;
  const end = Math.min(start + 24, h.time.length);
  const step = 57;
  const width = (end - start) * step;
  const temps = h.temperature_2m.slice(start, end).filter(Number.isFinite);
  const min = Math.min(...temps), range = Math.max(4, Math.max(...temps) - min);
  const maxRain = Math.max(1, ...h.precipitation.slice(start, end).filter(Number.isFinite));
  const baseline = 192;
  let series = '', line = '', previous = false;
  for (let i = start; i < end; i++) {
    const x = (i - start + 0.5) * step;
    const t = parseLocal(h.time[i]);
    const w = wx(h.weather_code[i], h.is_day[i] === 0);
    const temp = h.temperature_2m[i], rain = h.precipitation[i];
    const y = Number.isFinite(temp) ? Math.round(125 - (temp - min) / range * 49) : null;
    const bar = rain > 0 ? Math.max(2, Math.round(rain / maxRain * 35)) : 0;
    const label = i === start ? '今' : t.hh === 0 ? `${t.m}/${t.d}` : `${t.hh}時`;
    series += `<g>
      <title>${t.m}/${t.d} ${t.hh}時 ${w.label}、気温 ${r0(temp)}℃、降水量 ${r1(rain)}mm</title>
      ${i !== start && t.hh === 0 ? `<line x1="${x - step / 2}" x2="${x - step / 2}" y1="2" y2="${baseline}" class="chart-midnight"/>` : ''}
      <text x="${x}" y="21" class="chart-time">${label}</text>
      <text x="${x}" y="48" class="chart-icon">${w.icon}</text>
      ${y === null ? '' : `<circle cx="${x}" cy="${y}" r="3.5" class="chart-dot"/><text x="${x}" y="${y - 10}" class="chart-temp">${r0(temp)}°</text>`}
      ${bar ? `<rect x="${x - 11}" y="${baseline - bar}" width="22" height="${bar}" rx="2" class="chart-rain"/>
        <text x="${x}" y="${baseline - bar - 4}" class="chart-rain-label">${r1(rain)}</text>` : ''}
    </g>`;
    if (y !== null) line += `${previous ? 'L' : 'M'}${x},${y} `;
    previous = y !== null;
  }
  $('hourChartScroll').innerHTML = `<svg width="${width}" height="202" role="img" aria-label="現在の時間帯から24時間の気温と降水量">
    <line x1="0" x2="${width}" y1="${baseline}" y2="${baseline}" class="chart-baseline"/>
    <path d="${line}" class="chart-line"/>${series}
  </svg>`;
}

function lifeGuides(f, today, precipitation) {
  const h = f.hourly, d = f.daily;
  const dayIndices = h.time.flatMap((t, i) => t.startsWith(d.time[today]) ? [i] : []);
  const daylight = dayIndices.filter((i) => h.is_day[i] === 1);
  const maxFor = (indices, values) => Math.max(-Infinity, ...indices.map((i) => values[i]).filter(Number.isFinite));

  const { remaining: pop, rain } = precipitation;
  let umbrella = '予報なし';
  if (Number.isFinite(pop) || Number.isFinite(rain)) {
    umbrella = pop >= 70 || rain >= 1 ? '必要' : pop >= 40 || rain >= 0.1 ? '折りたたみ' : '不要';
  }
  const umbrellaDetail = [Number.isFinite(pop) && `これから最大 ${percent(pop)}`, Number.isFinite(rain) && `1時間最大 ${r1(rain)}mm`]
    .filter(Boolean).join(' ／ ') || '今日の残り時間';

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
  return [
    ['☂️', '傘', umbrella, umbrellaDetail],
    ['👕', '服装', clothes, clothesDetail],
    ['🧺', '洗濯', laundry, laundryDetail],
    ['🌡️', '熱中症', heat, heatDetail],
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
  $('lifeCards').innerHTML = lifeGuides(f, today, precipitation).map(([icon, label, value, detail, note = 'アプリの目安']) => `
    <article class="life-card">
      <h3><span aria-hidden="true">${icon}</span> ${label}</h3>
      <strong>${value}</strong><p>${detail}</p><small>${note}</small>
    </article>`).join('');
}

function renderHourly(h, i0) {
  let html = '', lastDay = '';
  for (let i = i0; i >= 0 && i < Math.min(i0 + 48, h.time.length); i++) {
    const t = parseLocal(h.time[i]);
    const dayKey = `${t.m}/${t.d}`;
    if (dayKey !== lastDay) {
      if (lastDay) html += '</div>';
      html += `<div class="day">${t.m}月${t.d}日（${DOW[t.dow]}）</div><div class="hhead"><span>時刻</span><span></span><span>天気</span><span>気温</span><span>降水</span><span>風</span></div><div>`;
      lastDay = dayKey;
    }
    const ww = wx(h.weather_code[i], h.is_day[i] === 0);
    const prob = h.precipitation_probability[i] ?? 0;
    const mm = h.precipitation[i] ?? 0;
    html += `<div class="hrow${prob >= 50 || mm >= 0.5 ? ' rainy' : ''}"><span class="t">${t.hh}時</span><span class="i">${ww.icon}</span><span class="w">${ww.label}</span><span class="tp">${r0(h.temperature_2m[i])}°</span><span class="p">${prob}%${mm >= 0.1 ? `<br><small>${r1(mm)}mm</small>` : ''}</span><span class="wd">${r1(h.wind_speed_10m[i])}m</span></div>`;
  }
  $('hourlyList').innerHTML = html + (lastDay ? '</div>' : '');
}

function renderWeek(d, h, today) {
  const list = $('weekList');
  const expanded = new Set([...list.querySelectorAll('[aria-expanded="true"]')].map((b) => b.dataset.date));
  const end = Math.min(today + 7, d.time.length);
  const tmin = Math.min(...d.temperature_2m_min.slice(today, end).filter(Number.isFinite));
  const tmax = Math.max(...d.temperature_2m_max.slice(today, end).filter(Number.isFinite));
  const span = Math.max(1, tmax - tmin);
  let wk = '', hasReliability = false;
  for (let i = today; i >= 0 && i < end; i++) {
    const t = parseLocal(d.time[i]);
    const ww = wx(d.weather_code[i], false);
    const cls = t.dow === 0 ? 'sun' : t.dow === 6 ? 'sat' : '';
    const label = i === today ? '今日' : i === today + 1 ? '明日' : `${DOW[t.dow]}曜`;
    const left = ((d.temperature_2m_min[i] - tmin) / span) * 100;
    const width = ((d.temperature_2m_max[i] - d.temperature_2m_min[i]) / span) * 100;
    const mm = d.precipitation_sum[i] ?? 0;
    const date = d.time[i], id = 'week-' + date, open = expanded.has(date);
    const grade = state.jmaForecast?.reliabilities?.[date];
    hasReliability ||= ['A', 'B', 'C'].includes(grade);
    wk += `<article class="week-card">
      <button type="button" class="wrow" data-date="${date}" aria-expanded="${open}" aria-controls="${id}">
        <span class="d ${cls}">${label}<small>${t.m}/${t.d}</small></span>
        <span class="i" aria-hidden="true">${ww.icon}</span>
        <span class="w">${ww.label}<small>☂ ${r0(d.precipitation_probability_max[i])}%${mm >= 0.1 ? ` ・ ${r1(mm)}mm` : ''}
          ${['A', 'B', 'C'].includes(grade) ? `<span class="reliability" aria-label="気象庁の信頼度 ${grade}">${grade}</span>` : ''}</small></span>
        <span class="tmp"><span class="hi">${r0(d.temperature_2m_max[i])}°</span><span class="lo">${r0(d.temperature_2m_min[i])}°</span></span>
        <span class="week-chevron" aria-hidden="true"></span>
        <span class="bar" aria-hidden="true">${Number.isFinite(left) && Number.isFinite(width) ? `<i style="left:${left.toFixed(1)}%;width:${Math.min(100 - left, Math.max(2, width)).toFixed(1)}%"></i>` : ''}</span>
      </button>
      <div id="${id}" class="week-detail"${open ? '' : ' hidden'}>${weekDetail(d, h, i)}</div>
    </article>`;
  }
  list.innerHTML = wk;
  $('weekReliability').hidden = !hasReliability;
}

function weekDetail(d, h, day) {
  const date = d.time[day];
  const slots = h.time.map((time, i) => {
    if (time.slice(0, 10) !== date) return '';
    const { hh } = parseLocal(time);
    if (hh % 3) return '';
    const weather = wx(h.weather_code[i], h.is_day[i] === 0);
    return `<li><time datetime="${time}">${pad(hh)}時</time><span class="week-slot-icon" role="img" aria-label="${weather.label}" title="${weather.label}">${weather.icon}</span>
      <strong>${r0(h.temperature_2m[i])}°</strong><span class="week-pop" aria-label="降水確率 ${r0(h.precipitation_probability[i])}%">${r0(h.precipitation_probability[i])}%</span></li>`;
  }).join('');
  const stats = [
    ['日の出', d.sunrise[day]?.slice(11, 16) ?? '—'],
    ['日の入り', d.sunset[day]?.slice(11, 16) ?? '—'],
    ['最大風速', `${r1(d.wind_speed_10m_max[day])} m/s`],
    ['UV指数', r1(d.uv_index_max[day])],
  ];
  return `<ul class="week-slots" aria-label="3時間ごとの天気・気温・降水確率">${slots}</ul>
    <dl class="week-stats">${stats.map(([key, value]) => `<div><dt>${key}</dt><dd>${value}</dd></div>`).join('')}</dl>`;
}

function renderJmaForecast(data) {
  const box = $('jmaForecast');
  box.hidden = !data?.days.some((d) => d.text || d.slots.length);
  if (box.hidden) { box.innerHTML = ''; return; }
  const days = data.days.map(({ label, text, slots }) => `<div class="jma-day">
    <h3>${label}</h3>
    <p>${text ? esc(text) : '天気の発表なし'}</p>
    ${slots.length ? `<ul class="jma-pops" aria-label="${label}の降水確率">${slots.map((slot) => `<li><span>${slot.label}</span><strong>${slot.value}%</strong></li>`).join('')}</ul>` : ''}
  </div>`).join('');
  const overview = data.overview ?? '';
  const sentences = overview.match(/[^。！？]+[。！？]?/g) ?? [];
  const preview = sentences.slice(0, 3).join('').trim();
  const open = $('jmaOverviewMore')?.open;
  const issued = parseLocal(data.issuedAt);
  const href = `https://www.jma.go.jp/bosai/forecast/#area_type=offices&area_code=${encodeURIComponent(data.office)}`;
  box.innerHTML = `<h2 class="sec-title">気象庁の天気予報</h2>
    <div class="jma-card">
      <div class="jma-heading"><strong>${esc(data.name)}</strong><span>${issued.m}/${issued.d} ${pad(issued.hh)}:${pad(issued.mi)} 発表</span></div>
      ${days}
      ${overview ? `<div class="jma-overview"><h3>天気概況</h3><p class="jma-preview">${esc(preview || overview)}</p>
        ${sentences.length > 3 ? `<details id="jmaOverviewMore"${open ? ' open' : ''}><summary><span class="more-text">続きを読む</span><span class="less-text">閉じる</span></summary><p>${esc(overview)}</p></details>` : ''}</div>` : ''}
      <a class="jma-source" href="${href}" target="_blank" rel="noopener">気象庁で見る</a>
    </div>`;
}

function renderWarnings() {
  const box = $('warnings');
  const w = state.warnings;
  if (!w) { box.hidden = true; return; }
  box.hidden = false;
  if (w.outside) { box.innerHTML = '<div class="warn-none">この地点は気象庁の警報・注意報の対象外です（国外など）。</div>'; return; }
  if (w.error) { box.innerHTML = `<div class="warn-none">警報・注意報を取得できませんでした。<a href="https://www.jma.go.jp/bosai/warning/" target="_blank" rel="noopener">気象庁で確認</a></div>`; return; }
  const link = `https://www.jma.go.jp/bosai/warning/#area_type=class20s&area_code=${w.area.code}&lang=ja`;
  const when = w.reportDatetime ? new Date(w.reportDatetime) : null;
  const whenTxt = when ? `${when.getMonth() + 1}/${when.getDate()} ${pad(when.getHours())}:${pad(when.getMinutes())} 気象庁発表` : '';
  const notice = state.cachedWarnings ? '<div class="warn-cache">保存済みの警報・注意報です。最新の発表は気象庁で確認してください。</div>' : '';
  if (!w.list.length) {
    const status = state.cachedWarnings ? '保存時点で発表なし' : '警報・注意報は出ていません';
    box.innerHTML = `${notice}<div class="warn-none">${esc(w.area.name)}：${status}（${whenTxt}）<a href="${link}" target="_blank" rel="noopener">詳細</a></div>`;
    return;
  }
  box.innerHTML = notice + w.list.map((k) =>
    `<a class="warn lv${k.level / 10}" href="${link}" target="_blank" rel="noopener"><div><b>${esc(k.name)}</b><small>${esc(w.area.name)}・${esc(k.status)}・${whenTxt}</small></div><span class="go">›</span></a>`
  ).join('');
}

function renderHeader() {
  const p = currentPlace();
  $('placeName').textContent = p ? displayPlace(p) : '地点を選ぶ';
  if (state.fetchedAt) {
    const t = new Date(state.fetchedAt);
    $('updated').textContent = `${pad(t.getHours())}:${pad(t.getMinutes())} 更新`;
  } else $('updated').textContent = '';
  const offline = $('offlineStatus');
  offline.hidden = !p || !(state.offline || navigator.onLine === false);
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
  if (!html) { m.hidden = true; m.innerHTML = ''; return; }
  m.hidden = false; m.innerHTML = html;
}

/* ---------- 読み込み ---------- */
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
  state.jmaForecast = entry?.jmaForecast ?? null;
  state.cachedWarnings = Boolean(state.warnings);
  state.pm25 = null;
  state.offline = navigator.onLine === false;
  renderHeader();
  renderForecast();
  renderWarnings();
  renderJmaForecast(state.jmaForecast);
}

function cachePlaceData(p, data) {
  const key = locationKey(p), previous = state.cacheById[p.id];
  state.cacheById[p.id] = { ...(previous?.key === key ? previous : {}), ...data, key };
  persistCache();
}

let activeRefresh = null;
async function refresh(force = false, locate = true) {
  const p = currentPlace();
  renderHeader();
  if (!p) {
    showMessage('はじめに地点を選んでください。<br><button class="geo-btn" id="firstPick">📍 地点を選ぶ</button>');
    $('firstPick').onclick = openPlaces;
    return;
  }
  if (navigator.onLine === false) {
    if (state.warnings && !state.cachedWarnings) {
      state.cachedWarnings = true;
      renderWarnings();
    }
    showMessage('');
    return;
  }
  if (activeRefresh?.place === p) return;
  if (!force && !state.offline && state.forecast && Date.now() - state.fetchedAt < STALE_MS) return;
  const request = { place: p };
  activeRefresh = request;
  const isCurrent = () => activeRefresh === request && currentPlace() === p;
  if (!state.forecast) showMessage('予報を読み込んでいます…');
  $('refreshBtn').classList.add('spin');
  try {
    if (p.geo && locate) await getPosition().then((pos) => {
      if (!isCurrent()) return;
      const moved = setGeoCoordinates(p, pos);
      if (moved) applyPlaceCache(p);
    }).catch(() => {});
    if (!isCurrent()) return;
    if (!validCoordinates(p)) {
      showMessage('現在地を取得できませんでした。位置情報の設定を確認するか、地点を検索してください。');
      return;
    }
    if (!state.forecast) showMessage('予報を読み込んでいます…');
    if (state.view === 'radar' && p.geo) radar.center(p);
    const jma = resolveJma(p).then((area) => {
      if (p.geo && isCurrent()) updateGeoName(p, area);
      return area;
    });
    await Promise.all([
      fetchForecast(p).then((forecast) => {
        if (!isCurrent()) return;
        state.forecast = forecast;
        state.fetchedAt = Date.now();
        state.offline = false;
        cachePlaceData(p, { at: state.fetchedAt, forecast });
        showMessage('');
        renderHeader();
        renderForecast();
      }, () => {
        if (!isCurrent()) return;
        state.offline = true;
        showMessage('');
        renderHeader();
        if (state.forecast) renderForecast();
      }),
      jma.then(fetchWarnings).then((warnings) => {
        if (!isCurrent()) return;
        state.warnings = warnings;
        state.cachedWarnings = navigator.onLine === false;
        cachePlaceData(p, { warnings });
        renderWarnings();
      }, () => {
        if (!isCurrent()) return;
        state.cachedWarnings = Boolean(state.warnings && !state.warnings.error);
        state.warnings ||= { error: true };
        renderWarnings();
      }),
      jma.then(fetchJmaForecast).then((data) => {
        if (!isCurrent()) return;
        state.jmaForecast = data;
        cachePlaceData(p, { jmaForecast: data });
        renderJmaForecast(data);
        const f = state.forecast;
        if (f) renderWeek(f.daily, f.hourly, todayIndex(f));
      }, () => { /* 保存済みの気象庁予報があれば残す */ }),
      fetchPm25(p).catch(() => null).then((data) => {
        if (!isCurrent()) return;
        state.pm25 = data;
        const f = state.forecast;
        if (f) renderLifeGuide(f, todayIndex(f), todayPrecipitation(f));
      }),
    ]);
  } finally {
    if (activeRefresh === request) {
      activeRefresh = null;
      $('refreshBtn').classList.remove('spin');
    }
  }
}

function getPosition() {
  return new Promise((resolve, reject) => {
    if (!navigator.geolocation) { reject(new Error('この端末では現在地を使えません')); return; }
    navigator.geolocation.getCurrentPosition(
      (pos) => resolve({ lat: pos.coords.latitude, lon: pos.coords.longitude }),
      (err) => reject(new Error(err.code === 1 ? '位置情報の利用が許可されていません' : '現在地を取得できませんでした')),
      { enableHighAccuracy: false, timeout: 12000, maximumAge: 10 * 60 * 1000 }
    );
  });
}
function setGeoCoordinates(p, pos) {
  const moved = !validCoordinates(p) || locationKey(p) !== locationKey(pos);
  if (moved) {
    delete p.jma;
    delete p.jmaFor;
    if (!p.customName) p.name = '現在地';
  }
  p.lat = pos.lat; p.lon = pos.lon;
  savePlaces();
  return moved;
}

function updateGeoName(p, jma) {
  if (!p.customName) p.name = jma ? `現在地（${jma.name}${jma.town ? ' ' + jma.town : ''}）` : '現在地';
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
  if (!p.label) return (p.geo ? '📍 ' : '') + p.name;
  return `${PLACE_LABELS.get(p.label) ?? '📌'} ${p.label}（${p.name}）`;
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
}
function selectPlace(id, locate = true) {
  const changed = state.currentId !== id;
  state.currentId = id; savePlaces();
  if (changed || !locate) {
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
    start = e.touches.length === 1 && !e.target.closest('.chart-scroll, button, a, summary')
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
function renderPlaceList() {
  const ul = $('placeList');
  $('openSharePlaces').disabled = !state.places.some(validCoordinates);
  if (!state.places.length) { ul.innerHTML = '<li class="empty">まだ地点がありません。現在地を使うか、下で検索して追加してください。</li>'; return; }
  const cur = currentPlace();
  ul.innerHTML = state.places.map((p, i) => {
    const id = esc(p.id), name = esc(displayPlace(p)), isDefault = p.id === state.defaultId;
    return `<li class="${p === cur ? 'current' : ''}">
      <button type="button" class="pick" data-pick="${id}" aria-label="${name}の予報を表示"${p === cur ? ' aria-current="true"' : ''}>
        ${name}${isDefault ? '<small><span aria-hidden="true">★ </span>起動時に表示</small>' : ''}</button>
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
  $('searchResults').innerHTML = '';
  $('placeDlg').showModal();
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
  return location.origin === 'null' ? location.href.split(/[?#]/)[0] : location.origin + location.pathname;
}

async function shareOrCopy(data, clipboardText) {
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
  const { remaining, allDay } = todayPrecipitation(f, today);
  const temperature = `最高 ${r0(f.daily.temperature_2m_max[today])}℃ ／ 最低 ${r0(f.daily.temperature_2m_min[today])}℃`;
  const date = parseLocal(f.current.time);
  const weather = wx(f.daily.weather_code[today]).label;
  const text = `${displayPlace(p)}　${date.m}月${date.d}日の天気\n${weather}　${temperature}\n降水確率 これから ${percent(remaining)} ／ 1日 ${percent(allDay)}\n${appUrl()}`;
  const result = await shareOrCopy({ title: 'そらよみの天気', text }, text);
  if (result === 'copied') alert('今日の天気をコピーしました。');
  if (result === 'manual') alert(text);
}

/* ---------- 雨雲レーダー（気象庁 降水ナウキャスト） ---------- */
/* 気象庁の雨雲タイルは偶数ズーム（4・6・8・10）にしか無い。
   奇数ズームでは1つ下のズームのタイルを2倍の大きさで並べる */
let leafletLoading = null;
function loadLeaflet() {
  if (leafletLoading) return leafletLoading;
  const base = 'https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.min.';
  const css = Object.assign(document.createElement('link'), { rel: 'stylesheet', href: base + 'css' });
  const script = Object.assign(document.createElement('script'), { src: base + 'js' });
  leafletLoading = Promise.all([css, script].map((el) => new Promise((resolve, reject) => {
    el.onload = resolve;
    el.onerror = reject;
    document.head.append(el);
  }))).catch((error) => {
    css.remove();
    script.remove();
    leafletLoading = null;
    throw error;
  });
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
function nowcastFrames(frames, element) {
  return frames.filter((f) => f.elements?.includes(element))
    .sort((a, b) => a.validtime.localeCompare(b.validtime));
}

function radarTimestamp(v) {
  return Date.UTC(+v.slice(0, 4), +v.slice(4, 6) - 1, +v.slice(6, 8), +v.slice(8, 10), +v.slice(10, 12), +v.slice(12, 14));
}

function radarTimeLabel(v) {
  return new Date(radarTimestamp(v)).toLocaleTimeString('ja-JP', {
    hour: '2-digit', minute: '2-digit', timeZone: 'Asia/Tokyo',
  });
}

function closestThunderFrame(frames, validtime) {
  const target = radarTimestamp(validtime);
  let nearest = null, distance = Infinity;
  for (const frame of frames) {
    const next = Math.abs(radarTimestamp(frame.validtime) - target);
    if (next < distance || (next === distance && frame.basetime > nearest.basetime)) {
      nearest = frame;
      distance = next;
    }
  }
  return nearest;
}

const radar = {
  map: null, TileLayer: null, layers: {}, frames: [], idx: 0, timer: null, marker: null, loadedAt: 0,
  refreshTimer: null, loading: false,
  thunderFrames: [], thunderLayer: null, thunderUrl: '', thunderLoading: false, thunderError: false, thunderLoadedAt: 0,
  init() {
    if (this.map) return;
    if (!window.L) { this.setStatus('地図を読み込めませんでした。'); return; }
    const EvenZoomTileLayer = evenZoomLayer();
    this.TileLayer = EvenZoomTileLayer;
    this.map = L.map('map', { zoomControl: true, attributionControl: true, minZoom: 4, maxZoom: 13 });
    L.tileLayer('https://cyberjapandata.gsi.go.jp/xyz/pale/{z}/{x}/{y}.png', {
      maxZoom: 13, maxNativeZoom: 18,
      attribution: '<a href="https://maps.gsi.go.jp/development/ichiran.html" target="_blank" rel="noopener">国土地理院</a> | 雨雲: <a href="https://www.jma.go.jp/bosai/nowc/" target="_blank" rel="noopener">気象庁</a>',
    }).addTo(this.map);
    const p = currentPlace();
    this.map.setView(validCoordinates(p) ? [p.lat, p.lon] : [35.68, 139.76], 9);
    $('radarSlider').addEventListener('input', (e) => { this.stop(); this.show(Number(e.target.value)); });
    $('radarPlay').addEventListener('click', () => (this.timer ? this.stop() : this.play()));
    $('radarThunder').addEventListener('change', () => {
      this.showThunder();
      if ($('radarThunder').checked) this.loadThunder();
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
  setStatus(text) {
    $('radarStatus').textContent = text;
    $('radarStatus').hidden = !text;
  },
  activate() {
    if (!this.map || document.visibilityState === 'hidden' || this.refreshTimer) return;
    this.update();
    this.refreshTimer = setInterval(() => this.update(true), RADAR_REFRESH_MS);
  },
  deactivate() {
    clearInterval(this.refreshTimer);
    this.refreshTimer = null;
    this.stop();
  },
  update(force = false) {
    if (!this.map) return;
    this.load(force);
    if ($('radarThunder').checked) this.loadThunder(force);
  },
  async load(force) {
    if (this.loading || (!force && Date.now() - this.loadedAt < RADAR_REFRESH_MS)) return;
    this.loading = true;
    if (!this.frames.length) this.setStatus('雨雲データを読み込んでいます…');
    try {
      const [past, fut] = await Promise.all([
        getJSON(`${NOWCAST}/targetTimes_N1.json`),
        getJSON(`${NOWCAST}/targetTimes_N2.json`),
      ]);
      const pastF = nowcastFrames(past, 'hrpns').slice(-13);
      const latest = pastF.at(-1);
      if (!latest) throw new Error('雨雲データなし');
      const futF = nowcastFrames(fut, 'hrpns').filter((t) => t.validtime > latest.validtime)
        .filter((_, i) => i % 2 === 1); // 10分おき
      const selectedTime = this.idx === this.nowIdx ? null : this.frames[this.idx]?.validtime;
      Object.values(this.layers).forEach((l) => this.map.removeLayer(l));
      this.layers = {};
      this.frames = [...pastF.map((t) => ({ ...t, future: false })), ...futF.map((t) => ({ ...t, future: true }))];
      this.nowIdx = pastF.length - 1;
      this.loadedAt = Date.now();
      const s = $('radarSlider');
      s.max = String(this.frames.length - 1);
      s.disabled = false;
      $('radarPlay').disabled = this.frames.length < 2;
      const sameTime = this.frames.findIndex((f) => f.validtime === selectedTime);
      this.show(sameTime < 0 ? this.nowIdx : sameTime);
      this.setStatus('');
    } catch (e) {
      this.setStatus(this.frames.length ? '雨雲データを更新できませんでした。前回の内容を表示しています。' : '雨雲データを取得できませんでした。');
    } finally {
      this.loading = false;
    }
  },
  async loadThunder(force = false) {
    if (this.thunderLoading || (!force && Date.now() - this.thunderLoadedAt < RADAR_REFRESH_MS)) return;
    this.thunderLoading = true;
    this.showThunder();
    try {
      const frames = await getJSON(`${NOWCAST}/targetTimes_N3.json`);
      this.thunderFrames = nowcastFrames(frames, 'thns');
      this.thunderLoadedAt = Date.now();
      this.thunderError = false;
    } catch (e) {
      this.thunderFrames = [];
      this.thunderLoadedAt = 0;
      this.thunderError = true;
    } finally {
      this.thunderLoading = false;
      this.showThunder();
    }
  },
  showThunder() {
    const enabled = $('radarThunder').checked;
    $('thunderLegend').hidden = !enabled;
    const rain = this.frames[this.idx];
    const frame = enabled && rain ? closestThunderFrame(this.thunderFrames, rain.validtime) : null;
    const label = $('thunderTime');
    if (!frame) {
      if (this.thunderLayer) this.thunderLayer.remove();
      this.thunderLayer = null;
      this.thunderUrl = '';
      label.textContent = !enabled ? '' : this.thunderLoading ? '読み込み中…'
        : this.thunderError ? '雷データを取得できませんでした'
        : rain ? '雷データなし' : '雨雲データを待っています';
      return;
    }
    const url = `${NOWCAST}/${frame.basetime}/none/${frame.validtime}/surf/thns/{z}/{x}/{y}.png`;
    if (this.thunderLayer && url !== this.thunderUrl) this.thunderLayer.setUrl(url);
    if (!this.thunderLayer) this.thunderLayer = new this.TileLayer(url, {
      opacity: 0.8, maxNativeZoom: 10, minNativeZoom: 4, maxZoom: 13, zIndex: 6,
    }).addTo(this.map);
    this.thunderUrl = url;
    label.textContent = `雷 ${radarTimeLabel(frame.validtime)}${frame.validtime > frame.basetime ? ' 予測' : ''}`;
  },
  layer(f) {
    const key = f.basetime + f.validtime;
    if (!this.layers[key]) {
      this.layers[key] = new this.TileLayer(`${NOWCAST}/${f.basetime}/none/${f.validtime}/surf/hrpns/{z}/{x}/{y}.png`, {
        opacity: 0, maxNativeZoom: 10, minNativeZoom: 4, maxZoom: 13, zIndex: 5,
      }).addTo(this.map);
    }
    return this.layers[key];
  },
  show(i) {
    if (!this.frames[i]) return;
    this.idx = i;
    const f = this.frames[i];
    Object.values(this.layers).forEach((l) => l.setOpacity(0));
    this.layer(f).setOpacity(0.75);
    const nxt = this.frames[i + 1]; if (nxt) this.layer(nxt); // 先読み
    const tt = radarTimeLabel(f.validtime);
    const el = $('radarTime');
    el.textContent = i === this.nowIdx ? `${tt} 現在` : f.future ? `${tt} 予測` : tt;
    el.classList.toggle('future', !!f.future);
    $('radarSlider').value = String(i);
    this.showThunder();
  },
  play() {
    if (this.frames.length < 2) return;
    $('radarPlay').textContent = '❚❚'; $('radarPlay').setAttribute('aria-label', '一時停止');
    if (this.idx >= this.frames.length - 1) this.show(0);
    this.timer = setInterval(() => {
      this.show((this.idx + 1) % this.frames.length);
    }, 700);
  },
  stop() {
    clearInterval(this.timer); this.timer = null;
    $('radarPlay').textContent = '▶'; $('radarPlay').setAttribute('aria-label', '再生');
  },
};

/* ---------- 画面切り替え ---------- */
async function openRadar() {
  if (!radar.map) {
    radar.setStatus('地図を読み込んでいます…');
    try { await loadLeaflet(); }
    catch (e) { radar.setStatus('地図を読み込めませんでした。'); return; }
    if (state.view !== 'radar') return;
    radar.init();
  }
  if (!radar.map) return;
  radar.map.invalidateSize();
  radar.center(currentPlace());
  radar.activate();
}

function setView(v) {
  state.view = v; store.set('view', v);
  document.querySelectorAll('.view').forEach((s) => s.classList.toggle('active', s.id === 'view-' + v));
  document.querySelectorAll('.tabs button').forEach((b) => b.classList.toggle('active', b.dataset.view === v));
  $('warnings').style.display = v === 'radar' ? 'none' : '';
  if (v === 'radar') openRadar();
  else radar.deactivate();
  window.scrollTo(0, 0);
}

/* ---------- 起動 ---------- */
function boot() {
  if (!state.places.some((p) => p.id === state.defaultId)) state.defaultId = null;
  restoreLegacyCache();
  $('appVersion').textContent = 'v' + VERSION;
  $('radarThunder').checked = false;
  document.querySelectorAll('.tabs button').forEach((b) => b.addEventListener('click', () => setView(b.dataset.view)));
  $('placeChips').addEventListener('click', (e) => {
    const chip = e.target.closest('.place-chip');
    if (chip) selectPlace(chip.dataset.id);
  });
  bindPlaceSwipe();
  $('weekList').addEventListener('click', (e) => {
    const row = e.target.closest('.wrow');
    if (!row) return;
    const open = row.getAttribute('aria-expanded') === 'true';
    row.setAttribute('aria-expanded', String(!open));
    $(row.getAttribute('aria-controls')).hidden = open;
  });
  $('placeBtn').addEventListener('click', openPlaces);
  $('placeClose').addEventListener('click', () => $('placeDlg').close());
  $('refreshBtn').addEventListener('click', () => {
    refresh(true);
    if (state.view === 'radar') {
      if (radar.map) radar.update(true);
      else openRadar();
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
    if (result === 'copied') alert('アドレスをコピーしました。');
    if (result === 'manual') alert(url);
  });
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
      refresh(false);
      if (state.view === 'radar') radar.activate();
    } else radar.deactivate();
  });

  window.addEventListener('offline', () => {
    activeRefresh = null;
    $('refreshBtn').classList.remove('spin');
    refresh(true);
  });
  window.addEventListener('online', () => {
    refresh(true);
    if (state.view === 'radar') {
      if (radar.map) radar.update(true);
      else openRadar();
    }
  });
  window.addEventListener('hashchange', checkPlaceImport);

  const initialPlace = startupPlaceId();
  state.currentId = initialPlace;
  applyPlaceCache(currentPlace());
  setView(['now', 'hourly', 'week', 'radar'].includes(state.view) ? state.view : 'now');
  checkPlaceImport();
  refresh(true);

  if ('serviceWorker' in navigator && location.protocol !== 'file:') {
    navigator.serviceWorker.register('sw.js').catch(() => {});
  }
}
boot();
