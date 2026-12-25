// The real components, rendered to text: what is shown while the session is in which state.
import assert from "node:assert/strict"
import { after, before, test } from "node:test"
import { fileURLToPath } from "node:url"
import { createServer } from "vite"
import { ANNA, HOUR, LOGOUT, MINUTE, REFRESH, SECOND, createWorld } from "./world.js"

const FORM = "Welcome back"
const DATA = "the data"
const CSRF = "c".repeat(43)

let vite, renderPage
const fetched = []
const listeners = []
const lockNames = []
let clock = Date.now()
let reply = () => new Response("{}", { status: 401 })

/** Just enough of a browser for the modules to load. */
function pretendBrowser() {
  const nothing = () => {}
  const listen = (type, listener) => listeners.push({ type, listener })
  const element = () => ({ appendChild: nothing, setAttribute: nothing })
  const document = {
    cookie: `sidebar_state=true; __Host-mmm_csrf=${CSRF}`,
    visibilityState: "visible",
    addEventListener: listen,
    createElement: element,
    createTextNode: nothing,
    head: element(),
    documentElement: { getAttribute: () => "ltr" },
  }
  const window = {
    document,
    location: { href: "https://mmm.example/" },
    addEventListener: listen,
    matchMedia: () => ({ matches: false, addEventListener: nothing, removeEventListener: nothing }),
    setTimeout: () => 0,
    clearTimeout: nothing,
    fetch: async (url, options) => {
      fetched.push({ url, ...options })
      return reply()
    },
  }
  const stored = new Map()
  const localStorage = {
    getItem: (key) => stored.get(key) ?? null,
    setItem: (key, value) => stored.set(key, value),
    removeItem: (key) => stored.delete(key),
  }
  const navigator = {
    userAgent: "",
    platform: "",
    locks: {
      request: async (name, options, task) => {
        lockNames.push(name)
        return task()
      },
    },
  }
  for (const [name, value] of Object.entries({ document, window, localStorage, navigator })) {
    Object.defineProperty(globalThis, name, { value, configurable: true })
  }
}

before(async () => {
  vite = await createServer({
    root: fileURLToPath(new URL("..", import.meta.url)),
    server: { middlewareMode: true, ws: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    appType: "custom",
    logLevel: "error",
  })
  pretendBrowser()
  renderPage = (await vite.ssrLoadModule("/test/renderPage.jsx")).renderPage
})

after(() => vite?.close())

function assertPage(tab, url, { shows, hides = [] }) {
  const html = renderPage(tab.session, url)
  for (const text of shows) assert.ok(html.includes(text), `${url} does not show "${text}": ${html}`)
  for (const text of hides) assert.ok(!html.includes(text), `${url} shows "${text}"`)
}

function assertBothPages(tab, expected) {
  assertPage(tab, "/dashboard", expected)
  assertPage(tab, "/auth/sign-in", expected)
}

test("the real page: loading it with the cookie sends one refresh, which survives a reload", () => {
  assert.equal(fetched.length, 1)
  const [sent] = fetched
  assert.equal(sent.url, "https://mmm.example/api/auth/session/refresh")
  assert.equal(sent.method, "POST")
  assert.equal(sent.keepalive, true)
  assert.equal(sent.headers["X-CSRF-Token"], CSRF)
  assert.equal(sent.body, '{"inactiveSeconds":3600}')
  assert.deepEqual(lockNames, ["mmm_session"])
})

function fire(type, event = {}) {
  const found = listeners.filter((entry) => entry.type === type)
  assert.ok(found.length > 0, `nobody listens to ${type}`)
  found.forEach(({ listener }) => listener(event))
}

// The cookie disappears while the page shows data: whatever makes the session compare ends it.
for (const [what, happen, ends = true] of [
  ["pageshow", () => fire("pageshow")],
  ["the page becomes visible", () => fire("visibilitychange")],
  ["the page is hidden", () => {
    document.visibilityState = "hidden"
    fire("visibilitychange")
    document.visibilityState = "visible"
  }, false],
  ["another tab writes a note", () => fire("storage", { key: "mmm_last_activity", newValue: "1" })],
  ["a key", () => fire("keydown")],
  ["a touch", () => fire("touchstart")],
  ["the mouse moves", () => {
    fire("mousemove", { screenX: 1, screenY: 1 })
    fire("mousemove", { screenX: 1, screenY: 2 })
  }],
  ["the page moves under a resting mouse", () => {
    fire("mousemove", { screenX: 1, screenY: 2 })
    fire("mousemove", { screenX: 1, screenY: 2 })
  }, false],
]) {
  test(`the real page: ${what} ${ends ? "makes" : "does not make"} the session compare`, async (t) => {
    // Activity counts once per second, and these tests take less.
    clock += MINUTE
    t.mock.method(Date, "now", () => clock)
    const { session } = await vite.ssrLoadModule("/src/lib/browserSession.js")
    const { cookie } = document
    reply = () => Response.json({ accessToken: "x", user: ANNA, expiresIn: 900, sessionEndsIn: 14400 })
    await session.restore()
    assert.equal(session.getState().phase, "signedIn")
    document.cookie = ""
    happen()
    const { phase } = session.getState()
    document.cookie = cookie
    assert.equal(phase, ends ? "signedOut" : "signedIn")
  })
}

test("start with the cookie: no sign-in form before the answer", async () => {
  const world = createWorld()
  const before = await world.signedIn()
  before.close()
  world.endSessionsOf(ANNA)
  const answer = world.hold(REFRESH)
  const tab = world.openTab()
  await world.settle()
  assertBothPages(tab, { shows: ["Loading"], hides: [FORM, DATA] })
  answer()
  await world.settle()
  assertPage(tab, "/auth/sign-in", { shows: [FORM] })
  assertPage(tab, "/dashboard", { shows: [], hides: [DATA] })
})

test("an hour without activity: neither data nor sign-in form before the answer", async () => {
  const world = createWorld()
  const tab = await world.signedIn()
  await world.pass(59 * MINUTE)
  assertPage(tab, "/dashboard", { shows: [DATA], hides: [FORM] })
  const answer = world.hold(REFRESH)
  await world.pass(MINUTE)
  assertBothPages(tab, { shows: ["Loading"], hides: [FORM, DATA] })
  answer()
  await world.settle()
  assertPage(tab, "/auth/sign-in", { shows: [FORM] })
})

test("the server cannot be reached at the start: try again, no sign-in form", async () => {
  const world = createWorld()
  const before = await world.signedIn()
  before.close()
  world.plan(REFRESH, "offline")
  const tab = world.openTab()
  await world.settle()
  assertBothPages(tab, {
    shows: ["Could not load your account", "We could not check whether you are still signed in", "Try again"],
    hides: [FORM, DATA],
  })
})

test("the server never answers at the start: says so and offers to sign out", async () => {
  const world = createWorld()
  const before = await world.signedIn()
  before.close()
  world.hold(REFRESH)
  const tab = world.openTab()
  await world.pass(14 * SECOND)
  assertBothPages(tab, { shows: ["Loading"], hides: ["longer than usual", "Sign out", FORM, DATA] })
  await world.pass(2 * SECOND)
  assertBothPages(tab, { shows: ["longer than usual", "Sign out"], hides: [FORM, DATA] })
})

test("after two 409s: restoring", async () => {
  const world = createWorld()
  const before = await world.signedIn()
  before.close()
  world.plan(REFRESH, 409)
  world.plan(REFRESH, 409)
  const tab = world.openTab()
  await world.pass(SECOND)
  assertBothPages(tab, { shows: ["Restoring your session"], hides: [FORM, DATA] })
})

test("the warning before the end of the four hours", async () => {
  const world = createWorld()
  const tab = await world.signedIn()
  await world.work(tab, 4 * HOUR - 6 * MINUTE)
  // The empty element is there before the text, above dialogs, and an open dialog does not hide it from
  // screen readers.
  assertPage(tab, "/dashboard", { shows: [DATA, 'aria-live="polite"', "z-[60]"], hides: ["Your session ends at"] })
  await world.work(tab, 2 * MINUTE)
  assertPage(tab, "/dashboard", { shows: [DATA, "Your session ends at", "sign in again", 'aria-label="Close"'] })
  tab.session.closeWarning()
  assertPage(tab, "/dashboard", { shows: [DATA], hides: ["Your session ends at"] })
})

test("an unfinished sign-out is shown above the sign-in form", async () => {
  const world = createWorld()
  const tab = await world.signedIn()
  world.plan(LOGOUT, "offline")
  await tab.session.signOut()
  assertPage(tab, "/auth/sign-in", { shows: [FORM, "The server could not be reached"] })
  tab.close()
  world.dropCookies()
  const next = world.openTab()
  await world.settle()
  assertPage(next, "/auth/sign-in", { shows: [FORM, "Other devices may still be signed in"] })
})

test("the server does not answer a sign-out: said above the sign-in form", async () => {
  const world = createWorld()
  const tab = await world.signedIn()
  world.hold(LOGOUT)
  tab.session.signOut()
  await world.pass(2 * SECOND)
  assertPage(tab, "/auth/sign-in", { shows: [FORM, "Signing out is not confirmed yet"] })
})

test("signed in although the last sign-out could not be finished: said on the page until it is closed", async () => {
  const world = createWorld()
  const tab = await world.signedIn()
  world.plan(LOGOUT, "offline")
  world.plan(LOGOUT, "offline")
  await tab.session.signOut()
  await tab.session.signIn(ANNA.email, "secret-password")
  assertPage(tab, "/dashboard", { shows: [DATA, "Other devices may still be signed in"] })
  tab.session.closeNotice()
  assertPage(tab, "/dashboard", { shows: [DATA], hides: ["Other devices may still be signed in"] })
})
