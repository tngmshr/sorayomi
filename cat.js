'use strict';

const weatherCat = (() => {
  function catMood({ code, high, wind, night = false, warning = false } = {}) {
    if (warning || (code >= 95 && code <= 99) || wind >= 15) return 'storm';
    if ([71, 73, 75, 77, 85, 86].includes(code)) return 'snow';
    if ([51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82].includes(code)) return 'rain';
    if (Number.isFinite(high) && high >= 30) return 'hot';
    if (Number.isFinite(high) && high <= 5) return 'cold';
    if (night && [0, 1, 2, 3].includes(code)) return 'night';
    if ([0, 1, 2].includes(code)) return 'sunny';
    return 'cloudy';
  }

  const ink = '#4a3f3a';
  const fur = '#fff6e7';
  const shadow = '#edddc8';
  const pink = '#f6b7b4';
  const gold = '#ffcc69';
  const blue = '#93caf1';
  const accent = '#624940';
  const width = 112, height = 104;
  // 同じ輪郭を Android の VectorDrawable にも書き出せるよう、図形はパスで揃える。
  const shape = (d, fill = fur, motion = '') => ({ d, fill, stroke: ink, motion });
  const patch = (d, fill = pink, motion = '') => ({ d, fill, motion });
  const line = (d, stroke = ink, motion = '') => ({ d, stroke, motion });
  const dot = (x, y, r = 2) => patch(`M${x - r} ${y}a${r} ${r} 0 1 0 ${r * 2} 0a${r} ${r} 0 1 0 -${r * 2} 0Z`, ink);
  const nose = (x, y) => patch(`M${x - 2} ${y}q2 -1.2 4 0q0 1.6 -2 2q-2 -.4 -2 -2Z`, accent);
  const halo = (fill) => patch('M100 54C102 78 81 97 57 98C32 99 12 83 11 60C10 34 29 14 54 13C78 12 98 29 100 54Z', fill);

  const poses = {
    sunny: {
      label: '晴れ・ごきげん', lines: ['いい天気だにゃ', 'ひなたぼっこしよ'],
      art: [
        halo('#fff0bd'),
        shape('M84 18C84 9 98 8 100 17C103 28 85 31 84 18Z', gold),
        line('M92 5v2m0 24v2M79 19h-2m31 0h-2M81 9l2 2m18 17 2 2m0-21-2 2M81 29l2-2', '#b4772e'),
        line('M15 32v8m-4-4h8M26 12v5m-2.5-2.5h5', '#b4772e'),
        shape('M73 79C84 84 92 78 91 66C90 61 94 58 97 61C104 69 98 88 82 91L72 88Z', fur, 'cat-sway'),
        shape('M41 65C31 72 30 84 36 91C42 98 70 98 77 89C83 81 74 67 68 66Z'),
        shape('M33 56C28 48 29 37 32 31C35 27 43 33 48 38C55 36 61 36 67 38C73 32 81 29 83 34C86 42 84 51 82 55C87 63 81 75 72 79C61 83 45 82 37 76C29 70 28 63 33 56Z'),
        patch('M34 45l1-10q5 1 9 6Zm38-4q4-4 8-5l1 10Z'),
        patch('M34 64q5-4 10 0q0 5-5 5q-5 0-5-5Zm39 0q5-4 10 0q0 5-5 5q-5 0-5-5Z'),
        line('M42 57q4-6 8 0m13 0q4-6 8 0'),
        nose(56, 61),
        shape('M51 66q5 2 10 0q-1 7-5 7q-4 0-5-7Z', '#ef9c9e'),
        line('M46 85q-4 1-5 7m23-7q5 2 6 7'),
      ],
    },
    cloudy: {
      label: 'くもり・のんびり', lines: ['のんびりいこう', 'ちょっとひと休み'],
      art: [
        halo('#e0eaff'),
        shape('M64 24q0-5 6-6q3-9 12-6q6 1 7 7q10 0 10 6q0 5-6 5H71q-7 0-7-6Z', '#f8fbff'),
        line('M13 38h14m-9 5h9m65 3h10', '#728aab'),
        shape('M75 81q14 3 20-6q4-6 7-2q6 8-6 15q-9 5-22 0Z', shadow, 'cat-sway'),
        shape('M26 76C32 65 48 59 65 62C80 64 83 67 87 77C92 87 84 91 73 92H31Q17 89 26 76Z'),
        shape('M19 69q-4-9-2-18q2-6 14 2q8-4 17-2q8-9 13-7q5 3 5 15q11 11 5 20q-6 9-29 9q-16 0-23-7q-6-6 0-12Z'),
        patch('M20 60l1-7q5 2 7 4Zm32-7 7-6 3 9Z'),
        patch('M22 76q4-4 8 0q0 4-4 4q-4 0-4-4Zm36-2q4-4 9 0q0 4-4 4q-5 0-5-4Z'),
        line('M26 68l9 1m15 0 9-2m-28 2v2m24-2v2'),
        nose(43, 73),
        line('M39 78q2 2 4-1q2 3 5 0'),
        shape('M45 87q9-6 17-3q3 2 1 5q-9 4-18 0Z'),
      ],
    },
    rain: {
      label: '雨・しょんぼり', lines: ['かさ忘れないでね…', '雨やまないかな…'],
      art: [
        halo('#d9e8f7'),
        shape('M36 22q0-7 9-8q5-11 15-7q7 1 9 8q10-1 11 6q1 6-7 7H44q-8 0-8-6Z', '#a6bacf'),
        line('M37 33l-3 5m16-4-3 6m18-7-3 6m16-6-3 5', '#447cad', 'cat-drip'),
        shape('M72 87q11-2 17 1q5 3 2 6q-7 5-20 1Z', shadow),
        shape('M43 70C34 77 35 90 42 95C49 100 69 100 77 94C84 88 81 75 70 70Z'),
        shape('M36 50q4-9 17-9q14-2 22 6q10 6 12 19q0 6-5 6q-3 0-6-4q-2 14-20 15q-21 0-25-12q-5 5-8 2q-4-4 2-14q5-7 11-9Z'),
        patch('M29 60q-3 5-4 9q3 1 5-4Zm48-4q6 5 7 12q-4 1-6-6Z'),
        patch('M35 70q4-2 7 1q0 4-4 4q-4 0-3-5Zm30-1q5-2 8 2q-1 4-5 4q-4-1-3-6Z'),
        line('M40 57l6-3m16 0 6 4m-28 6q4 3 7-1m14 0q3 4 6 1'),
        nose(54, 66),
        line('M50 74q4-5 8 0m-11 12q2 4 0 8m16-8q-2 4-1 8'),
        shape('M69 68q5 5 4 8q-1 3-4 2q-4-2 0-10Z', blue),
      ],
    },
    snow: {
      label: '雪・ぶるぶる', lines: ['雪だ、ぶるぶる…', 'あったかくしてね'],
      art: [
        halo('#e7f6ff'),
        line('M20 24v10m-4-8 8 6m0-6-8 6m76 2v10m-4-8 8 6m0-6-8 6M67 12v10m-4-8 8 6m0-6-8 6', '#6099be'),
        patch('M35 17a2 2 0 1 0 4 0a2 2 0 1 0-4 0m42 9a2 2 0 1 0 4 0a2 2 0 1 0-4 0m-60 27a2 2 0 1 0 4 0a2 2 0 1 0-4 0m78 3a2 2 0 1 0 4 0a2 2 0 1 0-4 0', '#7fafd0'),
        shape('M73 79q14-7 16-1q1 9-15 13Z', shadow),
        shape('M44 65q-13 11-10 23q2 9 19 9q26 1 26-12q-2-12-14-20Z'),
        shape('M33 49q-2-9 2-19q3-5 13 7q8-3 16 0q10-11 14-7q4 6 4 18q6 6 3 15q-4 15-26 16q-25 0-30-14q-3-10 4-16Z'),
        patch('M35 42l3-9 6 7Zm34-2 7-7 3 11Z'),
        patch('M33 63q6-5 12 2q0 5-6 5q-6-1-6-7Zm36 1q6-6 12-2q1 6-6 7q-5 0-6-5Z', '#f0969c'),
        line('M40 54l7 4-7 2m33-6-7 4 7 2'),
        nose(56, 61),
        line('M50 68l3-2 3 2 3-2 3 2'),
        shape('M34 70q10 8 38 1q6-2 6 5q0 7-25 10q-16 1-20-6q-4-6 1-10Z', '#e98b91'),
        shape('M66 78q4-5 9-1l6 14-4 4-3-2-3 2q-3-5-5-17Z', '#e98b91'),
        line('M23 70l-3 5 3 4-3 5m75-17 3 4-2 4 4 4', '#6099be', 'cat-drip'),
      ],
    },
    storm: {
      label: '雷・嵐・びっくり', lines: ['ひゃっ、こわい…', 'おうちで待とう'],
      art: [
        halo('#e8dff9'),
        shape('M74 8l-7 13h8l-6 14 18-20h-9l4-7Z', '#ffcf63'),
        line('M25 28l-6-7m12 4-1-8m61 30 8-4m-7 11 9 1', '#8064ad'),
        shape('M77 80l10 1-3-5 9 1-3-5 6-1-1-7q11 7 6 18q-5 11-21 10Z', shadow),
        shape('M41 66l-6 8 4 1q-12 11-4 17q4 3 7 0q13 7 29 0q6 5 10-1q4-7-4-16l3-3-12-7Z'),
        shape('M36 48q-9-10-15-6q-4 4 7 15l-5 4 6 2-4 5 6 1q4 14 25 14q21 1 26-12l6-2-4-4 5-4-6-3q8-8 4-13q-4-5-15 4l-7-4 1 4-13-7 1 5-10-3 1 5Z'),
        patch('M25 45q4 1 9 7l-5 2Zm53 7 7-6q0 4-5 8Z'),
        shape('M35 63q0-7 7-7q7 0 7 7q0 8-7 8q-7 0-7-8Zm28 0q0-7 7-7q7 0 7 7q0 8-7 8q-7 0-7-8Z', '#fffdf7'),
        dot(43, 63, 2.2), dot(69, 63, 2.2),
        line('M37 54l7-3m22 0 7 3'),
        patch('M32 74q4-3 8 0q-1 3-4 3q-4 0-4-3Zm42 0q4-3 8 0q-1 3-4 3q-4 0-4-3Z'),
        nose(56, 66),
        shape('M51 75q1-6 5-6q4 0 5 6q0 3-5 3q-5 0-5-3Z', '#e3989b'),
      ],
    },
    hot: {
      label: '暑い日・ぐったり', lines: ['とろけそうだにゃ…', 'お水をひとくち'],
      art: [
        halo('#ffe6c6'),
        line('M28 24q-4-3 0-7q4-4 0-7m10 15q-4-4 0-7q4-4 0-8', '#b97356'),
        shape('M85 19q5-8 11 0q4 8-3 12q-9 2-9-6q0-2 1-6Z', gold),
        line('M89 9V6m9 5 3-3m0 9 5-1m-1 12 3 2m-13 4 1 4M81 14l-3-2', '#b97356'),
        shape('M69 69q15 3 24-5q5-7 9-2q5 9-13 16l-10 3Z', shadow),
        shape('M21 68Q27 58 43 57Q68 53 84 66Q94 71 93 80Q100 84 96 89Q88 96 73 91Q60 96 48 91Q37 96 27 90Q11 92 10 84Q10 80 19 77Z'),
        shape('M23 66q-7-3-8-11q0-4 12-3q6-7 18-8q14-1 23 5q10-2 14 2q2 6-6 11q7 10-1 17q-7 7-30 7q-22 0-28-6q-5-7 6-14Z'),
        patch('M18 55q4-1 8 0q-1 4-4 5Zm54-2q5-2 8 0q-2 3-6 5Z'),
        patch('M21 74q6-5 11 0q0 5-6 5q-6-1-5-5Zm43-1q5-5 11-1q1 5-5 6q-6 0-6-5Z'),
        line('M29 63l9 1m15 0 9-1m-29 1v2m24-2v2'),
        nose(46, 68),
        shape('M42 75q4-3 8 0q0 4-4 4q-4 0-4-4Z', accent),
        shape('M46 77q3-1 5 0q0 6-3 6q-3 0-2-6Z', '#eb8d96'),
        shape('M10 65q4-7 5-11q5 7 4 11q-1 4-5 4q-4 0-4-4Z', blue),
        line('M68 39l4-4m-1 7 6-1', '#5d96bc'),
      ],
    },
    cold: {
      label: '寒い日・まんまる', lines: ['まるくなってぬくぬく', 'あったかい所にいよう'],
      art: [
        halo('#deebf3'),
        line('M19 34h12m-7 5h7m58 5h13m-9 5h7', '#769bb2'),
        shape('M21 74C20 58 30 44 49 44C63 34 79 40 86 52C95 65 96 85 77 92C59 100 24 97 21 74Z'),
        shape('M30 67q-6-8-4-18q1-5 14 2q10-4 19 1q9-6 13-2q4 5 2 14q6 8 1 14q-8 9-27 8q-19-1-22-10q-2-4 4-9Z'),
        patch('M28 52q5 1 8 3l-6 4Zm36 2 6-2 1 8Z'),
        patch('M28 74q5-4 10-1q1 4-4 5q-5 0-6-4Zm33 0q5-4 10-1q2 4-4 5q-5 0-6-4Z'),
        line('M35 67q3 3 7 0m15 0q4 3 7 0'),
        nose(50, 71),
        line('M46 76q2 1 4-1q2 2 4 1'),
        shape('M87 57q11 9 8 22q-3 14-26 18q-24 5-38-3q-7-4-4-9q3-5 11-2q10 5 25 3q17-2 22-13q4-8 2-16Z', shadow),
        line('M34 87q11 6 24 5'),
      ],
    },
    night: {
      label: '夜・すやすや', lines: ['おやすみだにゃ', 'いい夢みてね'],
      art: [
        halo('#e4e3ff'),
        shape('M93 9q-9 15 8 19q-7 7-15 2q-11-9 0-18q3-2 7-3Z', '#ffe086'),
        line('M70 15v7m-3.5-3.5h7M17 32v6m-3-3h6m84 9v6m-3-3h6', '#7563a3'),
        line('M23 21h9l-9 9h9m8 1h6l-6 6h6', '#7563a3'),
        shape('M20 70C26 55 45 46 65 53C83 60 96 73 89 85C82 96 60 96 42 90C24 93 13 85 20 70Z'),
        shape('M46 80q-14 4-22-4q-5-5-9-1q-4 6 5 12q14 9 28 1Z', shadow),
        shape('M44 68q-3-9 2-14q3-3 13 4q11-2 20 4q9-2 14 2q2 5-4 12q4 11-5 16q-10 6-29 0q-19-5-18-15q0-5 7-9Z'),
        patch('M45 63l3-7 7 6Zm37 3 8 0-2 6Z'),
        patch('M43 77q6-2 10 3q0 4-5 4q-5-1-5-7Zm31 6q6-2 10 3q0 5-5 4q-5-1-5-7Z'),
        line('M48 73q4 4 8 0m14 4q3 4 7 1'),
        nose(62, 79),
        line('M59 84q3 3 6 0'),
        shape('M52 89q8-2 12 2q3 3 0 5q-5 2-12-2q-4-3 0-5Z'),
      ],
    },
  };

  function svg(mood) {
    const { label, art } = poses[mood];
    const paths = art.map(({ d, fill = 'none', stroke, motion }) =>
      `<path d="${d}" fill="${fill}"${stroke ? ` stroke="${stroke}"` : ''}${motion ? ` class="${motion}"` : ''}/>`
    ).join('');
    return `<svg class="cat-illustration" data-mood="${mood}" viewBox="0 0 ${width} ${height}" xmlns="http://www.w3.org/2000/svg" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" role="img" aria-label="${label}の猫">${paths}</svg>`;
  }

  return { catMood, poses, svg, width, height };
})();

if (typeof module === 'object' && module.exports) module.exports = weatherCat;
