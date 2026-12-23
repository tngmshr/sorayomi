/* そらよみ サービスワーカー: アプリ本体だけを保存する（予報データは保存しない） */
const CACHE = 'sorayomi-v1.13.0';
const SHELL = [
  './', './index.html', './style.css', './cat.js', './radar-forecast.js', './app.js', './manifest.webmanifest',
  './vendor/leaflet/leaflet.css', './vendor/leaflet/leaflet.js',
  './icons/icon.svg', './icons/icon-192.png', './icons/icon-512.png',
  './cats/cat-sunny.webp', './cats/cat-cloudy.webp', './cats/cat-rain.webp', './cats/cat-snow.webp',
  './cats/cat-storm.webp', './cats/cat-hot.webp', './cats/cat-cold.webp', './cats/cat-night.webp',
];
const shellUrls = SHELL.map((path) => new URL(path, self.registration.scope).href);
// 電波が弱いときに白い画面のまま待たせない。
const PAGE_WAIT_MS = 4000;
const PART_WAIT_MS = 8000;
// 保存分の画面で開いたページ。部品も保存分でそろえ、新旧の版が混ざらないようにする。
const savedPages = new Set();

self.addEventListener('install', (e) => {
  // ブラウザの一時保存に残る古いファイルを避け、同じ版をひとそろいで保存する。
  e.waitUntil(caches.open(CACHE)
    .then((c) => c.addAll(shellUrls.map((url) => new Request(url, { cache: 'reload' }))))
    .then(() => self.skipWaiting()));
});

self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k.startsWith('sorayomi-v') && k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (e) => {
  if (e.request.method !== 'GET') return;
  const url = new URL(e.request.url);
  url.search = '';
  url.hash = '';
  if (!shellUrls.includes(url.href)) return; // 天気・警報・地図は常にネットから
  e.respondWith(respond(e, url.href));
});

// 「ネット優先・だめなら保存分」。更新がすぐ届くようにする。
async function respond(e, href) {
  const page = e.request.mode === 'navigate';
  const saved = async () => (await caches.open(CACHE)).match(href);
  if (!page && savedPages.has(e.clientId)) {
    const part = await saved();
    if (part) return part;
  }
  // ページ移動のリクエストは設定を変えられないため、アドレスから取り直す。
  const network = fetch(page ? href : e.request, { cache: 'no-cache' });
  let timer;
  const wait = new Promise((resolve) => { timer = setTimeout(resolve, page ? PAGE_WAIT_MS : PART_WAIT_MS); });
  let response, failed = false;
  try { response = await Promise.race([network, wait]); } catch { failed = true; }
  clearTimeout(timer);
  if (response && response.status < 500) return response;
  const copy = await saved();
  if (copy) {
    if (page && e.resultingClientId) savedPages.add(e.resultingClientId);
    network.catch(() => {});
    return copy;
  }
  if (response) return response;
  return failed ? Response.error() : network.catch(() => Response.error());
}
