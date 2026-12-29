import assert from "node:assert/strict"
import { describe, test } from "node:test"
import { ANNA, BEN, DATA, HOUR, LOGOUT, MINUTE, REFRESH, SECOND, SIGN_IN, createWorld } from "./world.js"

/** Signed in, and the page has been loaded again. */
async function reloaded(world, prepare = () => {}) {
  const before = await world.signedIn()
  before.close()
  prepare()
  const tab = world.openTab()
  await world.settle()
  return tab
}

const inactiveSeconds = (world) => world.sent(REFRESH).map((sent) => sent.body.inactiveSeconds)

describe("start of the page", () => {
  test("without the cookie: sign-in and no request", async () => {
    const world = createWorld()
    const tab = world.openTab()
    await world.pass(HOUR)
    assert.equal(tab.phase(), "signedOut")
    assert.equal(world.requests.length, 0)
  })

  test("with the cookie: exactly one request, however often it is started", async () => {
    const world = createWorld()
    const tab = await reloaded(world)
    tab.session.start()
    await world.settle()
    assert.deepEqual(tab.phases, ["starting", "signedIn"])
    assert.equal(world.requests.length, 1)
    assert.equal(world.sent(REFRESH).length, 1)
  })

  test("with the cookie of a session that is over: sign-in only after the answer", async () => {
    const world = createWorld()
    let answer
    const tab = await reloaded(world, () => {
      world.endSessionsOf(ANNA)
      answer = world.hold(REFRESH)
    })
    assert.equal(tab.phase(), "starting")
    assert.equal(world.sent(REFRESH).length, 1)
    answer()
    await world.settle()
    assert.deepEqual(tab.phases, ["starting", "signedOut"])
    assert.equal(world.requests.length, 1)
  })

  test("is no activity: the time since the last one is sent", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.sleep(20 * MINUTE))
    tab.session.activity()
    assert.deepEqual(inactiveSeconds(world), [1200])
  })

  test("unknown activity: 3600, and no second request", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.notes.delete("mmm_last_activity"))
    await world.pass(10 * MINUTE)
    assert.deepEqual(inactiveSeconds(world), [3600])
    assert.equal(tab.phase(), "signedIn")
  })

  test("the refresh survives a reload (keepalive) and carries the CSRF header", async () => {
    const world = createWorld()
    await reloaded(world)
    const [sent] = world.sent(REFRESH)
    assert.equal(sent.keepalive, true)
    assert.equal(sent.headers["X-CSRF-Token"].length, 43)
    assert.equal(sent.headers.Authorization, undefined)
    assert.equal(sent.signal, undefined)
  })

  test("reloaded during a refresh: the second page gets a token as well", async () => {
    const world = createWorld()
    const first = await world.signedIn()
    const answer = world.hold(REFRESH)
    await world.pass(13 * MINUTE)
    first.close()
    const second = world.openTab() // the new cookies have not arrived yet: 409
    await world.settle()
    assert.equal(world.sent(REFRESH).length, 2)
    assert.equal(second.phase(), "starting")
    answer()
    await world.pass(SECOND)
    assert.deepEqual(second.phases, ["starting", "signedIn"])
    assert.equal(world.alarms(), 0)
  })

  test("the server never answers: says so after 15 s, the request goes on", async () => {
    const world = createWorld()
    let answer
    const tab = await reloaded(world, () => { answer = world.hold(REFRESH) })
    await world.pass(14 * SECOND)
    assert.equal(tab.state().slow, false)
    await world.pass(2 * SECOND)
    assert.equal(tab.state().slow, true)
    assert.equal(tab.phase(), "starting")
    await world.pass(5 * MINUTE)
    assert.equal(world.sent(REFRESH).length, 1)
    answer()
    await world.settle()
    assert.equal(tab.phase(), "signedIn")
    assert.equal(tab.state().slow, false)
  })

  test("the server never answers: signing out works all the same", async () => {
    const world = createWorld()
    let answer
    const tab = await reloaded(world, () => { answer = world.hold(REFRESH) })
    await world.pass(16 * SECOND)
    tab.session.signOut()
    assert.equal(tab.phase(), "signedOut")
    await world.pass(31 * SECOND)
    assert.equal(world.sent(LOGOUT).length, 1)
    assert.equal(tab.state().notice, null)
    assert.equal(world.isSignedInAnywhere(ANNA), false)
    answer()
    await world.settle()
    assert.equal(tab.phase(), "signedOut")
  })
})

describe("without activity", () => {
  test("59 minutes: data arrive; after 60 the sign-in is needed", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await world.pass(59 * MINUTE)
    assert.deepEqual(tab.phases.at(-1), "signedIn")
    assert.deepEqual(await tab.session.request(DATA), { of: ANNA.email })

    const before = world.sent(REFRESH).length
    const answer = world.hold(REFRESH)
    await world.pass(MINUTE)
    assert.equal(tab.phase(), "starting", "hidden, but not the sign-in before the answer")
    assert.equal(tab.state().user, null)
    answer()
    await world.settle()
    assert.equal(tab.phase(), "signedOut")
    assert.equal(world.sent(REFRESH).length, before + 1)
    assert.equal(inactiveSeconds(world).at(-1), 3600)

    await world.pass(HOUR)
    assert.equal(world.sent(REFRESH).length, before + 1)
  })

  test("the honest number is sent, and there is no loop at the end of the hour", async () => {
    const world = createWorld()
    await world.signedIn()
    await world.pass(HOUR - SECOND)
    assert.deepEqual(inactiveSeconds(world), [13, 26, 39, 52].map((minutes) => minutes * 60))
  })

  test("an hour without activity and no cookie: sign-in at once", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await world.pass(59 * MINUTE)
    const before = world.requests.length
    world.dropCookies()
    await world.pass(MINUTE)
    assert.deepEqual(tab.phases.slice(-2), ["signedIn", "signedOut"])
    assert.equal(world.requests.length, before)
  })

  test("an hour without activity and no network: not signed out, and it can be tried again", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await world.pass(59 * MINUTE)
    world.plan(REFRESH, "offline")
    await world.pass(MINUTE)
    assert.equal(tab.phase(), "unreachable")
    assert.equal(tab.state().user, null)
    await tab.session.restore()
    assert.equal(tab.phase(), "signedOut")
  })

  test("two hours of sleep, then a movement: hidden, and the pause is not overwritten", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const note = world.notes.get("mmm_last_activity")
    world.sleep(2 * HOUR)
    tab.session.activity()
    assert.equal(tab.phase(), "starting")
    assert.equal(world.notes.get("mmm_last_activity"), note)
    await world.settle()
    assert.deepEqual(inactiveSeconds(world), [3600])
    assert.equal(tab.phase(), "signedOut")
  })

  test("the page becomes visible after two hours of sleep: hidden at once", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.sleep(2 * HOUR)
    tab.session.check()
    assert.equal(tab.phase(), "starting")
  })

  test("activity shortly before the end of the hour: refreshed at once", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await world.pass(59 * MINUTE + 30 * SECOND)
    const before = world.sent(REFRESH).length
    tab.session.activity()
    await world.settle()
    assert.equal(world.sent(REFRESH).length, before + 1)
    assert.equal(inactiveSeconds(world).at(-1), 0)
    await world.pass(50 * MINUTE)
    assert.equal(tab.phase(), "signedIn")
  })
})

describe("the clock", () => {
  test("set forward by two hours: the server is asked once and the data come back", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.setClock(2 * HOUR)
    await world.pass(10 * MINUTE)
    assert.deepEqual(tab.phases.slice(-3), ["signedIn", "starting", "signedIn"])
    assert.deepEqual(inactiveSeconds(world), [3600])
    await world.work(tab, HOUR)
    assert.deepEqual(tab.phases.slice(-3), ["signedIn", "starting", "signedIn"])
  })

  test("set back: 3600 is sent, never a negative number", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.setClock(-3 * HOUR))
    assert.deepEqual(inactiveSeconds(world), [3600])
    assert.equal(tab.phase(), "signedIn")
    await world.work(tab, 30 * MINUTE)
    assert.deepEqual(tab.phases, ["starting", "signedIn"])
  })

  test("set back while the page is open: a pause cannot hide behind it", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.sleep(2 * HOUR)
    world.setClock(-3 * HOUR)
    tab.session.activity()
    await world.settle()
    assert.equal(tab.phase(), "signedOut")
  })
})

describe("the four hours", () => {
  test("somebody who works is warned 5 minutes before the end and then signed out, without a loop", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const signedInAt = Number(world.notes.get("mmm_last_activity"))
    await world.work(tab, 4 * HOUR - 6 * MINUTE)
    assert.equal(tab.state().endsAt, null)
    await world.work(tab, 2 * MINUTE)
    assert.equal(tab.state().endsAt, signedInAt + 4 * HOUR + SECOND)
    assert.equal(tab.phase(), "signedIn")
    const before = world.sent(REFRESH).length
    assert.ok(before <= 20, `${before} refreshes`)
    await world.work(tab, 5 * MINUTE)
    assert.equal(tab.phase(), "signedOut")
    assert.equal(world.sent(REFRESH).length, before, "the cookies have expired: nothing to ask")
  })

  test("a closed warning does not come back for this session, but does for the next one", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await world.work(tab, 4 * HOUR - 4 * MINUTE)
    assert.notEqual(tab.state().endsAt, null)
    tab.session.closeWarning()
    assert.equal(tab.state().endsAt, null)

    const before = world.sent(REFRESH).length
    world.plan(DATA, 401)
    await tab.session.request(DATA)
    assert.equal(world.sent(REFRESH).length, before + 1)
    await world.work(tab, 2 * MINUTE)
    assert.equal(tab.phase(), "signedIn")
    assert.equal(tab.state().endsAt, null)

    await tab.session.signOut()
    await tab.session.signIn(ANNA.email, "secret-password")
    await world.work(tab, 4 * HOUR - 4 * MINUTE)
    assert.notEqual(tab.state().endsAt, null)
  })

  for (const delay of [0, 2 * SECOND]) {
    test(`the end is no whole second (request takes ${delay} ms): asked once, the data do not come back`, async () => {
      const world = createWorld()
      world.delayCookieExpiry(2 * SECOND) // otherwise they are gone before the page would ask
      const before = await world.signedIn()
      await world.work(before, 4 * HOUR - 2 * MINUTE)
      before.close()
      world.requests.length = 0
      await world.pass(700)
      let arrive
      const way = new Promise((resolve) => { arrive = resolve })
      world.plan(REFRESH, async (real) => {
        await way
        return real()
      })
      const tab = world.openTab()
      await world.pass(delay)
      arrive()
      await world.settle()
      assert.equal(tab.phase(), "signedIn")
      await world.pass(3 * MINUTE)
      assert.deepEqual(tab.phases, ["starting", "signedIn", "starting", "signedOut"])
      assert.equal(world.sent(REFRESH).length, 2)
    })
  }

  test("no warning before the end of an hour without activity", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await world.pass(58 * MINUTE)
    assert.equal(tab.state().endsAt, null)
  })
})

describe("two tabs", () => {
  test("the one nobody uses stays signed in while the user works in the other", async () => {
    const world = createWorld()
    const a = await world.signedIn()
    const b = world.openTab()
    await world.work(a, 2 * HOUR)
    assert.deepEqual(b.phases, ["starting", "signedIn"])
    assert.deepEqual(await b.session.request(DATA), { of: ANNA.email })
  })

  test("they refresh one after the other", async () => {
    const world = createWorld()
    const before = await world.signedIn()
    before.close()
    const answer = world.hold(REFRESH)
    const tabs = [world.openTab(), world.openTab()]
    await world.settle()
    assert.equal(world.sent(REFRESH).length, 1)
    answer()
    await world.settle()
    assert.equal(world.sent(REFRESH).length, 2)
    assert.deepEqual(tabs.map((tab) => tab.phase()), ["signedIn", "signedIn"])
  })

  test("a refresh does not go ahead without the lock", async () => {
    const world = createWorld()
    const a = await world.signedIn()
    const b = world.openTab()
    await world.settle()
    world.hold(REFRESH) // never answered
    a.close()
    const stuck = world.openTab()
    await world.pass(13 * MINUTE + 31 * SECOND)
    assert.equal(stuck.phase(), "starting")
    assert.equal(b.phase(), "signedIn")
    assert.equal(world.sent(REFRESH).length, 2)
  })

  test("signing out in one hides the data in the other at once", async () => {
    const world = createWorld()
    const a = await world.signedIn()
    const b = world.openTab()
    await world.settle()
    world.hold(LOGOUT)
    a.session.signOut()
    await world.settle()
    assert.equal(b.phase(), "signedOut")
    assert.equal(b.state().user, null)
  })

  test("somebody else signs in in one: the other hides its data without a movement, before any answer", async () => {
    const world = createWorld()
    const a = await world.signedIn()
    const b = world.openTab({ start: false })
    const answer = world.hold(REFRESH)
    await b.session.signIn(BEN.email, "secret-password")
    await world.settle()
    assert.equal(a.phase(), "starting")
    assert.equal(a.state().user, null)
    assert.equal(a.reloads, 0)
    assert.equal(world.sent(REFRESH).length, 1)
    answer()
    await world.settle()
    assert.equal(a.reloads, 1)
    assert.deepEqual(a.phases, ["starting", "signedOut", "signedIn", "starting"])
    assert.deepEqual(b.phases, ["starting", "signedIn"])
    assert.equal(b.state().user.id, BEN.id)
  })

  test("the same user signs in again in one: the other asks once and goes on", async () => {
    const world = createWorld()
    const a = await world.signedIn()
    const b = world.openTab({ start: false })
    await b.session.signIn(ANNA.email, "secret-password")
    await world.pass(10 * MINUTE)
    assert.deepEqual(a.phases.slice(-3), ["signedIn", "starting", "signedIn"])
    assert.equal(a.phases.length, 5)
    assert.equal(a.reloads, 0)
    assert.equal(world.sent(REFRESH).length, 1)
    assert.deepEqual(b.phases, ["starting", "signedIn"])
  })

  test("signed out without network while the other was in the page cache: no data when it comes back", async () => {
    const world = createWorld()
    const a = await world.signedIn()
    const b = world.openTab()
    await world.settle()
    a.open = false
    world.plan(LOGOUT, "offline")
    await b.session.signOut()
    assert.equal(a.phase(), "signedIn")
    world.requests.length = 0
    a.session.check()
    assert.equal(a.phase(), "signedOut")
    assert.equal(a.state().user, null)
    await world.settle()
    assert.equal(world.requests.length, 0)
  })

  test("somebody else signed in: the page is loaded again, the waiting request is not repeated", async () => {
    const world = createWorld()
    const a = await world.signedIn()
    a.open = false // the request is faster than the storage event
    const b = world.openTab({ start: false })
    await b.session.signIn(BEN.email, "secret-password")
    world.endSessionsOf(ANNA)
    await assert.rejects(a.session.request(DATA), { status: 401 })
    assert.equal(a.reloads, 1)
    assert.equal(a.phase(), "starting")
    assert.equal(a.state().user, null)
    assert.equal(world.sent(DATA).length, 1)
  })
})

describe("answers to a refresh", () => {
  for (const problem of ["offline", 409, 429, 500, 503, 403, 400]) {
    test(`${problem} at the start: not signed out, and it can be tried again`, async () => {
      const world = createWorld()
      const tab = await reloaded(world, () => {
        for (let i = 0; i < 3; i++) world.plan(REFRESH, problem)
      })
      await world.pass(9 * SECOND)
      assert.equal(tab.phase(), problem === 409 ? "starting" : "unreachable")
      await world.pass(3 * SECOND)
      assert.equal(tab.phase(), "unreachable")
      assert.ok(tab.state().error.message)
    })

    test(`${problem} while somebody works: the data stay, and the page tries again without hurry`, async () => {
      const world = createWorld()
      const tab = await world.signedIn()
      for (let i = 0; i < 3; i++) world.plan(REFRESH, problem)
      await world.work(tab, 30 * MINUTE)
      assert.deepEqual(tab.phases.at(-1), "signedIn")
      assert.equal(tab.phases.filter((phase) => phase !== "signedIn").length, 2, tab.phases.join())
      assert.ok(world.sent(REFRESH).length <= 8, `${world.sent(REFRESH).length} refreshes`)
      assert.deepEqual(await tab.session.request(DATA), { of: ANNA.email })
    })
  }

  test("no server for half an hour: few requests, the data stay", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    for (let i = 0; i < 100; i++) world.plan(REFRESH, "offline")
    await world.work(tab, 30 * MINUTE)
    assert.equal(tab.phase(), "signedIn")
    const { length } = world.sent(REFRESH)
    assert.ok(length > 5 && length < 15, `${length} refreshes`)
  })

  // Known consequence: to the server, the second use of the token looks like a theft.
  test("exchanged, but the answer got lost: the next refresh raises the alarm and ends in the sign-in", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(REFRESH, "lost")
    await world.pass(13 * MINUTE + 14 * SECOND)
    assert.equal(tab.phase(), "signedIn")
    await world.pass(2 * SECOND)
    assert.equal(world.sent(REFRESH).length, 2)
    assert.equal(world.alarms(), 1)
    assert.equal(tab.phase(), "signedOut")
    assert.equal(world.isSignedInAnywhere(ANNA), false)
  })

  test("yes, although by our times it is over: not asked again with every movement", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    for (let i = 0; i < 30; i++) {
      world.plan(REFRESH, () => Response.json({ accessToken: "x", user: ANNA, expiresIn: 0, sessionEndsIn: 3600 }))
    }
    world.sleep(61 * MINUTE)
    for (let i = 0; i < 20; i++) {
      tab.session.activity()
      await world.pass(SECOND)
    }
    const { length } = world.sent(REFRESH)
    assert.ok(length >= 2 && length <= 5, `${length} refreshes`)
  })

  test("Retry-After is respected", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(REFRESH, 429, { "Retry-After": "600" })
    await world.work(tab, 22 * MINUTE)
    assert.equal(world.sent(REFRESH).length, 1)
    await world.work(tab, 2 * MINUTE)
    assert.equal(world.sent(REFRESH).length, 2)
    assert.equal(tab.phase(), "signedIn")
  })

  test("409: again after half a second, then 11 s after the first one", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => {
      world.plan(REFRESH, 409)
      world.plan(REFRESH, 409)
    })
    assert.equal(world.sent(REFRESH).length, 1)
    assert.equal(tab.state().restoring, false)
    await world.pass(SECOND / 2)
    assert.equal(world.sent(REFRESH).length, 2)
    assert.equal(tab.state().restoring, true)
    await world.pass(10 * SECOND)
    assert.equal(world.sent(REFRESH).length, 2)
    assert.equal(tab.phase(), "starting")
    await world.pass(SECOND / 2)
    assert.equal(world.sent(REFRESH).length, 3)
    assert.deepEqual(tab.phases, ["starting", "signedIn"])
  })

  test("401 ends the session", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.endSessionsOf(ANNA)
    await world.pass(13 * MINUTE)
    assert.equal(tab.phase(), "signedOut")
    assert.equal(world.sent(REFRESH).length, 1)
    assert.equal(world.timers(), 0)
  })

  test("403 because the cookie has gone: sign-in", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.plan(REFRESH, () => {
      world.dropCookies()
      return new Response(null, { status: 403 })
    }))
    assert.equal(tab.phase(), "signedOut")
    assert.equal(world.sent(REFRESH).length, 1)
  })

  test("403 once: tried again", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.plan(REFRESH, 403))
    assert.equal(tab.phase(), "signedIn")
    assert.equal(world.sent(REFRESH).length, 2)
  })
})

describe("requests", () => {
  test("parallel 401s share one refresh, and each is repeated once", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    for (let i = 0; i < 3; i++) world.plan(DATA, 401)
    const answers = await Promise.all([1, 2, 3].map(() => tab.session.request(DATA)))
    assert.deepEqual(answers, Array(3).fill({ of: ANNA.email }))
    assert.equal(world.sent(REFRESH).length, 1)
    assert.equal(world.sent(DATA).length, 6)
  })

  test("401 again after the refresh: given up", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(DATA, 401)
    world.plan(DATA, 401)
    await assert.rejects(tab.session.request(DATA), { status: 401 })
    assert.equal(world.sent(REFRESH).length, 1)
    assert.equal(world.sent(DATA).length, 2)
    assert.equal(tab.phase(), "signedIn")
  })

  test("401 and the session is over: sign-in", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.endSessionsOf(ANNA)
    await assert.rejects(tab.session.request(DATA), { status: 401 })
    assert.equal(tab.phase(), "signedOut")
  })

  test("401 and no network for the refresh: the error says so, and the session stays", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(DATA, 401)
    world.plan(REFRESH, "offline")
    await assert.rejects(tab.session.request(DATA), { status: 0 })
    assert.equal(tab.phase(), "signedIn")
  })

  test("without auth no token is sent and nothing is refreshed", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await assert.rejects(tab.session.request(DATA, { auth: false }), { status: 401 })
    assert.equal(world.sent(DATA)[0].headers.Authorization, undefined)
    assert.equal(world.sent(REFRESH).length, 0)
  })
})

describe("signing out", () => {
  test("hides the data at once, tells the server and removes the note", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const done = tab.session.signOut()
    assert.equal(tab.phase(), "signedOut")
    assert.equal(tab.state().user, null)
    assert.equal(world.notes.has("mmm_sign_out_open"), true)
    await done
    assert.equal(world.notes.has("mmm_sign_out_open"), false)
    assert.equal(tab.state().notice, null)
    const [sent] = world.sent(LOGOUT)
    assert.equal(sent.keepalive, true)
    assert.equal(sent.headers["X-CSRF-Token"].length, 43)
    assert.equal(sent.body, undefined)
  })

  test("an answer that arrives afterwards does not bring the user back", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const answer = world.hold(REFRESH)
    await world.pass(13 * MINUTE)
    assert.equal(world.sent(REFRESH).length, 1)
    tab.session.signOut()
    answer()
    await world.pass(MINUTE)
    assert.equal(tab.phase(), "signedOut")
    assert.equal(tab.state().user, null)
    assert.equal(world.sent(LOGOUT).length, 1)
  })

  test("also without Web Locks an old answer changes nothing", async () => {
    const world = createWorld()
    const tab = world.openTab({ withLocks: false })
    await tab.session.signIn(ANNA.email, "secret-password")
    const answer = world.hold(REFRESH)
    await world.pass(13 * MINUTE)
    await tab.session.signOut()
    answer()
    await world.pass(MINUTE)
    assert.equal(tab.phase(), "signedOut")
  })

  for (const withLocks of [true, false]) {
    test(`a new token that arrives during it is never shown or kept (${withLocks ? "with" : "without"} Web Locks)`, async () => {
      const world = createWorld()
      const tab = world.openTab({ withLocks })
      await tab.session.signIn(ANNA.email, "secret-password")
      const refreshed = world.hold(REFRESH)
      await world.pass(13 * MINUTE)
      assert.equal(world.sent(REFRESH).length, 1)
      const signedOut = world.hold(LOGOUT)

      tab.states.length = 0
      const done = tab.session.signOut()
      await world.settle()
      refreshed()
      await world.settle()
      signedOut()
      await done
      await world.settle()

      assert.ok(tab.states.length >= 2)
      for (const state of tab.states) {
        assert.equal(state.phase, "signedOut")
        assert.equal(state.user, null)
      }
      assert.equal(world.sent(LOGOUT).length, 1)
      assert.equal(world.timers(), 0)
      await assert.rejects(tab.session.request(DATA), { status: 401 })
      assert.equal(world.sent(DATA)[0].headers.Authorization, undefined)
    })
  }

  test("waits 30 seconds for the lock and then goes ahead without it", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.hold(REFRESH) // never answered
    await world.pass(13 * MINUTE)
    tab.session.signOut()
    await world.pass(29 * SECOND)
    assert.equal(world.sent(LOGOUT).length, 0)
    await world.pass(2 * SECOND)
    assert.equal(world.sent(LOGOUT).length, 1)
    assert.equal(world.notes.has("mmm_sign_out_open"), false)
  })

  for (const problem of ["offline", 429, 500, 403]) {
    test(`${problem}: the page says so, and the next start finishes it instead of refreshing`, async () => {
      const world = createWorld()
      const tab = await world.signedIn()
      world.plan(LOGOUT, problem)
      if (problem === 403) world.plan(LOGOUT, problem)
      await tab.session.signOut()
      assert.equal(tab.phase(), "signedOut")
      assert.equal(tab.state().notice, "signOutOpen")
      assert.equal(world.notes.has("mmm_sign_out_open"), true)
      tab.close()

      world.requests.length = 0
      const next = world.openTab()
      await world.settle()
      assert.deepEqual(next.phases, ["starting", "signedOut"])
      assert.deepEqual(world.requests.map((sent) => sent.path), [LOGOUT])
      assert.equal(next.state().notice, null)
      assert.equal(world.notes.has("mmm_sign_out_open"), false)
    })
  }

  test("still open, but the cookie has gone: says so once, without a request", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(LOGOUT, "offline")
    await tab.session.signOut()
    tab.close()
    world.dropCookies()
    world.requests.length = 0
    const next = world.openTab()
    await world.settle()
    assert.equal(next.phase(), "signedOut")
    assert.equal(next.state().notice, "otherDevices")
    assert.equal(world.notes.has("mmm_sign_out_open"), false)
    assert.equal(world.requests.length, 0)
  })

  test("finishing fails again: signing in works all the same and removes the note", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    for (let i = 0; i < 3; i++) world.plan(LOGOUT, 500)
    await tab.session.signOut()
    tab.close()
    const next = world.openTab()
    await world.settle()
    assert.equal(next.state().notice, "signOutOpen")
    await next.session.signIn(BEN.email, "secret-password")
    assert.equal(world.sent(LOGOUT).length, 3)
    assert.equal(next.phase(), "signedIn")
    assert.equal(next.state().user.id, BEN.id)
    assert.equal(world.notes.has("mmm_sign_out_open"), false)
    await world.pass(14 * MINUTE)
    assert.equal(world.sent(REFRESH).length, 1)
    assert.equal(next.state().notice, "otherDevices", "said until it is closed")
    next.session.closeNotice()
    assert.equal(next.state().notice, null)
    assert.equal(next.phase(), "signedIn")
  })

  for (const [what, pause, minutes] of [
    ["61 minutes later", 0, 61],
    ["200 minutes later", 0, 200],
    // The server has not been told about the activity after the pause.
    ["15 minutes later, after a pause of 50 minutes and a movement", 50, 15],
  ]) {
    test(`finished ${what}: the other device is signed out as well`, async () => {
      const world = createWorld()
      const tab = await world.signedIn()
      await world.pass(pause * MINUTE)
      tab.session.activity()
      world.plan(LOGOUT, "offline")
      await tab.session.signOut()
      tab.close()
      world.sleep(minutes * MINUTE)
      world.signInElsewhere(ANNA)
      assert.equal(world.isSignedInAnywhere(ANNA), true)
      const next = world.openTab()
      await world.settle()
      assert.equal(world.isSignedInAnywhere(ANNA), false)
      assert.equal(world.sent(LOGOUT).length, 2)
      assert.equal(next.phase(), "signedOut")
      assert.equal(next.state().notice, null)
      assert.equal(world.notes.has("mmm_sign_out_open"), false)
    })
  }

  test("directly from \"Could not load your account\" after an hour: the other device is signed out as well", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    await world.pass(59 * MINUTE)
    world.plan(REFRESH, "offline")
    await world.pass(2 * MINUTE)
    assert.equal(tab.phase(), "unreachable")
    world.signInElsewhere(ANNA)
    await tab.session.signOut()
    assert.equal(world.isSignedInAnywhere(ANNA), false)
    assert.equal(world.sent(LOGOUT).length, 1)
    assert.equal(tab.state().notice, null)
  })

  test("the server never answers: says so after a second, gives up after ten, and the lock is free", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const answer = world.hold(LOGOUT)
    tab.session.signOut()
    await world.pass(900)
    assert.equal(tab.state().notice, null)
    await world.pass(200)
    assert.equal(tab.state().notice, "signOutPending")
    await world.pass(9 * SECOND)
    assert.equal(tab.state().notice, "signOutOpen")
    assert.equal(world.notes.has("mmm_sign_out_open"), true)

    await tab.session.signIn(BEN.email, "secret-password")
    answer() // too late to delete Ben's cookies
    await world.settle()
    tab.session.check()
    assert.equal(tab.phase(), "signedIn")
    assert.equal(tab.state().user.id, BEN.id)
  })

  test("the server takes half a second: no message flashes up", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const answer = world.hold(LOGOUT)
    tab.session.signOut()
    await world.pass(500)
    answer()
    await world.pass(2 * SECOND)
    assert.equal(world.sent(LOGOUT).length, 1)
    assert.ok(tab.states.every((state) => state.notice === null))
  })

  test("the server never answers at the next start either: says so, and the note stays", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(LOGOUT, "offline")
    await tab.session.signOut()
    tab.close()
    world.hold(LOGOUT)
    const next = world.openTab()
    await world.pass(900)
    assert.equal(next.phase(), "starting")
    await world.pass(200)
    assert.equal(next.phase(), "signedOut")
    assert.equal(next.state().notice, "signOutPending")
    await world.pass(9 * SECOND)
    assert.equal(next.state().notice, "signOutOpen")
    assert.equal(world.notes.has("mmm_sign_out_open"), true)
  })

  test("somebody else signs in while it waits for the lock: their session is left alone", async () => {
    const world = createWorld()
    const anna = await world.signedIn()
    const ben = world.openTab({ start: false })
    const answer = world.hold(SIGN_IN)
    const signingIn = ben.session.signIn(BEN.email, "secret-password")
    await world.settle()
    const signingOut = anna.session.signOut()
    await world.settle()
    answer()
    await signingIn
    await signingOut
    assert.equal(world.sent(LOGOUT).length, 0)
    assert.equal(anna.phase(), "signedOut")
    assert.equal(anna.state().notice, "otherDevices")
    assert.equal(world.notes.has("mmm_sign_out_open"), false)
    await world.pass(2 * MINUTE)
    assert.equal(ben.phase(), "signedIn")
    assert.equal(ben.state().user.id, BEN.id)
    assert.equal(world.isSignedInAnywhere(BEN), true)
  })

  test("somebody else has already signed in: they never notice the sign-out", async () => {
    const world = createWorld()
    const anna = await world.signedIn()
    anna.open = false // not told yet
    const ben = world.openTab({ start: false })
    await ben.session.signIn(BEN.email, "secret-password")
    await anna.session.signOut()
    await world.settle()
    assert.equal(world.sent(LOGOUT).length, 0)
    assert.equal(anna.state().notice, "otherDevices")
    assert.deepEqual(ben.phases, ["starting", "signedIn"])
    assert.equal(world.notes.has("mmm_sign_out_open"), false)
  })

  for (const withLocks of [true, false]) {
    test(`somebody else has signed in since "Could not load your account": their session is left alone (${withLocks ? "with" : "without"} Web Locks)`, async () => {
      const world = createWorld()
      const before = await world.signedIn()
      before.close()
      world.plan(REFRESH, "offline")
      const anna = world.openTab({ withLocks })
      await world.settle()
      assert.equal(anna.phase(), "unreachable")
      const ben = world.openTab({ withLocks, start: false })
      await ben.session.signIn(BEN.email, "secret-password")
      await world.settle()
      await anna.session.signOut()
      await world.settle()
      assert.equal(world.isSignedInAnywhere(BEN), true)
      assert.equal(world.sent(LOGOUT).length, 0)
      assert.equal(anna.phase(), "signedOut")
      assert.equal(anna.state().notice, "otherDevices")
      assert.deepEqual(ben.phases, ["starting", "signedIn"])
      assert.ok(world.written.every(([key]) => key !== "mmm_sign_out_open"))
    })
  }

  test("somebody else signs in between two attempts to refresh: their session is left alone", async () => {
    const world = createWorld()
    let refuse
    const anna = await reloaded(world, () => {
      const refused = new Promise((resolve) => { refuse = resolve })
      world.plan(REFRESH, async () => {
        await refused
        return new Response(null, { status: 403 })
      })
      world.plan(REFRESH, "offline")
    })
    const ben = world.openTab({ start: false })
    const signingIn = ben.session.signIn(BEN.email, "secret-password")
    await world.settle()
    refuse()
    await signingIn
    await world.settle()
    assert.equal(anna.phase(), "unreachable")
    const [first, second] = world.sent(REFRESH).map((sent) => sent.headers["X-CSRF-Token"])
    assert.notEqual(first, second, "the second attempt asked about Ben")
    await anna.session.signOut()
    await world.settle()
    assert.equal(world.isSignedInAnywhere(BEN), true)
    assert.equal(anna.state().notice, "otherDevices")
    assert.equal(ben.phase(), "signedIn")
  })

  test("the data were hidden because somebody else signed in, and no network: their session is left alone", async () => {
    const world = createWorld()
    const anna = await world.signedIn()
    const ben = world.openTab({ start: false })
    world.plan(REFRESH, "offline")
    await ben.session.signIn(BEN.email, "secret-password")
    await world.settle()
    assert.equal(anna.phase(), "unreachable")
    await anna.session.signOut()
    await world.settle()
    assert.equal(world.isSignedInAnywhere(BEN), true)
    assert.equal(anna.state().notice, "otherDevices")
    assert.equal(ben.phase(), "signedIn")
  })

  test("in a tab that never had a session: whoever has signed in in another one is left alone", async () => {
    const world = createWorld()
    const tab = world.openTab()
    await world.signedIn(BEN)
    await tab.session.signOut()
    assert.equal(world.isSignedInAnywhere(BEN), true)
    assert.equal(world.sent(LOGOUT).length, 0)
  })

  test("from \"Could not load your account\" right after the start: the server is told", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.plan(REFRESH, "offline"))
    assert.equal(tab.phase(), "unreachable")
    await tab.session.signOut()
    assert.equal(world.isSignedInAnywhere(ANNA), false)
    assert.equal(world.sent(LOGOUT).length, 1)
    assert.equal(tab.state().notice, null)
  })

  test("\"Try again\" after somebody else has signed in: from then on it means their session", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.plan(REFRESH, "offline"))
    const ben = world.openTab({ start: false })
    await ben.session.signIn(BEN.email, "secret-password")
    world.plan(REFRESH, "offline")
    await tab.session.restore()
    assert.equal(tab.phase(), "unreachable")
    await tab.session.signOut()
    await world.settle()
    assert.equal(world.isSignedInAnywhere(BEN), false)
    assert.equal(tab.state().notice, null)
    assert.equal(ben.phase(), "signedOut")
  })

  // Ben's cookies arrive, but no page gets the answer. Each returns the tab in which he tries again.
  for (const [what, interrupt] of [
    ["the answer broke off", async (world, tab) => {
      world.plan(SIGN_IN, (real) => {
        const response = real()
        response.json = async () => { throw new TypeError("terminated") }
        return response
      })
      await assert.rejects(tab.session.signIn(BEN.email, "secret-password"), { status: 0 })
      return tab
    }],
    ["the tab was closed before the answer", async (world, tab) => {
      const answer = world.hold(SIGN_IN)
      tab.session.signIn(BEN.email, "secret-password")
      await world.settle()
      tab.close()
      answer()
      await world.settle()
      return world.openTab({ start: false })
    }],
  ]) {
    /** Anna's sign-out is still open, because the second try during Ben's sign-in has failed as well. */
    const interrupted = async (world) => {
      const tab = await world.signedIn()
      world.plan(LOGOUT, "offline")
      world.plan(LOGOUT, "offline")
      await tab.session.signOut()
      const retry = await interrupt(world, tab)
      assert.equal(world.sent(LOGOUT).length, 2)
      assert.equal(world.notes.has("mmm_sign_out_open"), true)
      world.requests.length = 0
      return retry
    }

    test(`still open when somebody else signed in, but ${what}: the next start leaves their session alone`, async () => {
      const world = createWorld()
      const tab = await interrupted(world)
      tab.close()
      const next = world.openTab()
      await world.settle()
      assert.equal(world.isSignedInAnywhere(BEN), true)
      assert.equal(world.requests.length, 0)
      assert.equal(next.phase(), "signedOut")
      assert.equal(next.state().notice, "otherDevices")
      assert.equal(world.notes.has("mmm_sign_out_open"), false)

      next.close()
      const reloadedTab = world.openTab()
      await world.settle()
      assert.equal(reloadedTab.phase(), "signedIn")
      assert.equal(reloadedTab.state().user.id, BEN.id)
    })

    test(`still open when somebody else signed in, but ${what}: signing in again leaves their session alone`, async () => {
      const world = createWorld()
      const tab = await interrupted(world)
      await tab.session.signIn(BEN.email, "secret-password")
      assert.deepEqual(world.requests.map((sent) => sent.path), [SIGN_IN])
      assert.equal(tab.phase(), "signedIn")
      assert.equal(tab.state().notice, "otherDevices")
      assert.equal(world.notes.has("mmm_sign_out_open"), false)
    })
  }

  for (const [what, unclear] of [
    ["from an earlier version", () => "1"],
    ["empty", () => ""],
    ["too long", (csrf) => csrf.slice(0, 9)],
  ]) {
    test(`a note that cannot be understood (${what}): removed, and the server is left alone`, async () => {
      const world = createWorld()
      const tab = await world.signedIn()
      world.plan(LOGOUT, "offline")
      await tab.session.signOut()
      tab.close()
      world.notes.set("mmm_sign_out_open", unclear(world.sent(LOGOUT)[0].headers["X-CSRF-Token"]))
      world.requests.length = 0
      const next = world.openTab()
      await world.settle()
      assert.equal(world.requests.length, 0)
      assert.equal(world.isSignedInAnywhere(ANNA), true)
      assert.equal(next.phase(), "signedOut")
      assert.equal(next.state().notice, "otherDevices")
      assert.equal(world.notes.has("mmm_sign_out_open"), false)
    })
  }

  test("a note about another session hides nothing and stops no refresh", async () => {
    const world = createWorld()
    const ben = await world.signedIn(BEN)
    world.notes.set("mmm_sign_out_open", "another1")
    ben.session.storageChanged("mmm_sign_out_open", "another1")
    await world.pass(14 * MINUTE)
    assert.deepEqual(ben.phases, ["starting", "signedOut", "signedIn"])
    assert.equal(world.sent(REFRESH).length, 1)
  })

  test("the cookie has gone: a tab that could not load the account follows all the same", async () => {
    const world = createWorld()
    const waiting = await reloaded(world, () => world.plan(REFRESH, "offline"))
    const tab = world.openTab()
    await world.settle()
    assert.equal(waiting.phase(), "unreachable")
    world.dropCookies()
    await tab.session.signOut()
    await world.settle()
    assert.equal(waiting.phase(), "signedOut")
  })

  test("somebody else signs in and out: a tab that could not load the first account follows", async () => {
    const world = createWorld()
    const waiting = await reloaded(world, () => world.plan(REFRESH, "offline"))
    const ben = world.openTab({ start: false })
    await ben.session.signIn(BEN.email, "secret-password")
    await world.settle()
    assert.equal(waiting.phase(), "unreachable")
    await ben.session.signOut()
    await world.settle()
    assert.equal(waiting.phase(), "signedOut")
  })

  test("signing out again while it is still open does not lose the note", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(LOGOUT, "offline")
    await tab.session.signOut()
    await tab.session.signOut()
    tab.close()
    world.openTab()
    await world.settle()
    assert.equal(world.isSignedInAnywhere(ANNA), false)
  })

  test("signed out while another tab waited for its refresh and was not told: that refresh is not sent", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const other = world.openTab()
    await world.settle()
    const answer = world.hold(REFRESH)
    const before = world.sent(REFRESH).length
    await world.pass(13 * MINUTE) // one refreshes, the other one waits for the lock
    assert.equal(world.sent(REFRESH).length, before + 1)
    other.open = false
    world.plan(LOGOUT, "offline")
    tab.session.signOut()
    answer()
    await world.settle()
    assert.equal(world.sent(REFRESH).length, before + 1)
    assert.equal(other.phase(), "signedOut")
  })

  test("\"Try again\" in a tab that has shown the first account: from then on it means the new session", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    const ben = world.openTab({ start: false })
    world.plan(REFRESH, "offline")
    await ben.session.signIn(BEN.email, "secret-password")
    await world.settle()
    assert.equal(tab.phase(), "unreachable")
    world.plan(REFRESH, "offline")
    await tab.session.restore()
    assert.equal(tab.phase(), "unreachable")
    await tab.session.signOut()
    await world.settle()
    assert.equal(world.isSignedInAnywhere(BEN), false)
    assert.equal(world.sent(LOGOUT).length, 1)
    assert.equal(ben.phase(), "signedOut")
  })

  for (const [what, network] of [["the server answers", true], ["no network", false]]) {
    test(`"Try again" while a request of the first account is on its way, then it gets 401 (${what}): not repeated as somebody else`, async () => {
      const world = createWorld()
      const tab = await world.signedIn()
      let refuse
      const refused = new Promise((resolve) => { refuse = resolve })
      world.plan(DATA, async () => {
        await refused
        return new Response(null, { status: 401 })
      })
      const old = tab.session.request(DATA).then(() => "data", (err) => err)
      const ben = world.openTab({ start: false })
      world.plan(REFRESH, "offline")
      await ben.session.signIn(BEN.email, "secret-password")
      await world.settle()
      assert.equal(tab.phase(), "unreachable")
      let answer
      const answered = new Promise((resolve) => { answer = resolve })
      world.plan(REFRESH, async (real) => {
        await answered
        if (!network) throw new TypeError("Failed to fetch")
        return real()
      })
      const again = tab.session.restore()
      refuse()
      await world.settle()
      answer()
      await again
      const err = await old
      assert.equal(err.name, "ApiError")
      assert.equal(err.status, network ? 401 : 0)
      assert.equal(world.sent(DATA).length, 1)
      assert.equal(tab.phase(), network ? "starting" : "unreachable")
      assert.equal(ben.phase(), "signedIn")
    })
  }

  test("a request of the first account gets 401 after somebody else was accepted: no other error, not repeated", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    let refuse
    const refused = new Promise((resolve) => { refuse = resolve })
    world.plan(DATA, async () => {
      await refused
      return new Response(null, { status: 401 })
    })
    const old = tab.session.request(DATA).then(() => "data", (err) => err)
    const ben = world.openTab({ start: false })
    world.plan(REFRESH, "offline")
    await ben.session.signIn(BEN.email, "secret-password")
    await world.settle()
    assert.equal(tab.phase(), "unreachable")
    await tab.session.restore()
    await world.settle()
    assert.equal(tab.reloads, 1)
    refuse()
    const err = await old
    assert.equal(err.name, "ApiError")
    assert.equal(err.status, 401)
    assert.equal(world.sent(DATA).length, 1)
  })

  test("signing out while the server is still being asked, and somebody else has signed in: their session is left alone", async () => {
    const world = createWorld()
    const tab = await reloaded(world, () => world.hold(REFRESH))
    assert.equal(tab.phase(), "starting")
    const ben = world.openTab({ withLocks: false, start: false })
    await ben.session.signIn(BEN.email, "secret-password")
    const signingOut = tab.session.signOut()
    await world.pass(31 * SECOND)
    await signingOut
    assert.equal(world.isSignedInAnywhere(BEN), true)
    assert.equal(world.sent(LOGOUT).length, 0)
    assert.equal(tab.state().notice, "otherDevices")
    assert.equal(ben.phase(), "signedIn")
  })

  test("two tabs start with an open sign-out: finished once, and neither talks about other devices", async () => {
    const world = createWorld()
    const tab = await world.signedIn()
    world.plan(LOGOUT, "offline")
    await tab.session.signOut()
    tab.close()
    world.requests.length = 0
    const tabs = [world.openTab(), world.openTab()]
    await world.settle()
    assert.equal(world.sent(LOGOUT).length, 1)
    assert.deepEqual(tabs.map((t) => [t.phase(), t.state().notice]), Array(2).fill(["signedOut", null]))
  })
})

test("the storage is full: working and signing out work all the same", async () => {
  const world = createWorld()
  const tab = await world.signedIn()
  world.fillStorage()
  await world.work(tab, 2 * HOUR)
  assert.deepEqual(tab.phases, ["starting", "signedOut", "signedIn"])
  assert.ok(world.sent(REFRESH).length <= 10, `${world.sent(REFRESH).length} refreshes`)
  world.plan(LOGOUT, "offline")
  await tab.session.signOut()
  assert.equal(tab.state().notice, "signOutOpen")
  await tab.session.signIn(BEN.email, "secret-password")
  assert.equal(world.sent(LOGOUT).length, 2, "finished before signing in")
  assert.equal(world.isSignedInAnywhere(ANNA), false)
  assert.equal(tab.phase(), "signedIn")
})

test("the storage is full, and somebody else has signed in in another tab: their session is left alone", async () => {
  const world = createWorld()
  const tab = await world.signedIn()
  world.fillStorage()
  world.plan(LOGOUT, "offline")
  await tab.session.signOut()
  const ben = world.openTab({ start: false })
  await ben.session.signIn(BEN.email, "secret-password")
  await tab.session.signIn(ANNA.email, "secret-password")
  assert.equal(world.isSignedInAnywhere(BEN), true)
  assert.equal(world.sent(LOGOUT).length, 1)
})

test("a wrong password changes nothing", async () => {
  const world = createWorld()
  const tab = world.openTab()
  await assert.rejects(tab.session.signIn("nobody@example.com", "x"), { status: 401, code: "INVALID_CREDENTIALS" })
  assert.equal(tab.phase(), "signedOut")
  assert.equal(world.sent(SIGN_IN).length, 1)
  assert.equal(world.sent(REFRESH).length, 0)
})

test("only the two notes are ever stored, never a token or a whole CSRF value, and old tokens are removed", async () => {
  const world = createWorld()
  world.notes.set("mmm_access_token", "secret-old")
  world.notes.set("mmm_refresh_token", "secret-old")
  const tab = world.openTab()
  assert.equal(world.notes.size, 0)
  await tab.session.signIn(ANNA.email, "secret-password")
  await world.work(tab, 20 * MINUTE)
  assert.ok(world.sent(REFRESH).length > 0)
  world.plan(LOGOUT, "offline")
  await tab.session.signOut()
  tab.close()
  world.openTab()
  await world.settle()

  assert.deepEqual([...new Set(world.written.map(([key]) => key))].sort(), ["mmm_last_activity", "mmm_sign_out_open"])
  const csrf = world.sent(LOGOUT)[0].headers["X-CSRF-Token"]
  assert.equal(csrf.length, 43)
  for (const [key, value] of world.written) {
    if (key === "mmm_last_activity") assert.match(value, /^\d{13}$/)
    else assert.equal(value, csrf.slice(0, 8))
  }
})
