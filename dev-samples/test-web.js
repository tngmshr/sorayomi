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

function loadApp(window = {}) {
  const elements = new Map();
  const element = (id) => {
    if (!elements.has(id)) elements.set(id, {
      hidden: false, classList: { remove() {} }, replaceChildren() {}, setAttribute() {},
      querySelector: () => null, querySelectorAll: () => [],
    });
    return elements.get(id);
  };
  let now = midnight;
  class Clock extends Date {
    static now() { return now; }
  }
  const navigator = { onLine: true };
  const document = { visibilityState: 'visible', getElementById: element };
  const localStorage = new Map();
  let expiry;
  const context = vm.createContext({
    URLSearchParams, Date: Clock, navigator, radarForecast, tokyo: { ...tokyo },
    window, location: { hostname: '', hash: '' }, document,
    localStorage: { getItem: (key) => localStorage.get(key), setItem: (key, value) => localStorage.set(key, value) },
    setTimeout: (callback, ms) => { expiry = { callback, ms }; return 1; },
    clearTimeout: () => { expiry = null; },
  });
  // 起動だけを省き、製品の関数をそのまま実行する。
  assert.match(app, /\nboot\(\);\s*$/);
  vm.runInContext(app.replace(/\nboot\(\);\s*$/, ''), context, { filename: 'app.js' });
  return { context, element, navigator, document, localStorage, getExpiry: () => expiry,
    setNow: (time) => { now = time; }, run: (code) => vm.runInContext(code, context) };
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
    hourly: series(hour, 20),
    daily: { time: ['2026-12-04', '2026-12-05'], precipitation_probability_max: [50, 20] },
  };
}

test('降水ナウキャストの画素色分類は8色＋透明2種のみ完全一致し、近い色や半透明は不明にする', () => {
  const expected = [
    [[0, 0, 0, 0], 0, '降水なし'],
    [[255, 255, 255, 0], 0, '降水なし'],
    [[242, 242, 255, 255], 1, '0〜1mm/h未満'],
    [[160, 210, 255, 255], 2, '1〜5mm/h'],
    [[33, 140, 255, 255], 3, '5〜10mm/h'],
    [[0, 65, 255, 255], 4, '10〜20mm/h'],
    [[250, 245, 0, 255], 5, '20〜30mm/h'],
    [[255, 153, 0, 255], 6, '30〜50mm/h'],
    [[255, 40, 0, 255], 7, '50〜80mm/h'],
    [[180, 0, 104, 255], 8, '80mm/h以上'],
  ];
  for (const [[r, g, b, a], level, label] of expected) {
    const actual = radarForecast.classifyNowcastPixel(r, g, b, a);
    assert.ok(actual, `${r},${g},${b},${a}`);
    assert.equal(actual.level, level);
    assert.equal(actual.label, label);
  }
  assert.equal(radarForecast.classifyNowcastPixel(12, 34, 56, 0).level, 0);
  for (const bad of [
    [160, 210, 254, 255], // #a0d2ff に近いが1だけ違う
    [160, 210, 255, 128], // 半透明
    [255, 255, 255, 255], // 不透明の白
    [0, 0, 0, 255],       // 不透明の黒
    [242, 242, 255, 254], // alpha 254
    [160.5, 210, 255, 255],
    [-1, 0, 0, 255],
    [0, 0, 256, 255],
    [NaN, 0, 0, 255],
  ]) assert.equal(radarForecast.classifyNowcastPixel(...bad), null, bad.join(','));
});

test('緯度経度からズーム10のタイル座標と256px内の画素座標を計算する', () => {
  // 別計算（asinh(tan(latRad)) を使用）で照合する。
  const independent = (lat, lon) => {
    const n = 1024;
    const rad = (lat * Math.PI) / 180;
    const xf = ((lon + 180) / 360) * n;
    const yf = ((1 - Math.asinh(Math.tan(rad)) / Math.PI) / 2) * n;
    const x = Math.min(n - 1, Math.max(0, Math.floor(xf)));
    const y = Math.min(n - 1, Math.max(0, Math.floor(yf)));
    const px = Math.min(255, Math.max(0, Math.floor((xf - x) * 256)));
    const py = Math.min(255, Math.max(0, Math.floor((yf - y) * 256)));
    return { z: 10, x, y, px, py };
  };
  const points = [
    [tokyo.lat, tokyo.lon, 909, 403], // 東京駅
    [43.068661, 141.350755, 914, 376], // 札幌駅
    [26.2124, 127.6809, 875, 434], // 那覇
    [0, 0, 512, 512], // 赤道・本初子午線
    [0, -180, 0, 512],
    [0, 180, 1023, 512],
  ];
  for (const [lat, lon, x, y] of points) {
    const actual = radarForecast.latLonToNowcastTile(lat, lon);
    assert.deepEqual(actual, independent(lat, lon));
    assert.equal(actual.x, x);
    assert.equal(actual.y, y);
    assert.ok(actual.px >= 0 && actual.px <= 255);
    assert.ok(actual.py >= 0 && actual.py <= 255);
  }
  assert.equal(radarForecast.latLonToNowcastTile(90, 0), null);
  assert.equal(radarForecast.latLonToNowcastTile(35, 181), null);
  assert.equal(radarForecast.latLonToNowcastTile(NaN, 139), null);
});

test('ナウキャスト見通しの判定（start/stop/none/continues・境界・不明・古さ・60分上限）', () => {
  const baseMs = Date.parse('2026-12-04T01:15:00Z'); // JST 10:15
  const base = stamp(baseMs);
  const frameAt = (offsetMin, b = base) => ({ basetime: b, validtime: stamp(baseMs + offsetMin * minute), elements: ['hrpns'] });
  const level = (i) => radarForecast.NOWCAST_LEVELS[i];

  // N1最新＋N2全12コマを選択し、60分超のN2は除外する。
  const n1 = [frameAt(-10, stamp(baseMs - 10 * minute)), frameAt(-5, stamp(baseMs - 5 * minute)), frameAt(0)];
  const n2 = [...Array.from({ length: 12 }, (_, i) => frameAt((i + 1) * 5)), frameAt(65)];
  const selected = radarForecast.selectNowcastPointFrames(n1, n2);
  assert.equal(selected.length, 13);
  assert.equal(selected[0].validtime, stamp(baseMs));
  assert.equal(selected.at(-1).validtime, stamp(baseMs + 60 * minute));

  // start: 10:15時点、10:35（20分後）に1〜5mm/h
  const startLevels = selected.map((_, i) => (i === 4 ? level(2) : level(0)));
  const start = radarForecast.evaluateNowcastOutlook(selected, startLevels, baseMs);
  assert.equal(start.kind, 'start');
  assert.equal(radarForecast.formatNowcastMessage(start), '10:35（約20分後）に雨や雪が降り出す見込み');

  // stop: 現在1〜5mm/h、10:35（20分後）に0〜1mm/h未満（しきい値1mm/h未満）
  const stopLevels = selected.map((_, i) => (i < 4 ? level(2) : level(1)));
  const stop = radarForecast.evaluateNowcastOutlook(selected, stopLevels, baseMs);
  assert.equal(stop.kind, 'stop');
  assert.equal(radarForecast.formatNowcastMessage(stop), '10:35（約20分後）に1mm/h未満になる見込み');

  // 0〜1mm/h未満は雨に数えない（none）
  const drizzleLevels = selected.map(() => level(1));
  const none = radarForecast.evaluateNowcastOutlook(selected, drizzleLevels, baseMs);
  assert.equal(none.kind, 'none');
  assert.equal(radarForecast.formatNowcastMessage(none), '11:15まで、1mm/h以上の予測はありません');

  // continues: 全コマ1mm/h以上
  const wetLevels = selected.map(() => level(3));
  const continues = radarForecast.evaluateNowcastOutlook(selected, wetLevels, baseMs);
  assert.equal(continues.kind, 'continues');
  assert.equal(radarForecast.formatNowcastMessage(continues), '11:15まで、1mm/h以上の雨や雪が続く予測です');

  // 1mm/h区分の境目（level 1→2 で start、level 2→1 で stop）
  const edgeStart = radarForecast.evaluateNowcastOutlook(selected, selected.map((_, i) => (i === 1 ? level(2) : level(1))), baseMs);
  assert.equal(edgeStart.kind, 'start');
  assert.equal(edgeStart.minutesAfter, 5);
  const edgeStop = radarForecast.evaluateNowcastOutlook(selected, selected.map((_, i) => (i === 0 ? level(2) : level(1))), baseMs);
  assert.equal(edgeStop.kind, 'stop');
  assert.equal(edgeStop.minutesAfter, 5);

  // 1コマでも不明なら unknown
  const withNull = [...startLevels];
  withNull[7] = null;
  const unknown = radarForecast.evaluateNowcastOutlook(selected, withNull, baseMs);
  assert.equal(unknown.kind, 'unknown');
  assert.equal(radarForecast.formatNowcastMessage(unknown), '雨雲の予測を取得できませんでした');

  // basetime 20分ちょうどは有効、20分+1msは unknown
  assert.equal(radarForecast.evaluateNowcastOutlook(selected, drizzleLevels, baseMs + 20 * minute).kind, 'none');
  assert.equal(radarForecast.evaluateNowcastOutlook(selected, drizzleLevels, baseMs + 20 * minute + 1).kind, 'unknown');

  // validtime <= 今 の選び方（時計が10:19:50に進むと 10:15 が現在、10:20 は最低1分後）
  const tick = radarForecast.evaluateNowcastOutlook(selected, startLevels, baseMs + 4 * minute + 50000);
  assert.equal(tick.current.frame.validtime, stamp(baseMs));
  assert.equal(tick.minutesAfter, 15);
  const minOne = radarForecast.evaluateNowcastOutlook(selected, selected.map((_, i) => (i === 1 ? level(2) : level(0))), baseMs + 4 * minute + 50000);
  assert.equal(minOne.minutesAfter, 1);

  // 現在コマ無し・この先コマ無し → unknown
  assert.equal(radarForecast.evaluateNowcastOutlook(selected, drizzleLevels, baseMs - 1).kind, 'unknown');
  assert.equal(radarForecast.evaluateNowcastOutlook([selected[0]], [level(0)], baseMs).kind, 'unknown');

  // 60分より先を言わない（65分先に雨があっても none、最終時刻は 11:15）
  const extendedFrames = [...selected, frameAt(65)];
  const extendedLevels = [...drizzleLevels, level(4)];
  const capped = radarForecast.evaluateNowcastOutlook(extendedFrames, extendedLevels, baseMs);
  assert.equal(capped.kind, 'none');
  assert.equal(radarForecast.formatNowcastMessage(capped), '11:15まで、1mm/h以上の予測はありません');

  // 対象外メッセージ
  assert.equal(radarForecast.formatNowcastMessage({ kind: 'outside' }), 'この地点は降水ナウキャストの対象外です（国外など）');
});

test('降水ナウキャスト取得は国外を対象外とし、あいまいな国内区域は取得し、切替と時計更新に追従する', async () => {
  const baseMs = Date.parse('2026-12-04T01:15:00Z'); // JST 10:15
  const { context, element, setNow, run } = loadApp();
  setNow(baseMs);
  context.foreign = { id: 'paris', name: 'Paris', lat: 48.8566, lon: 2.3522 };
  context.ambiguous = { id: 'split', name: '試験市', lat: 35.6895, lon: 139.6917 };
  const frameAt = (offsetMin) => ({ basetime: stamp(baseMs), validtime: stamp(baseMs + offsetMin * minute), elements: ['hrpns'] });
  const n1 = [frameAt(0)];
  const n2 = Array.from({ length: 12 }, (_, i) => frameAt((i + 1) * 5));
  context.n1 = n1;
  context.n2 = n2;

  run(`
    let tileCalls = 0;
    const waiting = new Map();
    resolveJma = async (p) => p === foreign ? false : p === ambiguous ? { ambiguous: true } : { code: '1310400', office: '130000' };
    getJSON = async (url) => url.includes('targetTimes_N1') ? n1 : url.includes('targetTimes_N2') ? n2 : [];
    readNowcastTilePixel = (url) => {
      tileCalls++;
      return new Promise((resolve) => waiting.set(url + '#' + tileCalls, resolve));
    };
  `);

  // 国外はタイルを取らず対象外表示・詳細一覧非表示
  run('state.places = [foreign, tokyo, ambiguous]; state.currentId = foreign.id;');
  await run('refreshNowcastPoint(foreign, true)');
  assert.equal(run('tileCalls'), 0);
  assert.equal(element('rainSoon').textContent, 'この地点は降水ナウキャストの対象外です（国外など）');
  assert.equal(element('nowcastDetail').hidden, true);
  assert.equal(element('rainSoonMeta').hidden, true);

  // { ambiguous: true } は国内なのでタイル取得に進む
  run('state.currentId = ambiguous.id; resetNowcastPoint(ambiguous);');
  const ambPromise = run('refreshNowcastPoint(ambiguous, true)');
  for (let i = 0; i < 6; i++) await Promise.resolve();
  assert.ok(run('tileCalls') > 0);
  // 地点を素早く東京駅へ切り替え、前の地点の結果を後から返しても上書きされない
  run('state.currentId = tokyo.id; resetNowcastPoint(tokyo);');
  const tokyoPromise = run('refreshNowcastPoint(tokyo, true)');
  for (let i = 0; i < 6; i++) await Promise.resolve();
  run(`
    for (const [key, resolve] of waiting) {
      if (Number(key.split('#')[1]) <= 13) resolve(radarForecast.NOWCAST_LEVELS[4]);
    }
  `);
  await ambPromise;
  assert.equal(element('rainSoon').textContent, '雨雲の予測を読み込み中…');
  run(`
    for (const [key, resolve] of waiting) {
      const idx = Number(key.split('#')[1]) - 14;
      resolve(idx === 4 ? radarForecast.NOWCAST_LEVELS[2] : radarForecast.NOWCAST_LEVELS[0]);
    }
  `);
  await tokyoPromise;
  assert.equal(element('rainSoon').textContent, '10:35（約20分後）に雨や雪が降り出す見込み');
  assert.match(element('rainSoonMeta').innerHTML, /https:\/\/www\.jma\.go\.jp\/bosai\/nowc\//);
  assert.match(element('rainSoonMeta').innerHTML, /10:15発表/);
  assert.equal(element('nowcastDetail').hidden, false);
  assert.match(element('nowcastList').innerHTML, /10:15.*現在.*降水なし/);
  assert.match(element('nowcastList').innerHTML, /10:35.*1〜5mm\/h/);

  // 時計を進めて updateForecastClock() → 再取得せずに保存済みコマから選び直す
  const callsBefore = run('tileCalls');
  setNow(baseMs + 10 * minute); // 10:25
  run('updateForecastClock()');
  assert.equal(run('tileCalls'), callsBefore);
  assert.equal(element('rainSoon').textContent, '10:35（約10分後）に雨や雪が降り出す見込み');

  // 古いキャッシュに minutely_15 が残っていても renderForecast() は壊れない
  const old = forecastFixture();
  Object.assign(old.current, { apparent_temperature: 10, relative_humidity_2m: 50, wind_speed_10m: 2, wind_direction_10m: 0, is_day: 1, weather_code: 1, temperature_2m: 12 });
  Object.assign(old.hourly, {
    temperature_2m: old.hourly.time.map(() => 12), weather_code: old.hourly.time.map(() => 1),
    is_day: old.hourly.time.map(() => 1), wind_speed_10m: old.hourly.time.map(() => 2),
    wind_direction_10m: old.hourly.time.map(() => 0), relative_humidity_2m: old.hourly.time.map(() => 50),
    pressure_msl: old.hourly.time.map(() => 1013),
  });
  Object.assign(old.daily, {
    temperature_2m_max: [15, 16], temperature_2m_min: [5, 6],
    precipitation_sum: [0, 0], uv_index_max: [3, 3],
    sunrise: ['2026-12-04T06:30', '2026-12-05T06:31'], sunset: ['2026-12-04T16:30', '2026-12-05T16:30'],
    wind_speed_10m_max: [4, 4], weather_code: [1, 1],
  });
  old.minutely_15 = { time: ['2026-12-04T10:00'], rain: [1], showers: [0], snowfall: [0] };
  context.old = old;
  context.document.querySelector = () => ({ classList: { toggle() {} } });
  element('tomorrowCard').dataset = {};
  run('state.forecast = old; renderForecast();');
  assert.equal(element('rainSoon').textContent, '10:35（約10分後）に雨や雪が降り出す見込み');
});

test('1時間の積算は終端から1時間戻す。翌日0時の積算は前日分', () => {
  const { context, run } = loadApp();
  const f = context.f = forecastFixture();
  f.hourly.showers[1] = 0.6;
  f.hourly.precipitation_probability[13] = 90;
  f.hourly.precipitation_probability[14] = 100;
  f.hourly.showers[13] = 1;
  f.hourly.showers[14] = 2;
  assert.equal(run("new Date(hourlyIntervalStart('2026-12-05T00:00')).toISOString()"), '2026-12-04T23:00:00.000Z');
  assert.equal(run("todayPrecipitation(f, 0, '2026-12-04T23:30').rain"), 1);
  assert.equal(run("todayPrecipitation(f, 1, '2026-12-05T00:00').rain"), 2);
  assert.equal(run('precipitationTypes({ precipitation: 1, weather_code: 3 }).rain'), null);
  assert.equal(run('precipitationTypes({ precipitation: 1, weather_code: 73 }).rain'), 0);
  const snowForecast = context.snowForecast = forecastFixture();
  snowForecast.hourly.snowfall[2] = 1.5;
  snowForecast.hourly.precipitation[2] = 1;
  snowForecast.hourly.precipitation_probability[2] = 90;
  const daily = run(`todayPrecipitation(snowForecast, 0, '${reference}')`);
  assert.equal(daily.remaining, 90);
  assert.equal(daily.rain, 0);
  assert.equal(daily.snow, 1.5);
  assert.match(run(`umbrellaGuide(todayPrecipitation(snowForecast, 0, '${reference}')).join(' ')`), /雪に備えて/);
  assert.doesNotMatch(run(`umbrellaGuide(todayPrecipitation(snowForecast, 0, '${reference}')).join(' ')`), /雨|傘|☂/);
  assert.equal(run('precipitationWeatherCode({weather_code: 61, rain: 0, showers: 0, snowfall: 0.4})'), 73);
});

test('今日と共有の降水確率は、翌日0時の積算を含む同じ時間別予報で集計する', () => {
  const { context, run } = loadApp();
  const day = '2026-12-06';
  const start = Date.parse(`${day}T00:00Z`);
  const probability = Array(26).fill(10);
  probability[0] = 57; // 前日の23時台。日別API値の見本。
  probability[6] = 55;
  probability[24] = 76; // 当日の23時台。時刻表記は翌日0時。
  probability[25] = 98; // 翌日の0時台。
  context.f = {
    daily: { time: [day, '2026-12-07'], precipitation_probability_max: [57, 98] },
    hourly: { time: probability.map((_, i) => local(start + i * hour)), precipitation_probability: probability },
  };
  assert.equal(run("todayPopText(todayPrecipitation(f, 0, '2026-12-06T07:45'))"), '降水確率 これから 76% ／ 1日 76%');
  assert.equal(run("todayPrecipitation(f, 1, '2026-12-07T00:01').remaining"), 98);
  probability[6] = 87;
  assert.equal(run("todayPrecipitation(f, 0, '2026-12-06T23:59').allDay"), 87);
  probability[6] = null;
  assert.equal(run("todayPrecipitation(f, 0, '2026-12-06T23:59').allDay"), 76);
  probability[24] = null;
  assert.equal(run("todayPopText(todayPrecipitation(f, 0, '2026-12-06T23:59'))"), '降水確率 これから — ／ 1日 57%');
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
  const defaults = [], places = [];
  const { context, element, localStorage, run } = loadApp({ SorayomiAndroid: {
    setDefaultPlace(payload) { defaults.push(JSON.parse(payload)); return true; },
    setPlaces(payload) { places.push(JSON.parse(payload)); return true; },
  } });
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
    state.cacheById[tokyo.id] = { key: locationKey(tokyo), warnings: { area: tokyo.jma } };
    savePlaces();
    getJSON = async () => { throw new Error('通信失敗'); };
  `);
  await run("refreshSources(tokyo, ['warnings'], true)");
  assert.equal(defaults.at(-1).code, '1310101');
  assert.equal(JSON.parse(localStorage.get('sorayomi:places'))[0].jma.code, '1310101');
  run(`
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
  const [saved] = JSON.parse(localStorage.get('sorayomi:places'));
  assert.equal(saved.jma, undefined);
  assert.equal(saved.jmaFor, undefined);
  assert.equal(defaults.at(-1).code, undefined);
  assert.equal(places.at(-1)[0].code, undefined);
  assert.equal(JSON.parse(localStorage.get('sorayomi:cacheById'))[tokyo.id].warnings, undefined);
  assert.equal(run('verifiedJmaAreas.get(tokyo).area.class10'), '130010');
});

test('府県予報と降水確率は十勝・奄美を選び、週間信頼度は確認できた広域を使う', async () => {
  const { context, run, element } = loadApp();
  const make = (short, weekly) => [
    {
      reportDatetime: '2026-12-05T05:00:00+09:00',
      timeSeries: [
        { timeDefines: ['2026-12-05T05:00:00+09:00'], areas: short.map(([code, name, text]) => ({ area: { code, name }, weathers: [text] })) },
        { timeDefines: ['2026-12-05T06:00:00+09:00'], areas: short.map(([code, name, , pop]) => ({ area: { code, name }, pops: [pop] })) },
      ],
    },
    { timeSeries: [{ timeDefines: ['2026-12-07T00:00:00+09:00'],
      areas: weekly.map(([code, name, grade]) => ({ area: { code, name }, reliabilities: [grade] })) }] },
  ];
  context.jmaFiles = {
    '014100': make([['014020', '釧路地方', '晴れ', '0'], ['014010', '根室地方', '雨', '70'], ['014030', '十勝地方', '雪', '60']],
      [['014000', '釧路・根室・十勝地方', 'B']]),
    '460100': make([['460010', '薩摩地方', '雨', '70'], ['460020', '大隅地方', '曇り', '30'],
      ['460030', '種子島・屋久島地方', '雨', '80'], ['460040', '奄美地方', '晴れ', '0']],
    [['460100', '鹿児島県（奄美地方除く）', 'C'], ['460040', '奄美地方', 'A']]),
  };
  const requests = [];
  context.fetchFixture = async (url) => {
    requests.push(url);
    if (url.includes('/warning/data/r8/')) return [];
    if (url.includes('/overview_forecast/')) return { text: '見本の概況。' };
    return context.jmaFiles[url.match(/(\d+)\.json$/)[1]];
  };
  run('getJSON = fetchFixture');
  for (const [office, file, name, text, pop, grade] of [
    ['014030', '014100', '十勝地方', '雪', 60, 'B'],
    ['460040', '460100', '奄美地方', '晴れ', 0, 'A'],
  ]) {
    context.area = { office, class10: office };
    requests.length = 0;
    const forecast = await run('fetchJmaForecast(area)');
    assert.deepEqual(requests.map((url) => url.split('/').slice(-2).join('/')),
      [`forecast/${file}.json`, `overview_forecast/${file}.json`]);
    assert.equal(forecast.name, name);
    assert.equal(forecast.days[0].text, text);
    assert.equal(forecast.days[0].slots[0].value, pop);
    assert.equal(forecast.reliabilities['2026-12-07'], grade);
    assert.equal(forecast.office, office);
    await run('fetchWarnings(area)');
    assert.match(requests.at(-1), new RegExp(`/r8/${office}\\.json$`));
  }
  context.mismatch = make([['460010', '薩摩地方', '雨', '70'], ['460020', '大隅地方', '曇り', '30']],
    [['460100', '鹿児島県（奄美地方除く）', 'C'], ['460030', '別区域', 'A']]);
  const unmatched = run('const result = formatJmaForecast(mismatch, { text: "見本の概況。" }, area); renderJmaForecast(result); result;');
  assert.equal(unmatched.days.length, 0);
  assert.equal(Object.keys(unmatched.reliabilities).length, 0);
  assert.match(element('jmaForecast').innerHTML, /気象庁で見る/);
  assert.match(element('jmaForecast').innerHTML, /area_code=460040/);
  assert.doesNotMatch(element('jmaForecast').innerHTML, /薩摩|大隅|見本の概況/);
});

test('アメダス採用は距離・標高・鮮度・品質の境界を守る', () => {
  const { context, run } = loadApp();
  const time = '2026-12-04T23:20:00+09:00';
  const station = { name: '東京', distance: 10000, alt: 0, values: { temp: [0, 0] } };
  context.observation = { time, stations: [station] };
  context.now = midnight;
  const select = () => run('selectAmedasTemperature(observation, 75, now)');
  assert.equal(select().temperature, 0);
  station.distance = 10000.01;
  assert.equal(select(), null);
  station.distance = 10000;
  station.alt = -0.01;
  assert.equal(select(), null);
  station.alt = null;
  assert.equal(select(), null);
  station.alt = 0;
  assert.equal(run('selectAmedasTemperature(observation, null, now)'), null);
  context.now += 1;
  assert.equal(select(), null);
  context.now = Date.parse(time) - 1;
  assert.equal(select(), null);
  context.now += 1;
  assert.equal(select().temperature, 0);
  for (const bad of [undefined, [null, 0], [0, 1], [0]]) {
    station.values.temp = bad;
    assert.equal(select(), null);
  }
  assert.equal(run(`nearestAmedas({
    '44132': { lat: [35, 41.5], lon: [139, 45], alt: 25, kjName: '東京' }
  }, { '44132': { temp: [5, 0] } }, tokyo)[0].alt`), 25);
});

test('実況は非同期の地点切替、キャッシュ、失効、共有に追従する', async () => {
  const { context, element, getExpiry, run, setNow } = loadApp();
  const f = context.f = forecastFixture();
  f.elevation = 20;
  f.current.temperature_2m = 10;
  Object.assign(f.daily, { weather_code: [0, 0], temperature_2m_max: [13, 13], temperature_2m_min: [5, 5] });
  context.second = { id: 'shinjuku', name: '新宿区', lat: 35.6895, lon: 139.6917 };
  setNow(midnight + 20 * minute);
  run(`
    state.places = [tokyo, second]; state.currentId = tokyo.id;
    for (const p of state.places) state.cacheById[p.id] = { key: locationKey(p), forecast: f };
    renderForecast = renderCurrentTemperature;
    renderHeader = () => {};
    let shared;
    shareOrCopy = async ({ text }) => { shared = text; return 'shared'; };
    let waiting = new Map();
    fetchAmedas = (p) => new Promise((resolve) => waiting.set(p, (name) => resolve({
      time: '2026-12-05T00:20:00+09:00', lat: p.lat, lon: p.lon,
      stations: [{ name, distance: 4200, alt: 25, values: { temp: [7.2, 0] } }],
    })));
    applyPlaceCache(tokyo);
  `);
  assert.equal(element('nowTemp').textContent, '10°');
  const first = run("refreshSources(tokyo, ['amedas'], true)");
  run('state.currentId = second.id; applyPlaceCache(second);');
  const next = run("refreshSources(second, ['amedas'], true)");
  run("waiting.get(tokyo)('観測点A')");
  await first;
  assert.equal(element('nowTempObservation').hidden, true);
  run("waiting.get(second)('東京')");
  await next;
  assert.equal(element('nowTemp').textContent, '7°');
  assert.equal(element('nowTempObservation').textContent, '実測 0:20 東京（4.2km）');
  await run('shareTodayWeather()');
  assert.match(run('shared'), /今の気温 7℃/);
  run('state.currentId = tokyo.id; applyPlaceCache(tokyo);');
  assert.equal(element('nowTempObservation').hidden, true);
  run('state.currentId = second.id; applyPlaceCache(second);');
  assert.equal(element('nowTempObservation').hidden, false);
  const expiry = getExpiry();
  assert.equal(expiry.ms, 40 * minute + 1);
  setNow(midnight + 20 * minute + expiry.ms);
  expiry.callback();
  assert.equal(element('nowTemp').textContent, '10°');
  assert.equal(element('nowTempObservation').hidden, true);
  await run('shareTodayWeather()');
  assert.match(run('shared'), /今の気温 10℃/);
});

test('表示中の予報は鮮度と日付で更新し、通信失敗後の再試行を抑える', async () => {
  const { context, run, setNow, document, element } = loadApp();
  context.f = forecastFixture();
  setNow(midnight - 1);
  run(`
    state.places = [tokyo]; state.forecast = f;
    state.fetchedAt = state.jmaFetchedAt = Date.now();
    for (const source of WEATHER_SOURCES) if (!['forecast', 'jmaForecast'].includes(source)) sourceAttempts[source] = Date.now();
    let calls = [];
    refreshSources = async (place, sources) => {
      calls.push(sources.join(','));
      sources.forEach((source) => { sourceAttempts[source] = Date.now(); });
    };
    state.jmaForecast = { office: '130000', name: '東京地方', issuedAt: '2026-12-04T17:00:00+09:00',
      days: [{ date: '2026-12-04', text: '晴れ', slots: [] }, { date: '2026-12-05', text: '曇り', slots: [] },
        { date: '2026-12-06', text: '雨', slots: [] }] };
    renderJmaForecast(state.jmaForecast);
    renderForecast = () => {};
  `);
  assert.match(element('jmaForecast').innerHTML, /12月4日/);
  assert.doesNotMatch(element('jmaForecast').innerHTML, /12月6日/);
  await run('refreshVisibleWeather()');
  assert.equal(run('calls.length'), 0);
  setNow(midnight);
  run('updateForecastClock()');
  assert.doesNotMatch(element('jmaForecast').innerHTML, /12月4日/);
  assert.match(element('jmaForecast').innerHTML, /12月6日/);
  document.visibilityState = 'hidden';
  await run('refreshVisibleWeather()');
  assert.equal(run('calls.length'), 0);
  document.visibilityState = 'visible';
  await run('refreshVisibleWeather()');
  assert.equal(run('calls[0]'), 'forecast,jmaForecast');
  setNow(midnight + minute);
  await run('refreshVisibleWeather()');
  assert.equal(run('calls.length'), 1);
  setNow(midnight + 10 * minute);
  await run('refreshVisibleWeather()');
  assert.equal(run('calls[1]'), 'forecast,jmaForecast,warnings,amedas');
  run('state.fetchedAt = state.jmaFetchedAt = Date.now()');
  setNow(midnight + 39 * minute);
  await run('refreshVisibleWeather()');
  assert.equal(run('calls[2]'), 'warnings,amedas,pm25,typhoons');
  setNow(midnight + 40 * minute);
  await run('refreshVisibleWeather()');
  assert.equal(run('calls[3]'), 'forecast,jmaForecast');
});

test('対象時間の欠測・重複で降水が少ないと断定せず、判明した雨は傘の目安に表示する', () => {
  const { context, run } = loadApp();
  const f = context.f = forecastFixture();
  const umbrella = () => run(`umbrellaGuide(todayPrecipitation(f, 0, '${reference}')).join(' ')`);
  assert.match(umbrella(), /不要/);
  f.hourly.rain[2] = null;
  assert.doesNotMatch(umbrella(), /不要/);
  f.hourly.rain[2] = 0;
  f.hourly.time[3] = f.hourly.time[4];
  assert.doesNotMatch(umbrella(), /不要/);
  f.hourly.showers[1] = 0.7;
  assert.match(umbrella(), /折りたたみ/);
  assert.equal(run('windDir(null)'), '—');
  assert.equal(run('windDir(0)'), '北');
});

test('現在線・時刻目盛り・気温点が同じX座標を使う', () => {
  const { element, run } = loadApp();
  const attributes = {};
  const chart = element('hourChartScroll');
  chart.querySelector = () => ({
    dataset: { start: Date.parse('2026-12-05T00:00:00Z'), width: 114 },
    toggleAttribute() {}, setAttribute(name, value) { attributes[name] = value; },
  });
  run(`renderHourChart({
    time: ['2026-12-05T00:00', '2026-12-05T01:00'], temperature_2m: [5, 6], precipitation: [0, null],
    weather_code: [0, 0], is_day: [0, 0], precipitation_probability: [0, 0]
  }, 0); updateHourChartNow({ utc_offset_seconds: 32400 });`);
  assert.match(chart.innerHTML, /text x="28\.5" y="36"/);
  assert.match(chart.innerHTML, /circle cx="28\.5"/);
  assert.match(chart.innerHTML, /降水量 0\.0mm/);
  assert.match(chart.innerHTML, /降水量 データなし/);
  assert.equal(attributes.x1, 28.5);
  assert.equal(attributes.x2, 28.5);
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
    URL, Response, setTimeout, clearTimeout, caches: { open: async () => cache },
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

test('版の表記と、オフライン用に保存するファイルがそろっている', () => {
  const read = (file) => fs.readFileSync(path.join(__dirname, '..', file), 'utf8');
  const version = app.match(/const VERSION = '([\d.]+)'/)[1];
  assert.match(read('sw.js'), new RegExp(`'sorayomi-v${version}'`));
  assert.match(read('index.html'), new RegExp(`v${version}</span>`));
  assert.match(read('README.md'), new RegExp(`^# そらよみ v${version} `));
  assert.equal(JSON.parse(read('manifest.webmanifest')).version, version);
  assert.match(read('android/app/build.gradle.kts'), new RegExp(`versionName = "${version}"`));
  const shell = [...read('sw.js').match(/const SHELL = \[([\s\S]*?)\];/)[1].matchAll(/'\.\/([^']*)'/g)].map((m) => m[1]);
  for (const file of shell.filter(Boolean)) assert.ok(fs.existsSync(path.join(__dirname, '..', file)), file);
  for (const [, file] of read('index.html').matchAll(/(?:src|href)="((?!https?:)[^"#]+)"/g)) assert.ok(shell.includes(file), file);
});

test('3時間ごとの見通しは枠の間の雨を拾い、積算の境目を守る', () => {
  const { context, run } = loadApp();
  const f = context.f = forecastFixture();
  const h = f.hourly;
  Object.assign(h, { temperature_2m: h.time.map(() => 5), weather_code: h.time.map(() => 1), is_day: h.time.map(() => 1) });
  h.precipitation[3] = h.rain[3] = 1; h.weather_code[3] = 61; h.precipitation_probability[3] = 80;
  const slots = run('nextHourSlots(f, 0, 3)');
  assert.equal(slots.length, 3);
  assert.equal(slots[0].weather.label, '小雨');
  assert.equal(slots[0].probability, 80);
  assert.equal(slots[1].weather.label, '晴れ'); // 枠の開始と同時にやむ雨
  assert.equal(slots[1].probability, 0);
  assert.equal(slots[2].weather.label, '晴れ');
  assert.equal(run('nextHourSlots(f, -1)').length, 0);
});

test('凍結・強風・気圧の目安は境界を守り、データがなければ出さない', () => {
  const { context, run } = loadApp();
  const f = context.f = forecastFixture();
  run(`drawnForecastTime = '${reference}'`);
  const h = f.hourly;
  h.temperature_2m = h.time.map(() => 4);
  assert.equal(run('freezeGuide(f)'), null);
  assert.equal(run('gustGuide(f)'), null);
  assert.equal(run('pressureGuide(f)'), null);
  for (const [low, label] of [[3, '霜に注意'], [0, '路面に注意'], [-4, '水道・路面に注意']]) {
    h.temperature_2m[17] = low;
    assert.equal(run('freezeGuide(f)[2]'), label);
  }
  assert.match(run('freezeGuide(f)[3]'), /-4℃（明日4時ごろ）/);
  h.wind_gusts_10m = h.time.map(() => 14.9);
  assert.equal(run('gustGuide(f)'), null);
  h.wind_gusts_10m[2] = 20;
  assert.match(run('gustGuide(f).join()'), /飛ばされる物に注意,最大瞬間 20m\/s（13時ごろ）/);
  h.pressure_msl = h.time.map((_, i) => 1015 - Math.min(i, 12) * 0.5);
  assert.equal(run('pressureGuide(f)[2]'), '変化は小さめ');
  h.pressure_msl = h.time.map((_, i) => 1015 - Math.min(i, 6) * 1.5);
  assert.match(run('pressureGuide(f).join()'), /大きく下がる,11時 1015 → 17時 1006hPa/);
});

test('近所への移動では前回の予報を引き継ぎ、警報は引き継がない', () => {
  const { context, run } = loadApp();
  context.geo = { id: 'geo', name: '現在地', label: '', geo: true, lat: 35.6812, lon: 139.7671 };
  const reset = "state.places = [geo]; state.cacheById = { geo: { key: locationKey(geo), at: 5, forecast: { a: 1 }, warnings: {}, jmaAt: 5 } };";
  run(reset);
  assert.equal(run('setGeoCoordinates(geo, { lat: 35.690, lon: 139.7671 })'), true);
  assert.equal(run('JSON.stringify(state.cacheById.geo)'), '{"key":"35.690,139.767","at":5,"forecast":{"a":1}}');
  run(reset + 'setGeoCoordinates(geo, { lat: 35.8, lon: 139.7671 })');
  assert.notEqual(run('state.cacheById.geo.key'), run('locationKey(geo)'));
});

test('通信は一時的な失敗だけ一度取り直す', async () => {
  const { context, run } = loadApp();
  context.setTimeout = (callback, ms) => { if (ms === 700) callback(); return 1; };
  context.AbortController = AbortController;
  context.TypeError = TypeError;
  let calls = 0, replies;
  context.fetch = async () => { const reply = replies[calls++]; if (reply instanceof Error) throw reply; return reply; };
  const attempt = async (...list) => { calls = 0; replies = list; try { return await run("getJSON('x')"); } catch (e) { return e.message; } };
  const ok = { ok: true, json: async () => 'ok' }, status = (code) => ({ ok: false, status: code });
  assert.equal(await attempt(status(503), ok), 'ok');
  assert.equal(await attempt(status(404), ok), 'HTTP 404');
  assert.equal(calls, 1);
  assert.equal(await attempt(status(429), ok), 'HTTP 429');
  assert.equal(calls, 1);
  assert.equal(await attempt(status(502), status(502)), 'HTTP 502');
  assert.equal(calls, 2);
});

test('地点名とラベルが同じ語なら重複させず、7日間タブに説明・単位・最高最低ラベルを出す', () => {
  const { context, element, run } = loadApp();
  assert.equal(run("displayPlace({ name: '自宅', label: '自宅' })"), '🏠 自宅');
  assert.equal(run("displayPlace({ name: '自宅 ', label: ' 自宅' })"), '🏠 自宅');
  assert.equal(run("displayPlace({ name: '別荘', label: '別荘' })"), '📌 別荘');
  assert.equal(run("displayPlace({ name: '東京駅', label: '職場' })"), '🏢 職場（東京駅）');
  assert.equal(run("displayPlace({ name: '東京駅', label: '' })"), '東京駅');
  assert.equal(run("displayPlace({ name: '現在地', label: '', geo: true })"), '📍 現在地');

  const d1 = '2026-12-08', d2 = '2026-12-09';
  const start = Date.parse(`${d1}T00:00Z`);
  const times = Array.from({ length: 49 }, (_, i) => local(start + i * hour));
  context.daily = {
    time: [d1, d2], weather_code: [61, 1],
    temperature_2m_max: [14, 21], temperature_2m_min: [6, 11],
    precipitation_probability_max: [80, 10], precipitation_sum: [10.4, 0],
    sunrise: [`${d1}T06:38`, `${d2}T06:39`], sunset: [`${d1}T16:28`, `${d2}T16:28`],
    wind_speed_10m_max: [4.2, 3.1], uv_index_max: [2.5, 3.0],
  };
  context.hourly = {
    time: times,
    temperature_2m: Array(times.length).fill(12),
    precipitation_probability: times.map((_, i) => (i >= 1 && i <= 24 ? 77 : 10)),
    rain: Array(times.length).fill(0), showers: Array(times.length).fill(0),
    snowfall: Array(times.length).fill(0), weather_code: Array(times.length).fill(1),
    is_day: Array(times.length).fill(1),
  };
  run(`state.jmaForecast = { reliabilities: { '${d2}': 'B' } }; renderWeek(daily, hourly, 0);`);
  const html = element('weekList').innerHTML;
  assert.match(html, /<span class="w-temp"><span class="lo">6°<\/span><span class="bar" aria-hidden="true"><i style="[^"]*"><\/i><\/span><span class="hi">14°<\/span><\/span>/);
  assert.match(html, /<span class="w-pop">77%<\/span><small class="w-mm rain">10\.4mm<\/small>/);
  assert.doesNotMatch(html, /class="bar-bounds"/);
  assert.equal(element('weekGuide').hidden, false);
  assert.equal(element('weekGuide').textContent, 'バーは7日間の最低6°〜最高21°の中での位置');
  assert.equal(element('weekReliability').hidden, false);

  run('state.jmaForecast = { reliabilities: {} }; renderWeek(daily, hourly, 0);');
  assert.equal(element('weekReliability').hidden, true);
});

test('dayWeather は共通見本ファイルの全行と一致する', () => {
  const { context, run } = loadApp();
  const lines = fs.readFileSync(path.join(__dirname, 'day-weather-cases.txt'), 'utf8')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line && !line.startsWith('#'));
  assert.ok(lines.length >= 20, `見本件数が少なすぎる: ${lines.length}`);
  for (const line of lines) {
    const [codesText, main, join, sub, thunderText] = line.split('|');
    const codes = codesText.split(',').map((v) => v === '' ? null : Number(v));
    assert.equal(codes.length, 18, `18個でない行: ${line}`);
    context.codes = codes;
    const actual = run('dayWeather(codes)');
    if (main === '-') {
      assert.equal(actual, null, `まとめなし期待: ${line}`);
      continue;
    }
    assert.ok(actual, `null でない期待: ${line}`);
    assert.equal(actual.main, main, `main 不一致: ${line}`);
    assert.equal(actual.join ?? '-', join, `join 不一致: ${line}`);
    assert.equal(actual.sub ?? '-', sub, `sub 不一致: ${line}`);
    assert.equal(actual.thunder, thunderText === '1', `thunder 不一致: ${line}`);
    if (actual.thunder) assert.match(actual.speechLabel, /、雷の可能性$/);
    else assert.equal(actual.speechLabel, actual.label);
  }
  context.sampleSnow = [1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 73, 73, 73, 73, 73, 73];
  assert.equal(run('dayWeather(sampleSnow).label'), '晴れのち雪');
  context.sampleShowers = [3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 61, 3, 3, 3, 3, 3, 3, 3];
  assert.equal(run('dayWeather(sampleShowers).label'), 'くもり一時雨');
});

test('1時間ごとの降水量は雨・雪・雨雪・0・欠測を正しく書き分ける', () => {
  const { run } = loadApp();
  assert.deepEqual(
    JSON.parse(run("JSON.stringify(formatHourlyPrecip({ precipitation: 1.2, rain: 1.2, showers: 0, snowfall: 0 }))")),
    { text: '1.2mm', kind: 'rain' }
  );
  assert.deepEqual(
    JSON.parse(run("JSON.stringify(formatHourlyPrecip({ precipitation: 2, rain: 0, showers: 0, snowfall: 2 }))")),
    { text: '雪 2cm', kind: 'snow' }
  );
  assert.deepEqual(
    JSON.parse(run("JSON.stringify(formatHourlyPrecip({ precipitation: 0.4, rain: 0, showers: 0, snowfall: 0.4 }))")),
    { text: '雪 0.4cm', kind: 'snow' }
  );
  assert.deepEqual(
    JSON.parse(run("JSON.stringify(formatHourlyPrecip({ precipitation: 1.2, rain: 0.5, showers: 0, snowfall: 0.7 }))")),
    { text: '雨雪 1.2mm', kind: 'snow' }
  );
  assert.deepEqual(
    JSON.parse(run("JSON.stringify(formatHourlyPrecip({ precipitation: 1.2, rain: 0, showers: 0.4, snowfall: 0.8 }))")),
    { text: '雨雪 1.2mm', kind: 'snow' }
  );
  assert.deepEqual(
    JSON.parse(run("JSON.stringify(formatHourlyPrecip({ precipitation: 0, rain: 0, showers: 0, snowfall: 0 }))")),
    { text: '0', kind: 'zero' }
  );
  assert.deepEqual(
    JSON.parse(run("JSON.stringify(formatHourlyPrecip({ precipitation: null, rain: null, showers: null, snowfall: null }))")),
    { text: '—', kind: 'none' }
  );
});

test('量が0でも降水確率50%以上の時間は、1日の天気で快晴に数えない', () => {
  const { context, run } = loadApp();
  const time = Array.from({ length: 24 }, (_, i) => `2026-12-26T${String(i).padStart(2, '0')}:00`);
  const zero = Array(24).fill(0);
  context.h = { time, weather_code: Array(24).fill(1), rain: zero, showers: zero, snowfall: zero,
    precipitation_probability: time.map((_, i) => (i >= 15 && i <= 19 ? 50 : 49)) };
  assert.deepEqual(JSON.parse(run("JSON.stringify(dayHourlyCodes(h, '2026-12-26'))")),
    Array.from({ length: 18 }, (_, i) => (i + 6 >= 15 && i + 6 <= 19 ? 3 : 1)));
});

test('古い APK やブラウザ版では新ブリッジなしでも壊れず、ウィジェット地点設定欄を非表示にする', () => {
  const makeEnv = (win) => {
    const env = loadApp(win);
    const listeners = new Map();
    const attach = (id) => {
      const el = env.element(id);
      el.dataset = {};
      el.addEventListener = (type, fn) => listeners.set(`${id}:${type}`, fn);
      el.focus = () => {};
      el.showModal = () => { el.open = true; };
      el.close = () => { el.open = false; };
      return el;
    };
    for (const id of [
      'androidSettingsBtn', 'androidSettingsFromGeneral', 'androidSettings', 'androidSettingsClose',
      'androidWeatherForm', 'notificationSystemSettings', 'batteryOptimizationSection',
      'batteryOptimizationSettings', 'widgetUpdate', 'widgetLocationSection', 'widgetLocationMode',
      'widgetLocationStatus', 'widgetLocationActionWrap', 'widgetLocationAction',
      'umbrellaSetting', 'morningTime', 'androidWeatherPlace', 'notificationPermission',
      'batteryOptimizationStatus', 'appVersion', 'androidVersion', 'widgetUpdateStatus',
      'notify-warnings', 'notify-rain', 'notify-morning', 'notify-umbrella',
      'channel-warnings', 'channel-rain', 'channel-morning', 'channel-umbrella',
    ]) attach(id);
    env.context.document.querySelectorAll = () => [];
    return { ...env, listeners };
  };

  // ブラウザ版（SorayomiAndroid なし）
  const browser = makeEnv({});
  browser.run('syncAndroidCurrentPlace(); renderWidgetLocationSettings(); bootAndroid();');
  assert.equal(browser.element('widgetLocationSection').hidden, true);

  // 古い APK（setCurrentPlace / getWidgetLocation / setWidgetLocation が無い）
  const oldApk = makeEnv({
    SorayomiAndroid: {
      appVersion: () => '1.15.0',
      setDefaultPlace: () => true,
      setPlaces: () => true,
      getWeatherSettings: () => JSON.stringify({ warnings: false, rain: false, morning: false, morningTime: '07:00', permission: 'granted', blockedChannels: [] }),
      setWeatherSettings: () => true,
      openNotificationSettings: () => {},
      refreshWeatherWidget: () => 'queued',
    },
  });
  oldApk.run('state.places = [{ id: "geo", name: "現在地", geo: true, lat: 35.68, lon: 139.76 }];');
  oldApk.run('bootAndroid(); renderAndroidSettings(); syncAndroidPlace();');
  assert.equal(oldApk.element('widgetLocationSection').hidden, true);
});

test('setCurrentPlace は取得成功時だけ送られ、重複送信を抑止する', async () => {
  const sent = [];
  const { context, element, run } = loadApp({
    SorayomiAndroid: {
      setDefaultPlace: () => true,
      setPlaces: () => true,
      setCurrentPlace(payload) { sent.push(JSON.parse(payload)); return true; },
    },
  });
  element('refreshBtn').classList = { add() {}, remove() {} };
  element('placeDlg').open = false;
  element('tomorrowCard').dataset = {};
  context.document.querySelector = () => ({ classList: { toggle() {} } });
  run(`
    state.places = [{ id: 'geo', name: '現在地（古い地点）', geo: true, lat: 35.6812, lon: 139.7671 }];
    state.currentId = 'geo';
    syncAndroidPlace();
  `);
  // localStorage 等に残っているだけの古い geo 座標は送らない
  assert.equal(sent.length, 0);

  // getPosition 失敗時は送らない
  run(`
    getPosition = async () => { throw new Error('位置情報の利用が許可されていません'); };
    refreshSources = async () => {};
    refreshNowcastPoint = async () => {};
    radar.center = () => {};
  `);
  await run('refresh(true, true)');
  assert.equal(sent.length, 0);

  // getPosition 成功時は送る
  run('getPosition = async () => ({ lat: 35.69384, lon: 139.70342 });');
  await run('refresh(true, true)');
  assert.equal(sent.length, 1);
  assert.equal(sent[0].lat, 35.6938);
  assert.equal(sent[0].lon, 139.7034);

  // 同じ内容は送り直さない
  run('syncAndroidPlace();');
  assert.equal(sent.length, 1);

  // 地域名が更新されたときは送り直す
  run(`
    const geo = state.places[0];
    geo.jma = { office: '130000', class10: '130010', code: '1310400', name: '新宿区' };
    geo.jmaFor = locationKey(geo);
    updateGeoName(geo, geo.jma);
  `);
  assert.equal(sent.length, 2);
  assert.equal(sent[1].name, '現在地（新宿区）');
  assert.equal(sent[1].office, '130000');
  assert.equal(sent[1].code, '1310400');

  // 同じ内容をもう一度送ろうとしても増えない
  run('syncAndroidPlace();');
  assert.equal(sent.length, 2);
  void context;
});

test('ウィジェット地点設定の表示・許可状態文言・切替と @current オープン', () => {
  const modeCalls = [];
  const actions = [];
  let locState = { mode: 'current', permission: 'none', updatedAt: 0 };
  const env = loadApp({
    SorayomiAndroid: {
      appVersion: () => '1.16.0',
      setDefaultPlace: () => true,
      setPlaces: () => true,
      getWeatherSettings: () => JSON.stringify({ warnings: false, rain: false, morning: false, morningTime: '07:00', permission: 'granted', blockedChannels: [] }),
      setWeatherSettings: () => true,
      openNotificationSettings: () => {},
      refreshWeatherWidget: () => 'queued',
      getWidgetLocation: () => JSON.stringify(locState),
      setWidgetLocation(mode) { modeCalls.push(mode); locState = { ...locState, mode }; return true; },
      requestWidgetLocationPermission() { actions.push('request'); },
      openLocationPermissionSettings() { actions.push('settings'); },
    },
  });
  const listeners = new Map();
  for (const id of [
    'androidSettingsBtn', 'androidSettingsFromGeneral', 'androidSettings', 'androidSettingsClose',
    'androidWeatherForm', 'notificationSystemSettings', 'batteryOptimizationSection',
    'batteryOptimizationSettings', 'widgetUpdate', 'widgetLocationSection', 'widgetLocationMode',
    'widgetLocationStatus', 'widgetLocationActionWrap', 'widgetLocationAction',
    'umbrellaSetting', 'morningTime', 'androidWeatherPlace', 'notificationPermission',
    'batteryOptimizationStatus', 'appVersion', 'androidVersion', 'widgetUpdateStatus',
    'notify-warnings', 'notify-rain', 'notify-morning', 'notify-umbrella',
    'channel-warnings', 'channel-rain', 'channel-morning', 'channel-umbrella',
  ]) {
    const el = env.element(id);
    el.dataset = {};
    el.addEventListener = (type, fn) => listeners.set(`${id}:${type}`, fn);
    el.focus = () => {};
    el.showModal = () => { el.open = true; };
    el.close = () => { el.open = false; };
  }
  env.context.document.querySelectorAll = () => [];

  // 起動時に許可を勝手には要求しない
  env.run('bootAndroid();');
  assert.deepEqual(actions, []);

  // none
  env.run('renderAndroidSettings();');
  assert.equal(env.element('widgetLocationSection').hidden, false);
  assert.equal(env.element('widgetLocationMode').value, 'current');
  assert.equal(env.element('widgetLocationStatus').hidden, false);
  assert.match(env.element('widgetLocationStatus').textContent, /位置情報が許可されていません/);
  assert.equal(env.element('widgetLocationActionWrap').hidden, false);
  assert.equal(env.element('widgetLocationAction').textContent, '位置情報を許可');
  listeners.get('widgetLocationAction:click')();
  assert.deepEqual(actions, ['request']);

  // foreground
  locState = { mode: 'current', permission: 'foreground', updatedAt: 100 };
  env.run('renderAndroidSettings();');
  assert.match(env.element('widgetLocationStatus').textContent, /常に許可/);
  assert.equal(env.element('widgetLocationActionWrap').hidden, false);
  assert.equal(env.element('widgetLocationAction').textContent, '常に許可の設定を開く');
  listeners.get('widgetLocationAction:click')();
  assert.deepEqual(actions, ['request', 'settings']);

  // always
  locState = { mode: 'current', permission: 'always', updatedAt: 200 };
  env.run('renderAndroidSettings();');
  assert.match(env.element('widgetLocationStatus').textContent, /約30分ごと/);
  assert.equal(env.element('widgetLocationActionWrap').hidden, true);

  // default へ切り替え
  env.element('widgetLocationMode').value = 'default';
  listeners.get('widgetLocationMode:change')();
  assert.deepEqual(modeCalls, ['default']);
  assert.equal(env.element('widgetLocationStatus').hidden, true);
  assert.equal(env.element('widgetLocationActionWrap').hidden, true);

  // sorayomiOpenWidget の @current（geo あり / なし）
  const selected = [];
  env.context.selected = selected;
  env.run(`
    selectPlace = (id) => selected.push(id);
    setView = () => {};
    state.places = [{ id: 'home', name: '自宅', lat: 35.68, lon: 139.76 }, { id: 'geo', name: '現在地', geo: true, lat: 35.69, lon: 139.70 }];
    state.defaultId = 'home';
    state.currentId = 'home';
    window.sorayomiOpenWidget('now', '@current');
  `);
  assert.deepEqual(selected, ['geo']);
  selected.length = 0;
  env.run(`
    state.places = [{ id: 'home', name: '自宅', lat: 35.68, lon: 139.76 }];
    state.currentId = 'other';
    window.sorayomiOpenWidget('now', '@current');
  `);
  assert.deepEqual(selected, ['home']);
});
