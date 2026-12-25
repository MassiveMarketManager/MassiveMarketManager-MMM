// Hands the browser's own things to session.js. Together with the theme and the sidebar this is the only
// file that may touch the browser's storage and cookies (eslint.config.js).
import { createRequest } from "./apiClient.js"
import { createSession } from "./session.js"

const CSRF_COOKIE = /(?:^|; )__Host-mmm_csrf=([A-Za-z0-9_-]{43})(?:;|$)/

export const session = createSession({
  request: createRequest({
    fetch: (url, options) => window.fetch(url, options),
    pageUrl: window.location.href,
    // In production the frontend is served by the backend (same origin), so this should be empty.
    // Leave it empty in local dev too: the Vite proxy keeps the API on the page's origin, and the
    // login cookies would not work across origins.
    baseUrl: import.meta.env.VITE_API_BASE_URL ?? "",
  }),
  storage: localStorage,
  locks: navigator.locks,
  readCsrf: () => document.cookie.match(CSRF_COOKIE)?.[1] ?? null,
  now: () => Date.now(),
  setTimer: (task, ms) => window.setTimeout(task, ms),
  clearTimer: (id) => window.clearTimeout(id),
  reload: () => window.location.reload(),
})

const { request } = session

export const apiClient = {
  get: (path, opts) => request(path, { ...opts, method: "GET" }),
  post: (path, body, opts) => request(path, { ...opts, method: "POST", body }),
  put: (path, body, opts) => request(path, { ...opts, method: "PUT", body }),
  patch: (path, body, opts) => request(path, { ...opts, method: "PATCH", body }),
  delete: (path, opts) => request(path, { ...opts, method: "DELETE" }),
}

let mouse = null

function mouseMoved({ screenX, screenY }) {
  const position = `${screenX},${screenY}`
  // Browsers also send this event when the page changes under a resting mouse. That is not activity.
  if (mouse !== null && mouse !== position) session.activity()
  mouse = position
}

// In the capture phase, so that no dialog or menu can keep an event for itself.
const listening = { capture: true, passive: true }
window.addEventListener("mousemove", mouseMoved, listening)
for (const type of ["mousedown", "wheel", "keydown", "touchstart", "touchmove"]) {
  window.addEventListener(type, session.activity, listening)
}

// Timers stand still while the computer sleeps or the page is in the back/forward cache.
window.addEventListener("pageshow", session.check)
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible") session.check()
})
window.addEventListener("storage", ({ key, newValue }) => session.storageChanged(key, newValue))

session.start()
