const CACHE_NAME = 'transfer-v1';
const ASSETS = [
    '/',
    '/assets/index.html',
    '/assets/style.css',
    '/assets/script.js',
    '/assets/manifest.json'
];

self.addEventListener('install', (event) => {
    event.waitUntil(
        caches.open(CACHE_NAME).then((cache) => {
            return cache.addAll(ASSETS);
        })
    );
});

self.addEventListener('fetch', (event) => {
    event.respondWith(
        caches.match(event.request).then((response) => {
            return response || fetch(event.request);
        })
    );
});
