/*
 * Vellum read-cache service worker (ADR 0015 phase 1).
 *
 * A service worker served from a static `public/` file cannot import bare specifiers, so this is a self-contained
 * network-first read cache over the same safe, idempotent GET endpoints as `@emf-vellum/client`'s `installReadCache` /
 * `READ_ENDPOINT_PATTERNS` — kept in lock-step with that module. A bundler-built worker can instead do
 * `import { installReadCache } from "@emf-vellum/client"; installReadCache(self);` and drop this file.
 *
 * Fresh always wins: every matched request hits the network first and a successful response is cached; only when the
 * network fails does the cache answer, so a reload during a blip still shows the last-known catalog / history /
 * metadata. Mutations, auth, the SSE version-event stream, and the presence socket are never intercepted.
 */
const READ_CACHE_NAME = "vellum-read-cache-v1";
const READ_CACHE_PREFIX = "vellum-read-cache";
const READ_CACHE_CLEAR_MESSAGE = "vellum-read-cache:clear";

const SEG = "[^/]+";
const READ_ENDPOINT_PATTERNS = [
  /^\/projects$/,
  new RegExp(`^/projects/${SEG}/head$`),
  new RegExp(`^/projects/${SEG}/branches$`),
  new RegExp(`^/projects/${SEG}/contentType$`),
  new RegExp(`^/projects/${SEG}/metamodel$`),
  new RegExp(`^/projects/${SEG}/history$`),
  new RegExp(`^/projects/${SEG}/checkout$`),
  new RegExp(`^/projects/${SEG}/checkoutVersion$`),
  new RegExp(`^/projects/${SEG}/changes$`),
  new RegExp(`^/projects/${SEG}/acl$`),
];

function isCacheableReadRequest(request) {
  if (request.method !== "GET") return false;
  if ((request.headers.get("Accept") || "").includes("text/event-stream")) return false;
  let path;
  try {
    path = new URL(request.url).pathname;
  } catch {
    return false;
  }
  return READ_ENDPOINT_PATTERNS.some((pattern) => pattern.test(path));
}

async function readCacheRespond(request) {
  try {
    const response = await fetch(request);
    if (response.ok) {
      const cache = await caches.open(READ_CACHE_NAME);
      await cache.put(request, response.clone());
    }
    return response;
  } catch (networkError) {
    const cache = await caches.open(READ_CACHE_NAME);
    const cached = await cache.match(request);
    if (cached) return cached;
    throw networkError;
  }
}

self.addEventListener("install", () => self.skipWaiting());

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((names) =>
        Promise.all(
          names.filter((name) => name.startsWith(READ_CACHE_PREFIX) && name !== READ_CACHE_NAME).map((name) => caches.delete(name)),
        ),
      )
      .then(() => self.clients.claim()),
  );
});

self.addEventListener("fetch", (event) => {
  if (isCacheableReadRequest(event.request)) {
    event.respondWith(readCacheRespond(event.request));
  }
});

self.addEventListener("message", (event) => {
  if (event.data && event.data.type === READ_CACHE_CLEAR_MESSAGE) {
    event.waitUntil(caches.delete(READ_CACHE_NAME));
  }
});
