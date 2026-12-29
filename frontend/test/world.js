// A browser with several tabs, its clock and our server, as far as session.js can see them. Time only
// passes when a test says so.
import { createRequest } from "../src/lib/apiClient.js"
import { createSession } from "../src/lib/session.js"

export const SECOND = 1000
export const MINUTE = 60 * SECOND
export const HOUR = 60 * MINUTE

export const REFRESH = "/api/auth/session/refresh"
export const LOGOUT = "/api/auth/session/logout"
export const SIGN_IN = "/api/auth/sign-in"
export const DATA = "/api/data"

export const ANNA = { id: 1, email: "anna@example.com" }
export const BEN = { id: 2, email: "ben@example.com" }

/** Lets everything run that does not wait for time to pass. */
async function settle() {
  for (let i = 0; i < 10; i++) await new Promise((resolve) => setImmediate(resolve))
}

function json(status, body, headers = {}) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json", ...headers } })
}

export function createWorld() {
  let time = Date.UTC(2026, 0, 1, 12) // the real one, which the server knows
  let clockError = 0
  let timers = []
  let ids = 0

  const notes = new Map()
  const written = []
  const tabs = []

  // ---- the server, with the rules of TokenServiceImpl
  let cookies = null // { refresh, csrf, expiresAt }, shared by all tabs
  let cookieDelay = 0
  const cookiesOf = new WeakMap() // what an answer changes them to, once it has arrived
  let alarms = 0
  let full = false
  const sessions = []
  const refreshTokens = new Map()
  const accessTokens = new Map()
  const requests = []
  const planned = []

  const isLive = (s) => !s.ended && time < s.endsAt && time < s.lastActivity + HOUR

  function issue(session) {
    const end = Math.min(time + 15 * MINUTE, session.endsAt, session.lastActivity + HOUR)
    const accessToken = `secret-access-${++ids}`
    const refreshToken = `secret-refresh-${++ids}`
    accessTokens.set(accessToken, { session, end })
    refreshTokens.set(refreshToken, { session, exchangedAt: null })
    const response = json(200, {
      accessToken,
      tokenType: "Bearer",
      expiresIn: Math.floor((end - time) / SECOND),
      sessionEndsIn: Math.floor((session.endsAt - time) / SECOND),
      inactiveAfter: 3600,
      user: session.user,
    })
    const maxAge = Math.max(1, Math.floor((session.endsAt - time) / SECOND)) // like SessionCookies
    cookiesOf.set(response, { refresh: refreshToken, csrf: session.csrf, maxAge })
    return response
  }

  function endAll(user) {
    sessions.filter((s) => s.user === user).forEach((s) => { s.ended = true })
  }

  function answer({ path, headers, body, cookies }) {
    if (path === SIGN_IN) {
      const user = [ANNA, BEN].find((u) => u.email === body.email)
      if (!user) return json(401, { error: "INVALID_CREDENTIALS" })
      const csrf = `${++ids}`.padEnd(43, "c") // different from the first characters on, like the real ones
      const session = { user, csrf, endsAt: time + 4 * HOUR, lastActivity: time, ended: false }
      sessions.push(session)
      return issue(session)
    }
    if (path === REFRESH || path === LOGOUT) {
      if (!cookies || headers["X-CSRF-Token"] !== cookies.csrf) return json(403, {})
      const token = refreshTokens.get(cookies.refresh)
      if (path === LOGOUT) {
        // Unlike everything else also after an hour without activity.
        if (!token.session.ended && time < token.session.endsAt) endAll(token.session.user)
        const response = new Response(null, { status: 204 })
        cookiesOf.set(response, null)
        return response
      }
      const { inactiveSeconds } = body
      if (!Number.isInteger(inactiveSeconds) || inactiveSeconds < 0 || inactiveSeconds > 3600) return json(400, {})
      if (!isLive(token.session)) return json(401, { error: "INVALID_REFRESH_TOKEN" })
      if (token.exchangedAt !== null) {
        if (time - token.exchangedAt <= 10 * SECOND) return json(409, { error: "REFRESH_TOKEN_ALREADY_EXCHANGED" })
        endAll(token.session.user)
        alarms++
        return json(401, { error: "INVALID_REFRESH_TOKEN" })
      }
      token.exchangedAt = time
      token.session.lastActivity = Math.max(token.session.lastActivity, time - inactiveSeconds * SECOND)
      return issue(token.session)
    }
    const access = accessTokens.get(headers.Authorization?.replace("Bearer ", ""))
    if (!access || time >= access.end || !isLive(access.session)) return json(401, {})
    return json(200, { of: access.session.user.email })
  }

  /** What the browser still has, by its own clock. */
  function readCookies() {
    if (cookies && time + clockError >= cookies.expiresAt) cookies = null
    return cookies
  }

  async function fetch(url, options) {
    const sent = {
      path: new URL(url).pathname,
      url,
      ...options,
      body: options.body === undefined ? undefined : JSON.parse(options.body),
      cookies: readCookies(), // the browser adds them when the request leaves
    }
    requests.push(sent)
    const aborted = new Promise((_, reject) => {
      options.signal?.addEventListener("abort", () => reject(options.signal.reason))
    })
    const response = await Promise.race([deal(sent), aborted])
    if (cookiesOf.has(response)) {
      const received = cookiesOf.get(response)
      cookies = received && { ...received, expiresAt: time + clockError + received.maxAge * SECOND + cookieDelay }
    }
    return response
  }

  async function deal(sent) {
    const index = planned.findIndex((plan) => plan.path === sent.path)
    if (index < 0) return answer(sent)
    const [plan] = planned.splice(index, 1)
    return plan.answer(() => answer(sent))
  }

  // ---- Web Locks, one queue for all tabs
  let holder = null
  const queue = []

  function nextInQueue() {
    if (holder || queue.length === 0) return
    const turn = queue.shift()
    holder = turn
    Promise.resolve().then(turn.task).then(turn.resolve, turn.reject).finally(() => release(turn))
  }

  function release(turn) {
    if (holder !== turn) return // its tab was closed, somebody else has it now
    holder = null
    nextInQueue()
  }

  const locksOf = (tab) => ({
    request: (name, { signal }, task) => new Promise((resolve, reject) => {
      const waiting = { tab, task, resolve, reject }
      queue.push(waiting)
      signal.addEventListener("abort", () => {
        const index = queue.indexOf(waiting)
        if (index < 0) return
        queue.splice(index, 1)
        reject(signal.reason)
      })
      nextInQueue()
    }),
  })

  function openTab({ withLocks = true, start = true } = {}) {
    // open: false also stands for a page in the back/forward cache, which gets no storage events.
    const tab = { reloads: 0, phases: [], states: [], open: true, closed: false }
    const tell = (key, value) => tabs.filter((other) => other !== tab && other.open)
      .forEach((other) => queueMicrotask(() => other.session.storageChanged(key, value)))

    tab.session = createSession({
      request: createRequest({ fetch, pageUrl: "https://mmm.example/dashboard/bots?x=1" }),
      storage: {
        getItem: (key) => notes.get(key) ?? null,
        setItem(key, value) {
          if (tab.closed) return
          if (full) throw new Error("QuotaExceededError")
          notes.set(key, value)
          written.push([key, value])
          tell(key, value)
        },
        removeItem(key) {
          if (!tab.closed && notes.delete(key)) tell(key, null)
        },
      },
      locks: withLocks ? locksOf(tab) : undefined,
      readCsrf: () => readCookies()?.csrf ?? null,
      now: () => time + clockError,
      setTimer(task, ms) {
        const timer = { id: ++ids, at: time + ms, task, tab }
        if (!tab.closed) timers.push(timer)
        return timer.id
      },
      clearTimer(id) {
        timers = timers.filter((timer) => timer.id !== id)
      },
      reload: () => { tab.reloads++ },
    })
    tab.state = tab.session.getState
    tab.phase = () => tab.state().phase
    tab.phases.push(tab.phase())
    tab.session.subscribe(() => {
      tab.states.push(tab.state())
      if (tab.phases.at(-1) !== tab.phase()) tab.phases.push(tab.phase())
    })
    /** Its scripts, timers and locks are gone. Its requests go on: that is what keepalive is for. */
    tab.close = () => {
      tab.open = false
      tab.closed = true
      timers = timers.filter((timer) => timer.tab !== tab)
      for (let i = queue.length - 1; i >= 0; i--) if (queue[i].tab === tab) queue.splice(i, 1)
      if (holder?.tab === tab) release(holder)
    }
    tabs.push(tab)
    if (start) tab.session.start()
    return tab
  }

  const world = {
    notes,
    written,
    requests,
    openTab,
    settle,
    sent: (path) => requests.filter((sent) => sent.path === path),
    timers: () => timers.length,
    /** How often the server took a refresh token for stolen. */
    alarms: () => alarms,
    isSignedInAnywhere: (user) => sessions.some((s) => s.user === user && isLive(s)),
    signInElsewhere(user) {
      sessions.push({ user, endsAt: time + 4 * HOUR, lastActivity: time, ended: false })
    },

    fillStorage() {
      full = true
    },

    /** Time passes and the timers run. */
    async pass(ms) {
      const end = time + ms
      await settle()
      for (;;) {
        const due = timers.filter((timer) => timer.at <= end).sort((a, b) => a.at - b.at)[0]
        if (!due) break
        timers = timers.filter((timer) => timer !== due)
        time = Math.max(time, due.at)
        due.task()
        await settle()
      }
      time = end
      await settle()
    },

    /** Time passes and nothing runs: the computer sleeps. */
    sleep(ms) {
      time += ms
    },

    setClock(ms) {
      clockError += ms
    },

    /** The user works for that long: something happens every 20 seconds. */
    async work(tab, ms) {
      for (let done = 0; done < ms; done += 20 * SECOND) {
        tab.session.activity()
        await world.pass(20 * SECOND)
      }
    },

    /**
     * The next request for the path gets this answer: a status, a function, "offline" (never reaches the
     * server), or "lost" (the server deals with it, but the answer does not arrive).
     */
    plan(path, what, headers) {
      planned.push({
        path,
        answer: (real) => {
          if (what === "lost") real()
          if (what === "lost" || what === "offline") throw new TypeError("Failed to fetch")
          return typeof what === "function" ? what(real) : json(what, {}, headers)
        },
      })
    },

    /**
     * The next request for the path is dealt with at once, but its answer, with the new cookies, waits for
     * the returned function. Never called: a server that never answers.
     */
    hold(path) {
      let release
      const released = new Promise((resolve) => { release = resolve })
      world.plan(path, async (real) => {
        const response = real()
        await released
        return response
      })
      return release
    },

    async signedIn(user = ANNA) {
      const tab = openTab()
      await settle()
      await tab.session.signIn(user.email, "secret-password")
      requests.length = 0
      return tab
    },

    /** From now on the browser deletes expired cookies that much later. */
    delayCookieExpiry(ms) {
      cookieDelay = ms
    },

    /** The browser deletes the cookies. */
    dropCookies() {
      cookies = null
    },

    endSessionsOf: endAll,
  }
  return world
}
