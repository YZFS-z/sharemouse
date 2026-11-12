/* ShareMouse 网页端 Service Worker：网络优先，离线回退缓存
   带查询串的页面（二维码里的 token）不进缓存，免得换二维码后拿到旧页面。 */
const CACHE = 'sharemouse-webpad-v1';

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));

self.addEventListener('fetch', (e) => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;
  if (url.pathname.startsWith('/api/') || url.pathname === '/ws') return;
  if (url.search) return;   // 带 token 的页面不缓存

  e.respondWith(
    fetch(req).then((res) => {
      if (res && res.status === 200 && res.type === 'basic') {
        const copy = res.clone();
        caches.open(CACHE).then((c) => c.put(req, copy)).catch(() => {});
      }
      return res;
    }).catch(() => caches.match(req).then((r) => r || new Response(
      '离线：请先连着电脑打开一次页面', { status: 503, headers: { 'Content-Type': 'text/plain; charset=utf-8' } })))
  );
});
