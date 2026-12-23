'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const radarForecast = require('../radar-forecast.js');

const base = 'https://www.jma.go.jp/bosai';
const context = vm.createContext({
  radarForecast, window: {}, navigator: { userAgent: '' }, location: { hostname: '', hash: '' },
});
const app = fs.readFileSync(path.join(__dirname, '..', 'app.js'), 'utf8');
assert.match(app, /\nboot\(\);\s*$/);
vm.runInContext(app.replace(/\nboot\(\);\s*$/, ''), context, { filename: 'app.js' });
const { jmaForecastOffice, selectJmaForecastArea, formatJmaForecast } = vm.runInContext(
  '({ jmaForecastOffice, selectJmaForecastArea, formatJmaForecast })', context);

async function getJSON(url) {
  const response = await fetch(url, { signal: AbortSignal.timeout(20000) });
  assert.ok(response.ok, `HTTP ${response.status} ${url}`);
  return response.json();
}

function checkOffice(office, forecast, catalog) {
  const short = forecast[0].timeSeries.find(({ areas }) => areas.some(({ weathers }) => weathers)).areas;
  const weekly = forecast[1].timeSeries[0].areas;
  let checked = 0, corrected = 0;
  for (const [class10, district] of Object.entries(catalog.class10s)) {
    if (district.parent !== office) continue;
    const context = `${office}/${class10} ${district.name}`;
    const jma = { office, class10 };
    const previousShort = short.find(({ area }) => area.code === class10) ?? short[0];
    const result = formatJmaForecast(forecast, null, jma);
    assert.equal(result.name, previousShort.area.name, `短期予報の区域 ${context}`);
    assert.ok(result.days.some(({ text }) => text), `短期予報の日付と本文 ${context}`);

    const exact = weekly.find(({ area }) => area.code === class10);
    const officeWide = weekly.find(({ area }) => area.code === office);
    // 広域名を配信データで照合する。岩手県の沿岸北部・南部は「沿岸」。
    const named = weekly.find(({ area }) => area.name.split('・').some((name) =>
      name === district.name || (name === '沿岸' && district.name.startsWith(name))));
    const previousWeek = exact ?? officeWide ?? weekly[0];
    const expected = exact ?? officeWide ?? (weekly.length === 1 ? weekly[0] : named);
    assert.ok(expected, `週間予報の対応が確認できない ${context}`);
    assert.equal(selectJmaForecastArea(weekly, jma, true)?.area.code, expected.area.code, `週間予報の区域 ${context}`);
    const grades = Object.fromEntries(forecast[1].timeSeries[0].timeDefines.flatMap((date, i) => {
      const grade = expected.reliabilities?.[i];
      return ['A', 'B', 'C'].includes(grade) ? [[date.slice(0, 10), grade]] : [];
    }));
    assert.deepEqual({ ...result.reliabilities }, grades, `週間信頼度 ${context}`);
    checked++;
    if (expected !== previousWeek) corrected++;
  }
  assert.ok(checked, `一次細分区域がない ${office}`);
  return { checked, corrected };
}

async function main() {
  const catalog = await getJSON(`${base}/common/const/area.json`);
  const offices = Object.keys(catalog.offices);
  const files = new Map();
  const load = (office) => {
    const file = jmaForecastOffice(office);
    if (!files.has(file)) files.set(file, getJSON(`${base}/forecast/data/forecast/${file}.json`));
    return files.get(file);
  };
  const results = [];
  let next = 0;
  await Promise.all(Array.from({ length: 8 }, async () => {
    while (next < offices.length) {
      const office = offices[next++];
      results.push(checkOffice(office, await load(office), catalog));
    }
  }));
  for (const [office, file] of [['014030', '014100'], ['460040', '460100']]) {
    assert.equal(jmaForecastOffice(office), file);
    const [overview, warnings] = await Promise.all([
      getJSON(`${base}/forecast/data/overview_forecast/${file}.json`),
      getJSON(`${base}/warning/data/r8/${office}.json`),
    ]);
    assert.ok(overview.text && warnings);
  }
  const sum = (field) => results.reduce((total, row) => total + row[field], 0);
  console.log(`${offices.length}府県予報区、${files.size}予報ファイル、${sum('checked')}一次細分区域を確認。`);
  console.log(`短期予報の区域は維持。週間信頼度は${sum('corrected')}区域で対応する広域へ修正。`);
  console.log('十勝・奄美の天気概況と、従来の府県予報区コードでの警報応答を確認。');
}

main().catch((error) => { console.error(error); process.exitCode = 1; });
