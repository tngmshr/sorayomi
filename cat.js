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

  const poses = {
    sunny: {
      label: '晴れ・ごきげん', lines: ['いい天気だにゃ', 'ひなたぼっこしよ'],
    },
    cloudy: {
      label: 'くもり・のんびり', lines: ['のんびりいこう', 'ちょっとひと休み'],
    },
    rain: {
      label: '雨・しょんぼり', lines: ['かさ忘れないでね…', '雨やまないかな…'],
    },
    snow: {
      label: '雪・ぶるぶる', lines: ['雪だ、ぶるぶる…', 'あったかくしてね'],
    },
    storm: {
      label: '雷・嵐・びっくり', lines: ['ひゃっ、こわい…', 'おうちで待とう'],
    },
    hot: {
      label: '暑い日・ぐったり', lines: ['とろけそうだにゃ…', 'お水をひとくち'],
    },
    cold: {
      label: '寒い日・まんまる', lines: ['まるくなってぬくぬく', 'あったかい所にいよう'],
    },
    night: {
      label: '夜・すやすや', lines: ['おやすみだにゃ', 'いい夢みてね'],
    },
  };

  function imagePath(mood) {
    return `cats/cat-${mood}.webp`;
  }

  function createImage(mood, base = '') {
    const image = new Image(256, 256);
    image.className = 'cat-illustration';
    image.dataset.mood = mood;
    image.alt = `${poses[mood].label}の猫`;
    image.decoding = 'async';
    image.src = base + imagePath(mood);
    return image;
  }

  return { catMood, poses, imagePath, createImage };
})();

if (typeof module === 'object' && module.exports) module.exports = weatherCat;
