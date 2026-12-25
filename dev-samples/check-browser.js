'use strict';

/* 架空データで実際の画面を動かす検証。Playwright と Chromium が必要。
   node dev-samples/check-browser.js（axe-core があれば読み上げ・配色の検査も行う） */
const assert = require('node:assert/strict');
const { chromium } = require('playwright');
const { mockWeather, PLACES } = require('./mock-weather.js');

const now = Date.parse('2026-12-23T08:20:00+09:00');
let axePath = process.env.AXE_PATH;
try { axePath ??= require.resolve('axe-core'); } catch { /* 検査を省く */ }

async function open(browser, { store = {}, url = '', width = 390, height = 844, mock = {}, workers = 'block', permissions } = {}) {
  const context = await browser.newContext({
    viewport: { width, height }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', serviceWorkers: workers, permissions,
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
  async '1時間ごと・7日間が1画面に収まる（390x844警報なし/あり、360x740）'(browser) {
    const cases = [
      { width: 390, height: 844, warning: false, checkNotes: true },
      { width: 390, height: 844, warning: true, checkNotes: true },
      { width: 360, height: 740, warning: false, checkNotes: false },
    ];
    for (const c of cases) {
      for (const view of ['hourly', 'week']) {
        const { page, context } = await open(browser, {
          width: c.width, height: c.height, store: { view }, mock: { warning: c.warning },
        });
        await page.locator('#updated', { hasText: '更新' }).waitFor();
        const metrics = await page.evaluate((v) => {
          const tabsTop = document.querySelector('.tabs').getBoundingClientRect().top;
          const rows = [...document.querySelectorAll(v === 'hourly' ? '.hrow' : '.wrow')];
          const lastBottom = rows.at(-1)?.getBoundingClientRect().bottom ?? Infinity;
          const noteSelectors = v === 'hourly' ? ['#hourlyAccumulation'] : ['#weekGuide', '#weekReliability'];
          const noteBottom = Math.max(0, ...noteSelectors.map((sel) => {
            const el = document.querySelector(sel);
            return el && !el.hidden ? el.getBoundingClientRect().bottom : 0;
          }));
          return {
            count: rows.length, lastBottom, noteBottom, tabsTop,
            scrollHeight: document.documentElement.scrollHeight, innerHeight: window.innerHeight,
            scrollWidth: document.documentElement.scrollWidth,
          };
        }, view);
        const tag = `${c.width}x${c.height} warn=${c.warning} ${view}`;
        assert.equal(metrics.count, view === 'hourly' ? 12 : 7, `${tag}: 行数`);
        assert.ok(metrics.lastBottom <= metrics.tabsTop + 0.5, `${tag}: 最終行下端(${metrics.lastBottom}) > タブ上端(${metrics.tabsTop})`);
        assert.ok(metrics.scrollWidth <= c.width, `${tag}: 横幅 ${metrics.scrollWidth}px`);
        if (c.checkNotes) {
          assert.ok(metrics.noteBottom <= metrics.tabsTop + 0.5, `${tag}: 注記下端(${metrics.noteBottom}) > タブ上端(${metrics.tabsTop})`);
          assert.ok(metrics.scrollHeight <= metrics.innerHeight, `${tag}: scrollHeight(${metrics.scrollHeight}) > innerHeight(${metrics.innerHeight})`);
        }
        await context.close();
      }
    }
  },
  async '1時間ごとの12時間切替・再描画での保持・地点切替での復帰'(browser) {
    const { page, context } = await open(browser, { store: { view: 'hourly' } });
    await page.locator('#updated', { hasText: '更新' }).waitFor();
    const btns = page.locator('.hourly-page-btn');
    assert.equal(await btns.count(), 4);
    assert.equal(await btns.nth(0).getAttribute('aria-pressed'), 'true');
    assert.match(await btns.nth(0).innerText(), /今日[\s\S]*8〜19時/);
    assert.match(await btns.nth(1).innerText(), /今日[\s\S]*20〜7時/);
    await btns.nth(1).click();
    assert.equal(await btns.nth(1).getAttribute('aria-pressed'), 'true');
    assert.match(await page.locator('.hrow .t').first().innerText(), /20時/);
    assert.match(await page.locator('.hrow.day-start .t').first().innerText(), /24日\s*0時/);
    await page.locator('#refreshBtn').click();
    await page.locator('#refreshBtn:not(.spin)').waitFor();
    assert.equal(await btns.nth(1).getAttribute('aria-pressed'), 'true');
    await page.locator('.place-chip').nth(1).click();
    await page.locator('#refreshBtn:not(.spin)').waitFor();
    assert.equal(await btns.nth(0).getAttribute('aria-pressed'), 'true');
    await context.close();
  },
  async '雪の表記を1時間ごと・7日間に出し分ける'(browser) {
    const { page, context } = await open(browser, { store: { view: 'hourly' }, mock: { scenario: 'snow' } });
    await page.locator('#updated', { hasText: '更新' }).waitFor();
    await page.locator('.mm.snow', { hasText: '雪 0.7cm' }).first().waitFor();
    await page.locator('.tabs [data-view="week"]').click();
    await page.locator('.w-mm.snow', { hasText: '雪 12cm' }).first().waitFor();
    await context.close();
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
