'use strict';

/* 架空データで実際の画面を動かす検証。Playwright と Chromium が必要。
   node dev-samples/check-browser.js（axe-core があれば読み上げ・配色の検査も行う） */
const assert = require('node:assert/strict');
const { chromium } = require('playwright');
const { mockWeather, PLACES } = require('./mock-weather.js');

const now = Date.parse('2026-12-23T08:20:00+09:00');
let axePath = process.env.AXE_PATH;
try { axePath ??= require.resolve('axe-core'); } catch { /* 検査を省く */ }

async function open(browser, { store = {}, url = '', width = 390, mock = {}, workers = 'block', permissions } = {}) {
  const context = await browser.newContext({
    viewport: { width, height: 844 }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', serviceWorkers: workers, permissions,
  });
  const network = await mockWeather(context, { now, ...mock });
  await context.addInitScript((data) => {
    if (!localStorage.length) for (const [key, value] of Object.entries(data)) localStorage.setItem('sorayomi:' + key, JSON.stringify(value));
  }, { places: PLACES, defaultId: 'home', ...store });
  const page = await context.newPage(), errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  await page.clock.install({ time: now });
  await page.goto('http://localhost/' + url);
  return { context, page, errors, ...network };
}

const checks = {
  async '今日の画面から明日の詳細を開ける'(browser) {
    const { page, errors, unexpected, context } = await open(browser);
    await page.locator('#tomorrowCard').click();
    await assert.doesNotReject(page.locator('#week-2026-12-24').waitFor({ state: 'visible' }));
    assert.equal(await page.locator('.tabs .active').innerText(), '7日間');
    assert.deepEqual([errors, unexpected], [[], []]);
    await context.close();
  },
  async 'ショートカットのアドレスで雨雲を開き、地図部品は同梱分を使う'(browser) {
    const { page, errors, unexpected, requests, context } = await open(browser, { url: '?view=radar' });
    await page.locator('.leaflet-tile-loaded').first().waitFor();
    await page.locator('#radarPlay:enabled').waitFor();
    assert.equal(new URL(page.url()).search, '');
    const opacities = () => page.locator('#map .leaflet-layer:not(.radar-base)').evaluateAll((list) => list.map((el) => el.style.opacity).filter((v) => v !== '0'));
    assert.deepEqual(await opacities(), ['1']);
    await page.locator('#radarOptions > summary').click();
    await page.locator('#radarSeeThrough').check();
    assert.deepEqual(await opacities(), ['0.6']);
    assert.ok(requests.some((url) => url.endsWith('/vendor/leaflet/leaflet.js')));
    assert.deepEqual([errors, unexpected], [[], []]);
    await context.close();
  },
  async '地点の管理に全地点の天気を1回の通信で出す'(browser) {
    const { page, requests, context } = await open(browser);
    await page.locator('#placeBtn').click();
    await page.locator('[data-weather="work"]', { hasText: '最高' }).waitFor();
    assert.equal(requests.filter((url) => url.includes('latitude=') && decodeURIComponent(url).includes(',35.4537')).length, 1);
    await context.close();
  },
  async '予報だけ取得できなくても、ほかの情報と再試行を出す'(browser) {
    const { page, errors, context } = await open(browser, { mock: { fail: ['api.open-meteo.com/v1/forecast'] } });
    await page.locator('#message [data-retry="forecast"]').waitFor();
    await page.locator('#todayDetails > summary').click();
    await page.locator('#jmaForecast .jma-day').first().waitFor();
    assert.equal(await page.locator('#nextHours').isHidden(), true);
    assert.deepEqual(errors, []);
    await context.close();
  },
  async 'コピーの完了を画面内の短い通知で知らせる'(browser) {
    const { page, context } = await open(browser, { permissions: ['clipboard-read', 'clipboard-write'] });
    await page.evaluate(() => { Object.defineProperty(navigator, 'share', { value: undefined }); });
    await page.locator('#todayDetails > summary').click();
    await page.locator('#shareWeather').click();
    await page.locator('#toast.show', { hasText: 'コピーしました' }).waitFor();
    await context.close();
  },
  async 'オフラインでも雨雲の地図部品を含めて起動する'(browser) {
    const { page, context, errors } = await open(browser, { workers: 'allow' });
    await page.evaluate(() => navigator.serviceWorker.ready);
    await page.locator('#tomorrowCard').waitFor();
    await context.setOffline(true);
    await context.unroute('**/*');
    await context.route('**/*', (route) => route.abort());
    await page.reload();
    await page.locator('#offlineStatus', { hasText: '予報を表示中' }).waitFor();
    await page.locator('.tabs [data-view="radar"]').click();
    await page.locator('.leaflet-container').waitFor();
    assert.deepEqual(errors, []);
    await context.close();
  },
  async '320px・文字を大きくしても横にはみ出さない'(browser) {
    await Promise.all(['now', 'hourly', 'week', 'radar'].map(async (view) => {
      const { page, context } = await open(browser, { width: 320, store: { view, textSize: 'large' }, mock: { scenario: 'snow', warning: true } });
      await page.locator('#updated', { hasText: '更新' }).waitFor();
      if (view === 'now') await page.locator('#todayDetails > summary').click();
      if (view === 'week') await page.locator('.wrow').first().click();
      const width = await page.evaluate(() => document.documentElement.scrollWidth);
      assert.ok(width <= 320, `${view}: ${width}px`);
      await context.close();
    }));
  },
};

if (axePath) checks['読み上げ・配色の検査（axe、3配色 × 4画面）'] = async (browser) => {
  const found = [];
  for (const theme of ['light', 'contrast', 'dark']) await Promise.all(['now', 'hourly', 'week', 'radar'].map(async (view) => {
    const { page, context } = await open(browser, { store: { theme, view }, mock: { warning: true, scenario: 'summer' } });
    await page.locator('#updated', { hasText: '更新' }).waitFor();
    if (view === 'now') await page.locator('#todayDetails > summary').click();
    if (view === 'week') await page.locator('.wrow').first().click();
    if (view === 'radar') await page.locator('#radarPlay:enabled').waitFor();
    await page.addScriptTag({ path: axePath });
    // 7日間の行は、記号を省いた読み上げ用の要約を付けているため対象から外す。
    const { violations } = await page.evaluate(() => axe.run({ exclude: [['.wrow']] }, { resultTypes: ['violations'] }));
    for (const v of violations) found.push(`${theme}/${view} ${v.id}: ${v.nodes.slice(0, 3).map((n) => n.target + ' ' + (n.any[0]?.message ?? '')).join(' | ')}`);
    await context.close();
  }));
  assert.deepEqual(found, []);
};

(async () => {
  const browser = await chromium.launch();
  let failed = 0;
  for (const [name, check] of Object.entries(checks)) {
    try { await check(browser); console.log('ok   ' + name); }
    catch (error) { failed++; console.log(`FAIL ${name}\n${error.message}`); }
  }
  await browser.close();
  process.exitCode = failed ? 1 : 0;
})();
