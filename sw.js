/* そらよみ サービスワーカー: アプリ本体だけを保存する（予報データは保存しない） */
const CACHE = 'sorayomi-v1.8.0-cats';
const SHELL = [
  './', './index.html', './style.css', './cat.js', './radar-forecast.js', './app.js', './manifest.webmanifest',
  './icons/icon.svg', './icons/icon-192.png', './icons/icon-512.png',
  './cats/cat-sunny.webp', './cats/cat-cloudy.webp', './cats/cat-rain.webp', './cats/cat-snow.webp',
  './cats/cat-storm.webp', './cats/cat-hot.webp', './cats/cat-cold.webp', './cats/cat-night.webp',
];
const LEAFLET = [
  'https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.min.css',
  'https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.min.js',
];
const shellUrls = SHELL.map((path) => new URL(path, self.registration.scope).href);

self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k.startsWith('sorayomi-v') && k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET') return;
  url.search = '';
  const isShell = shellUrls.includes(url.href) || LEAFLET.includes(url.href);
  if (!isShell) return; // 天気・警報・地図は常にネットから
  // 自分のファイルは「ネット優先・だめなら保存分」。更新がすぐ届くようにする
  const network = fetch(e.request);
  e.waitUntil(network.then((res) => {
    if (!res.ok && res.type !== 'opaque') return;
    const copy = res.clone();
    return caches.open(CACHE).then((cache) => cache.put(url.href, copy));
  }).catch(() => {}));
  const saved = async () => {
    const cache = await caches.open(CACHE);
    return cache.match(url.href);
  };
  e.respondWith(network.then(
    async (response) => response.status >= 500 ? (await saved()) ?? response : response,
    async () => (await saved()) ?? Response.error(),
  ));
});
