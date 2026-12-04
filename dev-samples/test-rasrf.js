'use strict';

const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');
const radarForecast = require('../radar-forecast');
const { selectFrames, timestamp } = radarForecast;
const sample = require('./rasrf-target-times.json');
const { nowcastBase, targetTimes } = sample;

const hour = 3600000;
const cutoff = '20261204220000';
const selected = selectFrames(targetTimes, cutoff);

function assertHourlyCoverage(frames, from) {
  let previous = timestamp(from);
  for (const frame of frames) {
    const current = timestamp(frame.validtime);
    assert.ok(current > previous && current - previous <= hour, frame.validtime);
    previous = current;
  }
}

assert.equal(selected.length, 13);
assert.equal(selected[0].validtime, '20261204230000');
assert.ok(selected.slice(0, 5).every((frame) => frame.basetime === nowcastBase && frame.member === 'immed'));
assert.ok(selected.slice(5).every((frame) => frame.basetime === '20261204200000' && frame.member === 'none'));
assert.equal(selected.at(-1).validtime, '20261205110000');
assertHourlyCoverage(selected, cutoff);

const delayedCutoff = '20261204215500';
const delayed = selectFrames(targetTimes, delayedCutoff);
assert.equal(delayed[0].validtime, cutoff);
assert.deepEqual(delayed.slice(1), selected);
assertHourlyCoverage(delayed, delayedCutoff);

// 新しい発表の+3時間だけが届いた時点でも、前の発表で間をつなぐ。
const partial = { ...selected[1], basetime: '20261204211000', validtime: '20261205001000' };
const withPartial = selectFrames([partial, ...targetTimes], cutoff);
assert.deepEqual(withPartial.slice(0, 4), [selected[0], selected[1], partial, selected[2]]);
assertHourlyCoverage(withPartial, cutoff);

const legacy = { ...selected[0], member: 'none' };
assert.deepEqual(selectFrames([legacy], cutoff), [legacy]);
const competing = { ...selected[0], basetime: '20261204200000' };
const wrongMember = { ...partial, member: 'other' };
const missingMember = { ...partial, member: undefined };
const wrongLongMember = { ...selected.at(-1), basetime: '20261204210000', validtime: '20261205120000', member: 'immed' };
const nonHourlyLongBase = { ...partial, member: 'none', validtime: '20261205041000' };
assert.deepEqual(selectFrames([legacy, competing, wrongMember, missingMember, wrongLongMember,
  nonHourlyLongBase, ...[...targetTimes].reverse(), selected[0]], cutoff), selected);
assert.deepEqual(selectFrames(targetTimes, selected[0].validtime), selected.slice(1));
assert.deepEqual(selectFrames(null, cutoff), []);
assert.deepEqual(selectFrames([null, { ...selected[0], validtime: '20261131000000' }], cutoff), []);

async function checkWebRadar() {
  const elements = new Map();
  const element = (id) => {
    if (!elements.has(id)) elements.set(id, {
      style: { setProperty() {} }, classList: { toggle() {} }, setAttribute() {}, querySelectorAll: () => [],
    });
    return elements.get(id);
  };
  const requests = [];
  function TileLayer(url) {
    return { url, on() { return this; }, addTo() {} };
  }
  const context = vm.createContext({
    radarForecast, selected, legacy, TileLayer, AbortController, setTimeout, clearTimeout,
    L: { tileLayer: (url) => new TileLayer(url) }, navigator: { onLine: true }, window: {},
    location: { hostname: 'localhost', hash: '#mock-rasrf' },
    document: { getElementById: element, body: { classList: { add() {} } } },
    fetch: async (url) => {
      requests.push(url);
      return { ok: true, json: async () => sample };
    },
  });
  const app = readFileSync(join(__dirname, '../app.js'), 'utf8');
  assert.match(app, /\nboot\(\);\s*$/);
  const run = (code) => vm.runInContext(code, context);
  run(app.replace(/\nboot\(\);\s*$/, ''));
  assert.equal(run('MOCK_RASRF'), true);
  await run('radar.bindControls = () => {}; openMockRadar()');
  assert.deepEqual(requests, ['./dev-samples/rasrf-target-times.json']);
  assert.match(element('radarStatus').textContent, /^見本データ/);
  assert.equal(element('radarSlider').max, '37');
  assert.equal(run('radar.frames[24].validtime'), cutoff);
  run('radar.show(25)');
  assert.equal(element('radarTime').textContent, '+2時間 08:00');
  assert.equal(element('radarMode').textContent, '降水短時間予報');

  run('radar.TileLayer = TileLayer');
  assert.equal(run('radar.layer(selected[0]).url'),
    'https://www.jma.go.jp/bosai/jmatile/data/rasrf/20261204210000/immed/20261204230000/surf/rasrf/{z}/{x}/{y}.png');
  assert.match(run('radar.layer(legacy).url'), /\/none\/20261204230000\/surf\/rasrf\//);
  assert.match(run('radar.layer(radar.frames[24]).url'), /\/nowc\/20261204210000\/none\/20261204220000\/surf\/hrpns\//);
}

checkWebRadar().then(() => {
  console.log('降水短時間予報の間隔、発表途中の補完、見本画面、タイルURLを確認');
}).catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
