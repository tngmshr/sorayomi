'use strict';

const assert = require('node:assert/strict');
const { selectFrames, timestamp } = require('../radar-forecast');
const { nowcastBase, targetTimes } = require('./rasrf-target-times.json');

const hour = 3600000;
const selected = selectFrames(targetTimes, '20261201092000');
assert.deepEqual(selected.map(({ basetime, validtime }) => (timestamp(validtime) - timestamp(basetime)) / hour),
  Array.from({ length: 14 }, (_, i) => i + 2));
assert.ok(selected.slice(0, 5).every((frame) => frame.basetime === nowcastBase));
assert.ok(selected.slice(5).every((frame) => frame.basetime === '20261201080000'));
assert.equal(selected.at(-1).validtime, '20261201230000');
for (let i = 1; i < selected.length; i++) {
  const step = timestamp(selected[i].validtime) - timestamp(selected[i - 1].validtime);
  assert.equal(step, i === 5 ? 40 * 60000 : hour);
}

// 同じ validtime の古い発表、重複、対象外データが混じっても最新を採用する。
const competing = { ...selected[0], basetime: '20261201072000' };
const wrongMember = { ...selected[0], basetime: '20261201092000', member: 'other' };
assert.deepEqual(selectFrames([competing, wrongMember, ...[...targetTimes].reverse(), selected[0]], '20261201092000'), selected);
const overlap = selectFrames(targetTimes, selected[0].validtime);
assert.deepEqual(overlap, selected.slice(1));
const delayed = selectFrames(targetTimes.filter((frame) => frame.basetime !== '20261201080000'), '20261201092000');
assert.equal(delayed[5].validtime, '20261201150000');
assert.ok(delayed.every((frame, i) => i === 0 || frame.validtime > delayed[i - 1].validtime));
assert.deepEqual(selectFrames(null, '20261201092000'), []);
assert.deepEqual(selectFrames([null, { ...selected[0], validtime: '20261131000000' }], '20261201092000'), []);
console.log('降水短時間予報: +2〜+15時間の14コマ、更新時刻の差、重複・欠測・異常値の処理を確認');
