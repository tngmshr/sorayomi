'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const { test } = require('node:test');
const radarForecast = require('../radar-forecast.js');

const app = fs.readFileSync(path.join(__dirname, '../app.js'), 'utf8');
const hour = 3600000;
const minute = 60000;
const reference = '2026-12-04T10:00';
const midnight = Date.parse('2026-12-04T15:00:00Z');
const tokyo = { id: 'tokyo-station', name: '東京駅', lat: 35.68124, lon: 139.76715 };
const local = (time) => new Date(time).toISOString().slice(0, 16);
const stamp = (time) => new Date(time).toISOString().slice(0, 19).replace(/\D/g, '');

function loadApp() {
  const elements = new Map();
  const element = (id) => {
    if (!elements.has(id)) elements.set(id, {
      hidden: false, classList: { remove() {} }, replaceChildren() {}, setAttribute() {}, querySelector: () => null,
    });
    return elements.get(id);
  };
  let now = midnight;
  class Clock extends Date {
    static now() { return now; }
  }
  const navigator = { onLine: true };
  const context = vm.createContext({
    URLSearchParams, Date: Clock, navigator, radarForecast, tokyo,
    window: {}, location: { hostname: '', hash: '' }, document: { getElementById: element },
  });
  // 起動だけを省き、製品の関数をそのまま実行する。
  assert.match(app, /\nboot\(\);\s*$/);
  vm.runInContext(app.replace(/\nboot\(\);\s*$/, ''), context, { filename: 'app.js' });
  return { context, element, navigator, setNow: (time) => { now = time; }, run: (code) => vm.runInContext(code, context) };
}

function forecastFixture() {
  const start = Date.parse(reference + 'Z');
  const series = (step, length) => ({
    time: Array.from({ length }, (_, i) => local(start + (i + 1) * step)),
    rain: Array(length).fill(0), showers: Array(length).fill(0), snowfall: Array(length).fill(0),
    precipitation: Array(length).fill(0), precipitation_probability: Array(length).fill(0),
  });
  return {
    utc_offset_seconds: 9 * 3600, current: { time: reference },
    hourly: series(hour, 20), minutely_15: series(15 * minute, 12),
    daily: { time: ['2026-12-04', '2026-12-05'], precipitation_probability_max: [50, 20] },
  };
}

test('15分値は2時間の目安。にわか雨と雪を分け、欠測は時間別へ', () => {
  const { context, run } = loadApp();
  const f = context.f = forecastFixture();
  f.minutely_15.showers[2] = 0.3;
  f.hourly.rain[2] = 0.7;
  const near = run(`rainOutlook(f, '${reference}')`);
  assert.match(near.message, /この先2時間のうちに雨の予測（目安）/);
  assert.doesNotMatch(near.message, /分で|まもなく|止み/);
  assert.match(near.later, /12時ごろから雨/);
  assert.equal(run("rainOutlook(f, '2026-12-04T10:15').later"), 'その後は雨の可能性。');

  f.minutely_15.showers[2] = 0;
  f.minutely_15.snowfall[2] = 0.3;
  f.hourly.rain[2] = 0;
  f.hourly.snowfall[2] = 1.5;
  f.hourly.precipitation[2] = 1;
  f.hourly.precipitation_probability[2] = 90;
  assert.match(run(`rainOutlook(f, '${reference}').message`), /雪の予測/);
  const daily = run(`todayPrecipitation(f, 0, '${reference}')`);
  assert.equal(daily.remaining, 90);
  assert.equal(daily.rain, 0);
  assert.equal(daily.snow, 1.5);
  assert.match(run(`umbrellaGuide(todayPrecipitation(f, 0, '${reference}')).join(' ')`), /雪に備えて/);
  for (const code of [
    `rainOutlook(f, '${reference}').message`, `fifteenHourRain(f.hourly, '${reference}')`,
    `umbrellaGuide(todayPrecipitation(f, 0, '${reference}')).join(' ')`,
  ]) assert.doesNotMatch(run(code), /雨|傘|☂/);
  assert.equal(run('precipitationWeatherCode({weather_code: 61, rain: 0, showers: 0, snowfall: 0.4})'), 73);

  f.minutely_15.snowfall[0] = null;
  assert.equal(run(`minutelyRain(f, '${reference}')`), null);
  assert.match(run(`rainOutlook(f, '${reference}').message`), /12時ごろから雪/);
  f.minutely_15.snowfall[0] = 0;
  f.minutely_15.time[3] = f.minutely_15.time[4];
  assert.equal(run(`minutelyRain(f, '${reference}')`), null);
});

test('1時間の積算は終端から1時間戻す。翌日0時の積算は前日分', () => {
  const { context, run } = loadApp();
  const f = context.f = forecastFixture();
  delete f.minutely_15;
  f.hourly.showers[1] = 0.6;
  f.hourly.precipitation_probability[13] = 90;
  f.hourly.precipitation_probability[14] = 100;
  f.hourly.showers[13] = 1;
  f.hourly.showers[14] = 2;
  assert.match(run(`rainOutlook(f, '${reference}').message`), /11時ごろから雨/);
  assert.match(run(`fifteenHourRain(f.hourly, '${reference}')`), /11時ごろ/);
  assert.equal(run("new Date(hourlyIntervalStart('2026-12-05T00:00')).toISOString()"), '2026-12-04T23:00:00.000Z');
  assert.equal(run("todayPrecipitation(f, 0, '2026-12-04T23:30').rain"), 1);
  assert.match(run("rainOutlook(f, '2026-12-04T23:30').message"), /今の時間帯/);
  f.hourly.showers[13] = 0;
  assert.match(run("rainOutlook(f, '2026-12-04T23:30').message"), /明日0時ごろから雨/);
  assert.equal(run("todayPrecipitation(f, 1, '2026-12-05T00:00').rain"), 2);
  assert.equal(run('precipitationTypes({ precipitation: 1, weather_code: 3 }).rain'), null);
  assert.equal(run('precipitationTypes({ precipitation: 1, weather_code: 73 }).rain'), 0);
});

test('鮮度の30分境界、保存済み予報で日付をまたぐ再描画、オンライン時の予報失敗', async () => {
  const { context, element, navigator, setNow, run } = loadApp();
  context.f = forecastFixture();
  setNow(midnight - 1);
  run(`state.places = [tokyo]; state.forecast = f; state.fetchedAt = ${midnight} - 30 * 60000;
    drawnForecastTime = forecastLocalTime(f);
    let redraws = 0;
    renderForecast = () => { redraws++; drawnForecastTime = forecastLocalTime(f); };`);
  assert.equal(run('forecastAgeMinutes(state.fetchedAt)'), null);
  assert.equal(run('todayIndex(f)'), 0);
  setNow(midnight);
  run('updateForecastClock()');
  assert.equal(element('updated').textContent, '30分前の予報');
  assert.equal(run('todayIndex(f)'), 1);
  assert.equal(run('redraws'), 1);

  run("getJSON = async () => { throw new Error('通信失敗'); };");
  await run("refreshSources(tokyo, ['forecast'], true)");
  assert.equal(element('offlineStatus').hidden, true);
  assert.match(element('message').innerHTML, /更新できませんでした。前回の予報/);
  assert.doesNotMatch(element('message').innerHTML, /オフライン/);
  navigator.onLine = false;
  run("renderWeatherSource('forecast')");
  assert.equal(element('offlineStatus').hidden, false);
  assert.match(element('offlineStatus').textContent, /^オフライン/);
  assert.equal(element('message').hidden, true);
});

test('分割区域は旧版の保存値を再確認し、警報欄に区域を絞れない旨を表示', async () => {
  const { context, element, run } = loadApp();
  context.class20s = {
    '1310400': { name: '新宿区', parent: '130010' },
    '1310101': { name: '試験区域1', parent: '130010' },
    '1310102': { name: '試験区域2', parent: '130010' },
  };
  assert.deepEqual(Array.from(run("warningAreaCodes(class20s, '13104')")), ['1310400']);
  assert.deepEqual(Array.from(run("warningAreaCodes(class20s, '13101')")), ['1310101', '1310102']);
  run(`
    state.places = [tokyo];
    tokyo.jma = { code: '1310101', office: '130000' };
    tokyo.jmaFor = locationKey(tokyo);
    getJSON = async (url) => {
      if (url.includes('LonLatToAddress')) return { results: { muniCd: '13101' } };
      if (url.endsWith('area.json')) return {
        class20s, class15s: {}, class10s: { '130010': { parent: '130000' } }, offices: { '130000': { name: '東京都' } },
      };
      throw new Error('区域を推測して警報を取得しました');
    };
  `);
  await run("refreshSources(tokyo, ['warnings'], true)");
  assert.match(element('warnings').innerHTML, /警報区域を一つに絞れません/);
  assert.doesNotMatch(element('warnings').innerHTML, /試験区域|発表なし|対象外/);
  assert.equal(run('state.warnings.ambiguous'), true);
});

test('レーダーは欠番・重複・順序の乱れに強く、実況15分・雷10分の境界を守る', () => {
  const { run } = loadApp();
  const latest = Date.parse('2026-12-01T08:20Z');
  const entries = [-65, -60, -35, -10, -5, 0].map((offset) => {
    const time = stamp(latest + offset * minute);
    return { basetime: time, validtime: time, elements: ['hrpns'] };
  });
  const past = radarForecast.recentObservations([entries[4], ...entries.reverse(), null]);
  assert.equal(past.length, 5);
  assert.equal(radarForecast.timestamp(past[0].validtime), latest - hour);
  assert.equal(past.at(-1).validtime, stamp(latest));
  assert.equal(radarForecast.nowcastFrames([past[4], { ...past[4], basetime: past[0].basetime }], 'hrpns')[0], past[4]);
  assert.equal(radarForecast.isRecentObservation(past[4], latest + 15 * minute), true);
  assert.equal(radarForecast.isRecentObservation(past[4], latest + 15 * minute + 1), false);
  assert.equal(radarForecast.isRecentObservation(past[4], latest - 1), false);
  assert.equal(run(`radarRelativeLabel({validtime:'${stamp(latest)}'}, {validtime:'${stamp(latest)}'}, ${latest + 16 * minute})`), '');
  assert.equal(radarForecast.closestFrameIndex(past, latest + 10 * minute, 10 * minute), 4);
  assert.equal(radarForecast.closestFrameIndex(past, latest + 10 * minute + 1, 10 * minute), -1);
  assert.equal(run('radarTileFailed({ failures: 3, loaded: 8, pendingSince: null })'), true);
  assert.equal(run('radarTileFailed({ failures: 1, loaded: 0, pendingSince: null })'), true);
  assert.equal(run('radarTileFailed({ failures: 1, loaded: 8, pendingSince: null })'), false);
  assert.equal(run('radarTileFailed({ failures: 0, loaded: 0, pendingSince: 2000 }, 13999)'), false);
  assert.equal(run('radarTileFailed({ failures: 0, loaded: 0, pendingSince: 2000 }, 14000)'), true);
});

test('再接続後に古い雨雲の時刻一覧が届いても新しい更新を上書きしない', async () => {
  const { run, context } = loadApp();
  const first = '20261201082000', second = '20261201082500';
  context.first = first;
  context.second = second;
  run(`
    const next = [];
    getJSON = (url) => !url.endsWith('targetTimes_N1.json') ? Promise.resolve([])
      : new Promise((resolve) => next.push((time) => resolve([{ basetime: time, validtime: time, elements: ['hrpns'] }])));
    radar.setStatus = () => {};
    radar.setFrames = (past) => { radar.frames = past; };
  `);
  const old = run('radar.load(true)');
  const current = run('radar.loading = false; radar.load(true)');
  run('next[1](second)');
  await current;
  run('next[0](first)');
  await old;
  assert.equal(run('radar.frames.at(-1).validtime'), second);
  assert.equal(run('radar.loading'), false);
});

test('サービスワーカーはアプリ本体の5xxとオフラインで保存分を返す', async () => {
  const listeners = {};
  const scope = 'https://example.test/sorayomi/';
  let network = () => new Response('混雑中', { status: 503 });
  let cached = new Response('保存したアプリ');
  const cache = { match: () => cached, put: () => {} };
  vm.runInNewContext(fs.readFileSync(path.join(__dirname, '../sw.js'), 'utf8'), {
    URL, Response, caches: { open: async () => cache },
    fetch: async () => network(),
    self: { registration: { scope }, addEventListener: (type, listener) => { listeners[type] = listener; } },
  });
  const request = (url) => {
    let response;
    listeners.fetch({ request: { url, method: 'GET' }, waitUntil() {}, respondWith(value) { response = value; } });
    return response;
  };
  assert.equal(await (await request(scope + 'app.js')).text(), '保存したアプリ');
  network = () => { throw new Error('オフライン'); };
  assert.equal((await request(scope)).status, 200);
  cached = undefined;
  assert.equal((await request(scope)).type, 'error');
  assert.equal(request('https://api.open-meteo.com/v1/forecast'), undefined);
});
