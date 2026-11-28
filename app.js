/* そらよみ — 無料の天気予報 PWA
   予報: Open-Meteo / 警報・雨雲: 気象庁 / 地名: 国土地理院 */
'use strict';

const VERSION = '1.0.0';
const STALE_MS = 15 * 60 * 1000;
const $ = (id) => document.getElementById(id);

/* ---------- 保存（端末内のみ） ---------- */
const store = {
  get(key, fallback) {
    try { const v = localStorage.getItem('sorayomi:' + key); return v ? JSON.parse(v) : fallback; }
    catch (e) { return fallback; }
  },
  set(key, value) {
    try { localStorage.setItem('sorayomi:' + key, JSON.stringify(value)); } catch (e) { /* 保存できなくても動かす */ }
  },
};

const state = {
  places: store.get('places', []),          // [{id,name,lat,lon,geo?,jma?}]
  currentId: store.get('currentId', null),
  view: store.get('view', 'now'),
  forecast: null,
  warnings: null,
  fetchedAt: 0,
};

/* ---------- 天気コード（WMO）→ 日本語・絵文字 ---------- */
const WMO = {
  0: ['快晴', '☀️', '🌙'], 1: ['晴れ', '🌤️', '🌙'], 2: ['晴れ時々くもり', '⛅', '☁️'], 3: ['くもり', '☁️', '☁️'],
  45: ['霧', '🌫️'], 48: ['霧（着氷）', '🌫️'],
  51: ['弱い霧雨', '🌦️', '🌧️'], 53: ['霧雨', '🌦️', '🌧️'], 55: ['強い霧雨', '🌧️'],
  56: ['着氷性の霧雨', '🌧️'], 57: ['着氷性の霧雨', '🌧️'],
  61: ['小雨', '🌧️'], 63: ['雨', '🌧️'], 65: ['強い雨', '🌧️'],
  66: ['着氷性の雨', '🌧️'], 67: ['強い着氷性の雨', '🌧️'],
  71: ['小雪', '🌨️'], 73: ['雪', '🌨️'], 75: ['大雪', '❄️'], 77: ['霧雪', '🌨️'],
  80: ['にわか雨', '🌦️', '🌧️'], 81: ['にわか雨', '🌧️'], 82: ['激しいにわか雨', '⛈️'],
  85: ['にわか雪', '🌨️'], 86: ['強いにわか雪', '❄️'],
  95: ['雷雨', '⛈️'], 96: ['ひょうを伴う雷雨', '⛈️'], 99: ['強いひょうを伴う雷雨', '⛈️'],
};
function wx(code, night) {
  const w = WMO[code] || ['—', '❔'];
  return { label: w[0], icon: night && w[2] ? w[2] : w[1] };
}

/* ---------- 気象庁 警報・注意報（2026年5月からの新形式）のコード表 ----------
   気象庁 bosai/warning ページの表（elem・level）をもとにした。level: 20=注意報, 30=警報, 40=危険警報, 50=特別警報 */
const JMA_KINDS = {
  '10': ['レベル2 大雨注意報', 20], '03': ['レベル3 大雨警報', 30], '43': ['レベル4 大雨危険警報', 40], '33': ['レベル5 大雨特別警報', 50],
  '29': ['レベル2 土砂災害注意報', 20], '09': ['レベル3 土砂災害警報', 30], '49': ['レベル4 土砂災害危険警報', 40], '39': ['レベル5 土砂災害特別警報', 50],
  '19': ['レベル2 高潮注意報', 20], '08': ['レベル3 高潮警報', 30], '48': ['レベル4 高潮危険警報', 40], '38': ['レベル5 高潮特別警報', 50],
  '15': ['強風注意報', 20], '05': ['暴風警報', 30], '35': ['暴風特別警報', 50],
  '13': ['風雪注意報', 20], '02': ['暴風雪警報', 30], '32': ['暴風雪特別警報', 50],
  '12': ['大雪注意報', 20], '06': ['大雪警報', 30], '36': ['大雪特別警報', 50],
  '16': ['波浪注意報', 20], '07': ['波浪警報', 30], '37': ['波浪特別警報', 50],
  '14': ['雷注意報', 20], '17': ['融雪注意報', 20], '20': ['濃霧注意報', 20], '21': ['乾燥注意報', 20],
  '22': ['なだれ注意報', 20], '23': ['低温注意報', 20], '24': ['霜注意報', 20], '25': ['着氷注意報', 20], '26': ['着雪注意報', 20],
};
const INACTIVE = ['解除', '発表警報・注意報はなし'];

/* ---------- 通信 ---------- */
async function getJSON(url, timeoutMs = 15000) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const res = await fetch(url, { signal: ctl.signal });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    return await res.json();
  } finally { clearTimeout(timer); }
}

async function fetchForecast(p) {
  const q = new URLSearchParams({
    latitude: p.lat.toFixed(4), longitude: p.lon.toFixed(4), timezone: 'auto', forecast_days: '8', wind_speed_unit: 'ms',
    current: 'temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,precipitation,is_day',
    hourly: 'temperature_2m,precipitation_probability,precipitation,weather_code,wind_speed_10m,is_day',
    daily: 'weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,sunrise,sunset,uv_index_max,wind_speed_10m_max',
  });
  return getJSON('https://api.open-meteo.com/v1/forecast?' + q);
}

/* 地点 → 気象庁の市町村コード・府県予報区 */
let areaJsonPromise = null;
function loadAreaJson() {
  if (!areaJsonPromise) {
    areaJsonPromise = getJSON('https://www.jma.go.jp/bosai/common/const/area.json', 30000)
      .catch((e) => { areaJsonPromise = null; throw e; });
  }
  return areaJsonPromise;
}
async function resolveJma(p) {
  if (p.jma !== undefined && p.jma !== null && p.jmaFor === `${p.lat.toFixed(3)},${p.lon.toFixed(3)}`) return p.jma;
  const rev = await getJSON(`https://mreversegeocoder.gsi.go.jp/reverse-geocoder/LonLatToAddress?lat=${p.lat}&lon=${p.lon}`);
  const muni = rev && rev.results && rev.results.muniCd;
  let jma = false; // false = 国内の市町村が見つからない（海外・海上など）
  if (muni) {
    const area = await loadAreaJson();
    const c20 = area.class20s;
    let code = String(muni).padStart(5, '0') + '00';
    if (!c20[code]) code = Object.keys(c20).find((k) => k.startsWith(String(muni).padStart(5, '0'))) || null;
    if (code) {
      let parent = c20[code].parent, office = null;
      for (let i = 0; i < 4 && parent; i++) {
        if (area.offices[parent]) { office = parent; break; }
        parent = (area.class15s[parent] || area.class10s[parent] || {}).parent;
      }
      if (office) jma = { code, office, name: c20[code].name, town: rev.results.lv01Nm || '' };
    }
  }
  p.jma = jma;
  p.jmaFor = `${p.lat.toFixed(3)},${p.lon.toFixed(3)}`;
  savePlaces();
  return jma;
}

async function fetchWarnings(p) {
  const jma = await resolveJma(p);
  if (!jma) return { outside: true };
  const data = await getJSON(`https://www.jma.go.jp/bosai/warning/data/r8/${jma.office}.json`);
  const reports = Array.isArray(data) ? data : [data];
  const found = new Map();
  let latest = null;
  for (const r of reports) {
    if (r.reportDatetime && (!latest || r.reportDatetime > latest)) latest = r.reportDatetime;
    const items = (r.warning && r.warning.class20Items) || [];
    const item = items.find((it) => it.areaCode === jma.code);
    if (!item) continue;
    for (const k of item.kinds || []) {
      if (!k.code || INACTIVE.includes(k.status)) continue;
      const def = JMA_KINDS[k.code] || [`警報・注意報（コード${k.code}）`, 20];
      const prev = found.get(k.code);
      if (!prev) found.set(k.code, { code: k.code, name: def[0], level: def[1], status: k.status });
    }
  }
  const list = [...found.values()].sort((a, b) => b.level - a.level || a.code.localeCompare(b.code));
  return { list, area: jma, reportDatetime: latest };
}

/* ---------- 表示 ---------- */
const DOW = ['日', '月', '火', '水', '木', '金', '土'];
const pad = (n) => String(n).padStart(2, '0');
function parseLocal(s) { // "2026-11-28T10:00" を地点の現地時刻として扱う
  const [d, t = '00:00'] = s.split('T');
  const [y, m, dd] = d.split('-').map(Number);
  const [hh, mi] = t.split(':').map(Number);
  return { y, m, d: dd, hh, mi, dow: new Date(Date.UTC(y, m - 1, dd)).getUTCDay() };
}
function windDir(deg) {
  const n = ['北', '北北東', '北東', '東北東', '東', '東南東', '南東', '南南東', '南', '南南西', '南西', '西南西', '西', '西北西', '北西', '北北西'];
  return n[Math.round(((deg % 360) + 360) % 360 / 22.5) % 16];
}
const r0 = (v) => (v == null || Number.isNaN(v) ? '-' : Math.round(v));
const r1 = (v) => (v == null ? '-' : (Math.round(v * 10) / 10).toFixed(1));
function esc(s) { return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])); }

function currentPlace() {
  return state.places.find((p) => p.id === state.currentId) || state.places[0] || null;
}

function hourIndexNow(f) {
  const nowKey = f.current.time.slice(0, 13); // YYYY-MM-DDTHH
  const i = f.hourly.time.findIndex((t) => t.slice(0, 13) === nowKey);
  return i < 0 ? 0 : i;
}

function renderForecast() {
  const f = state.forecast;
  if (!f) return;
  const c = f.current, h = f.hourly, d = f.daily;
  const night = c.is_day === 0;
  const w = wx(c.weather_code, night);
  $('nowIcon').textContent = w.icon;
  $('nowTemp').textContent = r0(c.temperature_2m) + '°';
  $('nowLabel').textContent = `${w.label}・体感 ${r0(c.apparent_temperature)}°`;
  document.querySelector('.now-card').classList.toggle('night', night);
  $('nowHiLo').innerHTML = `今日 <span class="hi">最高 ${r0(d.temperature_2m_max[0])}°</span> / 最低 ${r0(d.temperature_2m_min[0])}° ・ 降水確率 ${r0(d.precipitation_probability_max[0])}%`;

  const i0 = hourIndexNow(f);
  // 雨の見通し（6時間以内に 降水確率50%以上 または 0.5mm 以上）
  let msg = '';
  const nowRain = (c.precipitation || 0) >= 0.1 || [51, 53, 55, 61, 63, 65, 80, 81, 82, 95].includes(c.weather_code);
  for (let i = i0; i < Math.min(i0 + 7, h.time.length); i++) {
    const prob = h.precipitation_probability[i] ?? 0, mm = h.precipitation[i] ?? 0;
    // 今の時間帯は実際の雨量で、先の時間は 確率50%以上かつ雨量あり（または0.5mm以上）で判断
    const wet = i === i0 ? mm >= 0.3 || nowRain : (prob >= 50 && mm >= 0.1) || mm >= 0.5;
    if (wet) {
      const t = parseLocal(h.time[i]);
      if (nowRain) {
        msg = '☂ いま雨の予報です。';
      } else {
        msg = i === i0 ? '☂ まもなく雨の予報です。' : `☂ ${t.hh}時ごろから雨の可能性（${h.precipitation_probability[i]}%）`;
      }
      break;
    }
  }
  if (!msg) {
    const maxP = Math.max(0, ...h.precipitation_probability.slice(i0, i0 + 7).map((v) => v ?? 0));
    msg = maxP >= 50
      ? `☁ この先6時間：降水確率は最大 ${maxP}% ですが、雨量はほぼ無い見込みです`
      : `☀ この先6時間は雨の心配は小さめです（最大 ${maxP}%）`;
  }
  $('rainSoon').textContent = msg;

  const sr = d.sunrise[0] ? d.sunrise[0].slice(11, 16) : '-';
  const ss = d.sunset[0] ? d.sunset[0].slice(11, 16) : '-';
  const cells = [
    ['湿度', `${r0(c.relative_humidity_2m)}<small>%</small>`],
    ['風', `${r1(c.wind_speed_10m)}<small>m/s</small>`],
    ['風向き', windDir(c.wind_direction_10m)],
    ['今日の雨量', `${r1(d.precipitation_sum[0])}<small>mm</small>`],
    ['UV指数', r0(d.uv_index_max[0])],
    ['日の出・入り', `<small>${sr}<br>${ss}</small>`],
  ];
  $('nowGrid').innerHTML = cells.map(([k, v]) => `<div class="cell"><div class="k">${k}</div><div class="v">${v}</div></div>`).join('');

  // この先12時間
  let strip = '';
  for (let i = i0; i < Math.min(i0 + 13, h.time.length); i++) {
    const t = parseLocal(h.time[i]);
    const ww = wx(h.weather_code[i], h.is_day[i] === 0);
    strip += `<div class="h"><div class="t">${i === i0 ? '今' : t.hh + '時'}</div><div class="i">${ww.icon}</div><div class="tp">${r0(h.temperature_2m[i])}°</div><div class="p">${r0(h.precipitation_probability[i])}%</div></div>`;
  }
  $('nowStrip').innerHTML = strip;

  // 1時間ごと（48時間）
  let html = '', lastDay = '';
  for (let i = i0; i < Math.min(i0 + 48, h.time.length); i++) {
    const t = parseLocal(h.time[i]);
    const dayKey = `${t.m}/${t.d}`;
    if (dayKey !== lastDay) {
      if (lastDay) html += '</div>';
      html += `<div class="day">${t.m}月${t.d}日（${DOW[t.dow]}）</div><div class="hhead"><span>時刻</span><span></span><span>天気</span><span>気温</span><span>降水</span><span>風</span></div><div>`;
      lastDay = dayKey;
    }
    const ww = wx(h.weather_code[i], h.is_day[i] === 0);
    const prob = h.precipitation_probability[i] ?? 0;
    const mm = h.precipitation[i] ?? 0;
    html += `<div class="hrow${prob >= 50 || mm >= 0.5 ? ' rainy' : ''}"><span class="t">${t.hh}時</span><span class="i">${ww.icon}</span><span class="w">${ww.label}</span><span class="tp">${r0(h.temperature_2m[i])}°</span><span class="p">${prob}%${mm >= 0.1 ? `<br><small>${r1(mm)}mm</small>` : ''}</span><span class="wd">${r1(h.wind_speed_10m[i])}m</span></div>`;
  }
  $('hourlyList').innerHTML = html + (lastDay ? '</div>' : '');

  // 7日間
  const days = Math.min(7, d.time.length);
  const tmin = Math.min(...d.temperature_2m_min.slice(0, days));
  const tmax = Math.max(...d.temperature_2m_max.slice(0, days));
  const span = Math.max(1, tmax - tmin);
  let wk = '';
  for (let i = 0; i < days; i++) {
    const t = parseLocal(d.time[i]);
    const ww = wx(d.weather_code[i], false);
    const cls = t.dow === 0 ? 'sun' : t.dow === 6 ? 'sat' : '';
    const label = i === 0 ? '今日' : i === 1 ? '明日' : `${DOW[t.dow]}曜`;
    const left = ((d.temperature_2m_min[i] - tmin) / span) * 100;
    const width = ((d.temperature_2m_max[i] - d.temperature_2m_min[i]) / span) * 100;
    const mm = d.precipitation_sum[i] ?? 0;
    wk += `<div class="wrow"><div class="d ${cls}">${label}<small>${t.m}/${t.d}</small></div><div class="i">${ww.icon}</div><div class="w">${ww.label}<small>☂ ${r0(d.precipitation_probability_max[i])}%${mm >= 0.1 ? ` ・ ${r1(mm)}mm` : ''}</small></div><div class="tmp"><span class="hi">${r0(d.temperature_2m_max[i])}°</span><span class="lo">${r0(d.temperature_2m_min[i])}°</span></div><div class="bar"><i style="left:${left.toFixed(1)}%;width:${Math.max(4, width).toFixed(1)}%"></i></div></div>`;
  }
  $('weekList').innerHTML = wk;
}

function renderWarnings() {
  const box = $('warnings');
  const w = state.warnings;
  if (!w) { box.hidden = true; return; }
  box.hidden = false;
  if (w.outside) { box.innerHTML = '<div class="warn-none">この地点は気象庁の警報・注意報の対象外です（国外など）。</div>'; return; }
  if (w.error) { box.innerHTML = `<div class="warn-none">警報・注意報を取得できませんでした。<a href="https://www.jma.go.jp/bosai/warning/" target="_blank" rel="noopener">気象庁で確認</a></div>`; return; }
  const link = `https://www.jma.go.jp/bosai/warning/#area_type=class20s&area_code=${w.area.code}&lang=ja`;
  const when = w.reportDatetime ? new Date(w.reportDatetime) : null;
  const whenTxt = when ? `${when.getMonth() + 1}/${when.getDate()} ${pad(when.getHours())}:${pad(when.getMinutes())} 気象庁発表` : '';
  if (!w.list.length) {
    box.innerHTML = `<div class="warn-none">${esc(w.area.name)}：警報・注意報は出ていません（${whenTxt}）<a href="${link}" target="_blank" rel="noopener">詳細</a></div>`;
    return;
  }
  box.innerHTML = w.list.map((k) =>
    `<a class="warn lv${k.level / 10}" href="${link}" target="_blank" rel="noopener"><div><b>${esc(k.name)}</b><small>${esc(w.area.name)}・${esc(k.status)}・${whenTxt}</small></div><span class="go">›</span></a>`
  ).join('');
}

function renderHeader() {
  const p = currentPlace();
  $('placeName').textContent = p ? p.name : '地点を選ぶ';
  if (state.fetchedAt) {
    const t = new Date(state.fetchedAt);
    $('updated').textContent = `${pad(t.getHours())}:${pad(t.getMinutes())} 更新`;
  } else $('updated').textContent = '';
}

function showMessage(html) {
  const m = $('message');
  if (!html) { m.hidden = true; m.innerHTML = ''; return; }
  m.hidden = false; m.innerHTML = html;
}

/* ---------- 読み込み ---------- */
let loading = false;
async function refresh(force = false) {
  const p = currentPlace();
  renderHeader();
  if (!p) {
    showMessage('はじめに地点を選んでください。<br><button class="geo-btn" id="firstPick">📍 地点を選ぶ</button>');
    $('firstPick').onclick = openPlaces;
    return;
  }
  if (loading) return;
  if (!force && state.forecast && Date.now() - state.fetchedAt < STALE_MS && state.forecastFor === p.id) return;
  loading = true;
  $('refreshBtn').classList.add('spin');
  try {
    if (p.geo) await updateGeo(p).catch(() => {});
    const [fc, wr] = await Promise.allSettled([fetchForecast(p), fetchWarnings(p)]);
    if (fc.status === 'fulfilled') {
      state.forecast = fc.value; state.forecastFor = p.id; state.fetchedAt = Date.now();
      store.set('cache', { id: p.id, at: state.fetchedAt, forecast: fc.value });
      showMessage('');
    } else {
      showMessage(`予報を取得できませんでした（${esc(fc.reason && fc.reason.message || '通信エラー')}）。${state.forecast ? '前回の内容を表示しています。' : ''}`);
    }
    state.warnings = wr.status === 'fulfilled' ? wr.value : { error: true };
    renderHeader(); renderForecast(); renderWarnings();
    if (state.view === 'radar') radar.center(p);
  } finally {
    loading = false;
    $('refreshBtn').classList.remove('spin');
  }
}

function getPosition() {
  return new Promise((resolve, reject) => {
    if (!navigator.geolocation) { reject(new Error('この端末では現在地を使えません')); return; }
    navigator.geolocation.getCurrentPosition(
      (pos) => resolve({ lat: pos.coords.latitude, lon: pos.coords.longitude }),
      (err) => reject(new Error(err.code === 1 ? '位置情報の利用が許可されていません' : '現在地を取得できませんでした')),
      { enableHighAccuracy: false, timeout: 12000, maximumAge: 10 * 60 * 1000 }
    );
  });
}
async function updateGeo(p) {
  const pos = await getPosition();
  p.lat = pos.lat; p.lon = pos.lon;
  try {
    const rev = await getJSON(`https://mreversegeocoder.gsi.go.jp/reverse-geocoder/LonLatToAddress?lat=${pos.lat}&lon=${pos.lon}`);
    const jma = await resolveJma(p);
    p.name = jma ? `現在地（${jma.name}${rev.results && rev.results.lv01Nm ? ' ' + rev.results.lv01Nm : ''}）` : '現在地';
  } catch (e) { p.name = '現在地'; }
  savePlaces();
}

/* ---------- 地点の管理 ---------- */
function savePlaces() { store.set('places', state.places); store.set('currentId', state.currentId); }
function selectPlace(id) {
  state.currentId = id; savePlaces();
  state.forecast = null; state.warnings = null; state.fetchedAt = 0;
  $('placeDlg').close();
  refresh(true);
}
function renderPlaceList() {
  const ul = $('placeList');
  if (!state.places.length) { ul.innerHTML = '<li class="empty">まだ地点がありません。現在地を使うか、下で検索して追加してください。</li>'; return; }
  const cur = currentPlace();
  ul.innerHTML = state.places.map((p, i) => `<li class="${cur && p.id === cur.id ? 'current' : ''}">
    <button class="pick" data-id="${p.id}">${p.geo ? '📍 ' : ''}${esc(p.name)}</button>
    <button class="mini" data-up="${i}" title="上へ" aria-label="上へ" ${i === 0 ? 'disabled' : ''}>↑</button>
    <button class="mini" data-del="${p.id}" title="削除" aria-label="削除">🗑</button></li>`).join('');
}
function openPlaces() {
  renderPlaceList();
  $('searchResults').innerHTML = '';
  $('placeDlg').showModal();
}
async function searchPlaces(q) {
  const out = $('searchResults');
  out.innerHTML = '<li class="empty">検索中…</li>';
  try {
    const res = await getJSON('https://msearch.gsi.go.jp/address-search/AddressSearch?q=' + encodeURIComponent(q));
    const seen = new Set();
    const items = (res || []).filter((r) => {
      const k = r.properties.title; if (seen.has(k)) return false; seen.add(k); return true;
    }).slice(0, 12);
    if (!items.length) { out.innerHTML = '<li class="empty">見つかりませんでした。市区町村名（例: 新宿区）や駅名で試してください。</li>'; return; }
    out.innerHTML = items.map((r, i) => `<li><button data-i="${i}">${esc(r.properties.title)}</button></li>`).join('');
    out.querySelectorAll('button').forEach((b) => {
      b.onclick = () => {
        const r = items[Number(b.dataset.i)];
        const [lon, lat] = r.geometry.coordinates;
        const name = r.properties.title.replace(/^(東京都|北海道|(?:京都|大阪)府|.{2,3}県)(?=.)/, '');
        const p = { id: 'p' + Date.now().toString(36), name, lat, lon };
        state.places.push(p);
        selectPlace(p.id);
      };
    });
  } catch (e) {
    out.innerHTML = '<li class="empty">検索できませんでした。通信状態を確かめてください。</li>';
  }
}

/* ---------- 雨雲レーダー（気象庁 降水ナウキャスト） ---------- */
/* 気象庁の雨雲タイルは偶数ズーム（4・6・8・10）にしか無い。
   奇数ズームでは1つ下のズームのタイルを2倍の大きさで並べる */
const EvenZoomTileLayer = window.L ? L.TileLayer.extend({
  getTileSize() {
    const s = L.TileLayer.prototype.getTileSize.call(this);
    return this._tileZoom !== undefined && this._tileZoom % 2 === 1 ? s.multiplyBy(2) : s;
  },
  _getZoomForUrl() {
    const z = L.TileLayer.prototype._getZoomForUrl.call(this);
    return z % 2 === 1 ? z - 1 : z;
  },
}) : null;

const radar = {
  map: null, layers: {}, frames: [], idx: 0, timer: null, marker: null, loadedAt: 0,
  init() {
    if (this.map || !window.L) return;
    this.map = L.map('map', { zoomControl: true, attributionControl: true, minZoom: 4, maxZoom: 13 });
    L.tileLayer('https://cyberjapandata.gsi.go.jp/xyz/pale/{z}/{x}/{y}.png', {
      maxZoom: 13, maxNativeZoom: 18,
      attribution: '<a href="https://maps.gsi.go.jp/development/ichiran.html" target="_blank" rel="noopener">国土地理院</a> | 雨雲: <a href="https://www.jma.go.jp/bosai/nowc/" target="_blank" rel="noopener">気象庁</a>',
    }).addTo(this.map);
    const p = currentPlace();
    this.map.setView(p ? [p.lat, p.lon] : [35.68, 139.76], 9);
    $('radarSlider').addEventListener('input', (e) => { this.stop(); this.show(Number(e.target.value)); });
    $('radarPlay').addEventListener('click', () => (this.timer ? this.stop() : this.play()));
  },
  center(p) {
    if (!this.map || !p) return;
    this.map.setView([p.lat, p.lon], Math.max(this.map.getZoom(), 8));
    if (this.marker) this.marker.setLatLng([p.lat, p.lon]);
    else this.marker = L.circleMarker([p.lat, p.lon], { radius: 6, color: '#fff', weight: 2, fillColor: '#2f6fd6', fillOpacity: 1 }).addTo(this.map);
  },
  async load() {
    if (Date.now() - this.loadedAt < 4 * 60 * 1000 && this.frames.length) return;
    try {
      const [past, fut] = await Promise.all([
        getJSON('https://www.jma.go.jp/bosai/jmatile/data/nowc/targetTimes_N1.json'),
        getJSON('https://www.jma.go.jp/bosai/jmatile/data/nowc/targetTimes_N2.json'),
      ]);
      const pastF = past.filter((t) => t.elements.includes('hrpns')).sort((a, b) => a.validtime.localeCompare(b.validtime)).slice(-13);
      const latest = pastF[pastF.length - 1];
      const futF = fut.filter((t) => t.elements.includes('hrpns') && t.validtime > latest.validtime)
        .sort((a, b) => a.validtime.localeCompare(b.validtime)).filter((_, i) => i % 2 === 1); // 10分おき
      Object.values(this.layers).forEach((l) => this.map.removeLayer(l));
      this.layers = {};
      this.frames = [...pastF.map((t) => ({ ...t, future: false })), ...futF.map((t) => ({ ...t, future: true }))];
      this.nowIdx = pastF.length - 1;
      this.loadedAt = Date.now();
      const s = $('radarSlider');
      s.max = String(this.frames.length - 1);
      this.show(this.nowIdx);
    } catch (e) {
      $('radarTime').textContent = '取得失敗';
    }
  },
  layer(f) {
    const key = f.basetime + f.validtime;
    if (!this.layers[key]) {
      this.layers[key] = new EvenZoomTileLayer(`https://www.jma.go.jp/bosai/jmatile/data/nowc/${f.basetime}/none/${f.validtime}/surf/hrpns/{z}/{x}/{y}.png`, {
        opacity: 0, maxNativeZoom: 10, minNativeZoom: 4, maxZoom: 13, zIndex: 5,
      }).addTo(this.map);
    }
    return this.layers[key];
  },
  show(i) {
    if (!this.frames.length) return;
    this.idx = i;
    const f = this.frames[i];
    Object.values(this.layers).forEach((l) => l.setOpacity(0));
    this.layer(f).setOpacity(0.75);
    const nxt = this.frames[i + 1]; if (nxt) this.layer(nxt); // 先読み
    const v = f.validtime; // UTC YYYYMMDDhhmmss
    const dt = new Date(Date.UTC(+v.slice(0, 4), +v.slice(4, 6) - 1, +v.slice(6, 8), +v.slice(8, 10), +v.slice(10, 12)));
    const tt = dt.toLocaleTimeString('ja-JP', { hour: '2-digit', minute: '2-digit', timeZone: 'Asia/Tokyo' });
    const el = $('radarTime');
    el.textContent = i === this.nowIdx ? `${tt} 現在` : f.future ? `${tt} 予測` : tt;
    el.classList.toggle('future', !!f.future);
    $('radarSlider').value = String(i);
  },
  play() {
    $('radarPlay').textContent = '❚❚'; $('radarPlay').setAttribute('aria-label', '一時停止');
    let i = this.idx >= this.frames.length - 1 ? 0 : this.idx;
    this.timer = setInterval(() => {
      i = i >= this.frames.length - 1 ? 0 : i + 1;
      this.show(i);
    }, 700);
  },
  stop() {
    clearInterval(this.timer); this.timer = null;
    $('radarPlay').textContent = '▶'; $('radarPlay').setAttribute('aria-label', '再生');
  },
};

/* ---------- 画面切り替え ---------- */
function setView(v) {
  state.view = v; store.set('view', v);
  document.querySelectorAll('.view').forEach((s) => s.classList.toggle('active', s.id === 'view-' + v));
  document.querySelectorAll('.tabs button').forEach((b) => b.classList.toggle('active', b.dataset.view === v));
  $('warnings').style.display = v === 'radar' ? 'none' : '';
  if (v === 'radar') {
    radar.init();
    setTimeout(() => { if (radar.map) { radar.map.invalidateSize(); radar.center(currentPlace()); radar.load(); } }, 50);
  } else radar.stop();
  window.scrollTo(0, 0);
}

/* ---------- 起動 ---------- */
function boot() {
  document.querySelectorAll('.tabs button').forEach((b) => b.addEventListener('click', () => setView(b.dataset.view)));
  $('placeBtn').addEventListener('click', openPlaces);
  $('placeClose').addEventListener('click', () => $('placeDlg').close());
  $('refreshBtn').addEventListener('click', () => { refresh(true); if (state.view === 'radar') { radar.loadedAt = 0; radar.load(); } });
  $('searchForm').addEventListener('submit', (e) => { e.preventDefault(); const q = $('searchInput').value.trim(); if (q) searchPlaces(q); });
  $('useGeo').addEventListener('click', async () => {
    const btn = $('useGeo'); btn.disabled = true; btn.textContent = '📍 現在地を取得中…';
    try {
      let p = state.places.find((x) => x.geo);
      if (!p) { p = { id: 'geo', name: '現在地', geo: true, lat: 0, lon: 0 }; state.places.unshift(p); }
      await updateGeo(p);
      selectPlace(p.id);
    } catch (e) {
      state.places = state.places.filter((x) => !(x.geo && x.lat === 0 && x.lon === 0));
      alert(e.message + '。検索で地点を追加することもできます。');
    } finally { btn.disabled = false; btn.textContent = '📍 現在地を使う'; }
  });
  $('placeList').addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    if (b.dataset.id) selectPlace(b.dataset.id);
    else if (b.dataset.del) {
      const p = state.places.find((x) => x.id === b.dataset.del);
      if (p && confirm(`「${p.name}」を削除しますか？`)) {
        state.places = state.places.filter((x) => x.id !== p.id);
        if (state.currentId === p.id) { state.currentId = state.places[0] ? state.places[0].id : null; state.forecast = null; state.warnings = null; }
        savePlaces(); renderPlaceList(); refresh(true);
      }
    } else if (b.dataset.up) {
      const i = Number(b.dataset.up);
      [state.places[i - 1], state.places[i]] = [state.places[i], state.places[i - 1]];
      savePlaces(); renderPlaceList();
    }
  });
  $('shareBtn').addEventListener('click', async () => {
    const url = location.href.split('#')[0].split('?')[0];
    const data = { title: 'そらよみ', text: '登録不要・広告なしの天気予報アプリ', url };
    try {
      if (navigator.share) await navigator.share(data);
      else { await navigator.clipboard.writeText(url); alert('アドレスをコピーしました:\n' + url); }
    } catch (e) { /* 取り消し */ }
  });
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') refresh(false); });

  // 前回の内容を先に出す（オフライン時も見られる）
  const cache = store.get('cache', null);
  const p = currentPlace();
  if (cache && p && cache.id === p.id) {
    state.forecast = cache.forecast; state.forecastFor = p.id; state.fetchedAt = cache.at;
    renderForecast();
  }
  setView(['now', 'hourly', 'week', 'radar'].includes(state.view) ? state.view : 'now');
  refresh(true);

  if ('serviceWorker' in navigator && location.protocol !== 'file:') {
    navigator.serviceWorker.register('sw.js').catch(() => {});
  }
}
boot();
