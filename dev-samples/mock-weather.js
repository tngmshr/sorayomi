'use strict';

/* 画面確認用の架空データ。通信先をすべて差し替えるので、ネット接続なしで動く。 */
const fs = require('node:fs');
const path = require('node:path');
const zlib = require('node:zlib');

const HOUR = 3600000;
const root = path.join(__dirname, '..');
const pad = (n) => String(n).padStart(2, '0');
const local = (time) => new Date(time).toISOString().slice(0, 16);
const stamp = (time) => new Date(time).toISOString().slice(0, 19).replace(/\D/g, '');

// 気温の低い側・高い側、天気の並びだけを変えた見本。
const SCENARIOS = {
  winter: { low: 1, high: 11, codes: [1, 61, 3, 0, 71, 2, 1, 0], rainAt: [14, 20] },
  snow: { low: -7, high: 1, codes: [73, 75, 71, 3, 1, 0, 2, 3], snowAt: [6, 23] },
  summer: { low: 27, high: 36, codes: [0, 95, 1, 1, 2, 63, 3, 1], rainAt: [38, 42], gust: 24 },
  dry: { low: 12, high: 21, codes: [0, 0, 1, 2, 1, 0, 1, 3] },
};

function forecast(now, name = 'winter') {
  const s = SCENARIOS[name], jst = now + 9 * HOUR;
  const today = Math.floor(jst / (24 * HOUR)) * 24 * HOUR, start = today - 24 * HOUR;
  const hours = Array.from({ length: 9 * 24 }, (_, i) => start + i * HOUR);
  const wet = (range, t) => range && t > today + range[0] * HOUR && t <= today + range[1] * HOUR;
  const mid = (s.low + s.high) / 2, half = (s.high - s.low) / 2;
  const wave = (t) => Math.cos((new Date(t).getUTCHours() - 14) / 24 * 2 * Math.PI);
  const rain = hours.map((t) => wet(s.rainAt, t) ? 1.4 : 0);
  const snowfall = hours.map((t) => wet(s.snowAt, t) ? 0.7 : 0);
  const zero = hours.map(() => 0);
  const code = (t) => wet(s.snowAt, t) ? 73 : wet(s.rainAt, t) ? 61 : [1, 2, 3][Math.floor((t - start) / HOUR / 5) % 3];
  const series = {
    time: hours.map(local),
    temperature_2m: hours.map((t) => Number((mid + half * wave(t)).toFixed(1))),
    precipitation_probability: hours.map((t) => wet(s.rainAt, t) || wet(s.snowAt, t) ? 80 : 10),
    precipitation: hours.map((_, i) => Number((rain[i] + snowfall[i]).toFixed(1))),
    rain, showers: zero, snowfall,
    weather_code: hours.map(code),
    wind_speed_10m: hours.map((_, i) => 2 + i % 5),
    wind_gusts_10m: hours.map((_, i) => (s.gust ?? 6) + i % 5),
    wind_direction_10m: hours.map((_, i) => i * 20 % 360),
    is_day: hours.map((t) => { const h = new Date(t).getUTCHours(); return h >= 7 && h < 17 ? 1 : 0; }),
    relative_humidity_2m: hours.map((t) => Math.round(55 - 20 * wave(t))),
    pressure_msl: hours.map((_, i) => Number((1018 - 9 * Math.sin(i / 14)).toFixed(1))),
  };
  const days = Array.from({ length: 9 }, (_, i) => start + i * 24 * HOUR);
  const date = days.map((t) => local(t).slice(0, 10));
  const at = Math.floor((jst - start) / HOUR);
  const pick = (key) => series[key][at];
  const quarter = Math.floor(jst / 900000) * 900000;
  const quarters = Array.from({ length: 11 }, (_, i) => quarter + i * 900000);
  return {
    utc_offset_seconds: 32400, elevation: 35, timezone: 'Asia/Tokyo',
    current: {
      time: local(quarter), temperature_2m: pick('temperature_2m'), apparent_temperature: pick('temperature_2m') - 2,
      relative_humidity_2m: pick('relative_humidity_2m'), weather_code: pick('weather_code'),
      wind_speed_10m: pick('wind_speed_10m'), wind_gusts_10m: pick('wind_gusts_10m'), wind_direction_10m: 320,
      pressure_msl: pick('pressure_msl'),
      precipitation: 0, rain: pick('rain'), showers: 0, snowfall: pick('snowfall'), is_day: pick('is_day'),
    },
    hourly: series,
    daily: {
      time: date, weather_code: date.map((_, i) => s.codes[Math.max(0, i - 1)]),
      temperature_2m_max: date.map((_, i) => s.high + (i * 3) % 5 - 2), temperature_2m_min: date.map((_, i) => s.low + (i * 2) % 3 - 1),
      apparent_temperature_max: date.map(() => s.high - 1), apparent_temperature_min: date.map(() => s.low - 3),
      precipitation_probability_max: date.map((_, i) => [10, 80, 80, 30, 10, 60, 20, 10, 10][i]),
      precipitation_sum: date.map((_, i) => [0, 8.4, 12, 0, 0, 3.2, 0, 0, 0][i]),
      snowfall_sum: date.map((_, i) => name === 'snow' ? [0, 12, 21, 4, 0, 0, 0, 0, 0][i] : 0),
      sunrise: date.map((d) => d + 'T06:47'), sunset: date.map((d) => d + 'T16:32'),
      sunshine_duration: date.map(() => 21000), uv_index_max: date.map(() => name === 'summer' ? 9.2 : 2.4),
      wind_speed_10m_max: date.map((_, i) => 5 + i), wind_gusts_10m_max: date.map((_, i) => (s.gust ?? 8) + i),
    },
    minutely_15: {
      time: quarters.map(local), rain: quarters.map(() => 0), showers: quarters.map(() => 0),
      snowfall: quarters.map(() => name === 'snow' ? 0.2 : 0),
    },
  };
}

const AREA = {
  offices: { 130000: { name: '東京都' } },
  class10s: { 130010: { name: '東京地方', parent: '130000' } },
  class15s: { 130011: { name: '２３区西部', parent: '130010' } },
  class20s: { 1310400: { name: '新宿区', parent: '130011' } },
};

function warnings(now, active) {
  const at = new Date(now + 9 * HOUR - 2 * HOUR).toISOString().slice(0, 19) + '+09:00';
  const kinds = active ? [{ code: '14', status: '発表', additions: ['竜巻', 'ひょう'] }, { code: '03', status: '発表' }]
    : [{ status: '発表警報・注意報はなし' }];
  return [{ reportDatetime: at, dataTypeCode: 'a', headlineText: active ? '東京地方では、２３日夜のはじめ頃まで低い土地の浸水に警戒してください。' : '',
    warning: { class20Items: [{ areaCode: '1310400', kinds }] } }];
}

function jmaForecast(now) {
  const base = Math.floor((now + 9 * HOUR) / (24 * HOUR)) * 24 * HOUR;
  const iso = (t) => new Date(t).toISOString().slice(0, 19) + '+09:00';
  const area = { name: '東京地方', code: '130010' };
  return [{
    reportDatetime: iso(base + 5 * HOUR),
    timeSeries: [
      { timeDefines: [0, 1, 2].map((d) => iso(base + d * 24 * HOUR)), areas: [{ area, weathers: ['くもり　昼過ぎ　から　雨　所により　雷　を伴う', '晴れ　時々　くもり', '晴れ'] }] },
      { timeDefines: [6, 12, 18, 24, 30, 36, 42].map((h) => iso(base + h * HOUR)), areas: [{ area, pops: ['10', '60', '80', '20', '0', '0', '10'] }] },
    ],
  }, { timeSeries: [{ timeDefines: [1, 2, 3, 4, 5, 6, 7].map((d) => iso(base + d * 24 * HOUR)),
    areas: [{ area: { name: '東京地方', code: '130010' }, reliabilities: ['', 'A', 'A', 'B', 'C', 'B', 'A'] }] }] }];
}

// 透明な下地に雨の色の円を置いた 256px のタイル。
function png(paint) {
  const size = 256, raw = Buffer.alloc((size * 4 + 1) * size);
  for (let y = 0; y < size; y++) for (let x = 0; x < size; x++) raw.set(paint(x, y), y * (size * 4 + 1) + 1 + x * 4);
  const chunk = (type, data) => {
    const body = Buffer.concat([Buffer.from(type), data]), out = Buffer.alloc(body.length + 8);
    out.writeUInt32BE(data.length); body.copy(out, 4); out.writeUInt32BE(zlib.crc32(body), body.length + 4);
    return out;
  };
  const head = Buffer.alloc(13);
  head.writeUInt32BE(size, 0); head.writeUInt32BE(size, 4); head.set([8, 6, 0, 0, 0], 8);
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', head), chunk('IDAT', zlib.deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
}
const rainTile = png((x, y) => {
  const d = Math.hypot(x - 120, y - 130);
  return d < 30 ? [250, 245, 0, 255] : d < 60 ? [0, 65, 255, 255] : d < 95 ? [160, 210, 255, 255] : [0, 0, 0, 0];
});
const mapTile = png((x, y) => x % 64 === 0 || y % 80 === 0 ? [190, 198, 206, 255] : [238, 240, 238, 255]);

function radarTimes(now) {
  const base = Math.floor(now / 300000) * 300000;
  const frame = (b, v, elements) => ({ basetime: stamp(b), validtime: stamp(v), elements });
  const hour = Math.floor(now / HOUR) * HOUR;
  return {
    N1: Array.from({ length: 37 }, (_, i) => frame(base - i * 300000, base - i * 300000, ['hrpns', 'hrpns_nd'])),
    N2: Array.from({ length: 12 }, (_, i) => frame(base, base + (i + 1) * 300000, ['hrpns', 'hrpns_nd'])),
    N3: Array.from({ length: 13 }, (_, i) => frame(base, base + (i - 6) * 600000, ['thns'])),
    rasrf: Array.from({ length: 15 }, (_, i) => ({ ...frame(hour, hour + (i + 1) * HOUR, ['rasrf']), member: 'none' })),
  };
}

const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.webp': 'image/webp', '.png': 'image/png', '.svg': 'image/svg+xml', '.webmanifest': 'application/manifest+json' };

async function mockWeather(context, { now, scenario = 'winter', warning = false, fail = [] }) {
  const requests = [], unexpected = [];
  await context.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const json = (body) => route.fulfill({ json: body, headers: { 'access-control-allow-origin': '*' } });
    requests.push(url.href);
    if (fail.some((part) => url.href.includes(part))) return route.abort();
    if (url.hostname === 'localhost') {
      const file = path.join(root, decodeURIComponent(url.pathname) === '/' ? 'index.html' : decodeURIComponent(url.pathname));
      if (!file.startsWith(root) || !fs.existsSync(file)) return route.fulfill({ status: 404 });
      return route.fulfill({ body: fs.readFileSync(file), contentType: TYPES[path.extname(file)] ?? 'application/octet-stream' });
    }
    if (url.hostname === 'api.open-meteo.com') {
      const count = url.searchParams.get('latitude').split(',').length;
      return json(count > 1 ? Array.from({ length: count }, () => forecast(now, scenario)) : forecast(now, scenario));
    }
    if (url.hostname === 'air-quality-api.open-meteo.com') {
      const day = local(now + 9 * HOUR).slice(0, 10);
      return json({ hourly: { time: Array.from({ length: 24 }, (_, i) => `${day}T${pad(i)}:00`), pm2_5: Array(24).fill(12.4) } });
    }
    if (url.hostname === 'mreversegeocoder.gsi.go.jp') return json({ results: { muniCd: '13104', lv01Nm: '西新宿二丁目' } });
    if (url.hostname === 'msearch.gsi.go.jp') return json([{ properties: { title: '東京都新宿区' }, geometry: { coordinates: [139.7036, 35.6938] } }]);
    if (url.hostname === 'tile.openstreetmap.jp' || url.hostname === 'cyberjapandata.gsi.go.jp') return route.fulfill({ body: mapTile, contentType: 'image/png' });
    const p = url.pathname, times = radarTimes(now);
    if (url.hostname === 'www.jma.go.jp') {
      if (p.endsWith('/area.json')) return json(AREA);
      if (p.includes('/warning/data/r8/')) return json(warnings(now, warning));
      if (p.includes('/overview_forecast/')) return json({ text: '本州付近は高気圧に覆われています。\n東京地方は、晴れや曇りとなっています。夕方から雨の降る所があるでしょう。伊豆諸島では強風に注意してください。' });
      if (p.includes('/forecast/data/forecast/')) return json(jmaForecast(now));
      if (p.endsWith('/amedastable.json')) return json({ 44132: { kjName: '東京', lat: [35, 41.5], lon: [139, 45.0], alt: 25 } });
      if (p.endsWith('/latest_time.txt')) return route.fulfill({ body: new Date(Math.floor(now / 600000) * 600000 + 9 * HOUR).toISOString().slice(0, 19) + '+09:00' });
      if (p.includes('/amedas/data/map/')) return json({ 44132: { temp: [3.4, 0], humidity: [48, 0], precipitation1h: [0, 0], wind: [2.1, 0], windDirection: [15, 0], sun1h: [0.8, 0] } });
      if (p.endsWith('/targetTc.json')) return json([]);
      const kind = p.match(/targetTimes_(N\d)\.json$/)?.[1];
      if (kind) return json(times[kind]);
      if (p.endsWith('/rasrf/targetTimes.json')) return json(times.rasrf);
      if (p.endsWith('.png')) return route.fulfill({ body: rainTile, contentType: 'image/png' });
    }
    unexpected.push(url.href);
    return route.abort();
  });
  return { requests, unexpected };
}

const PLACES = [
  { id: 'home', name: '新宿区', label: '自宅', lat: 35.6938, lon: 139.7036 },
  { id: 'work', name: '横浜市西区', label: '職場', lat: 35.4537, lon: 139.6317 },
];

module.exports = { mockWeather, forecast, PLACES, SCENARIOS };
