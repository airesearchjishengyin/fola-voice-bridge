// Minimal pass-through Service Worker for PWA installability.
// Never caches /ws, /api, or audio streams so live voice stays fresh.
self.addEventListener("install", () => {
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(self.clients.claim());
});

self.addEventListener("fetch", () => {
  // Always let the network handle requests directly.
});
