import assert from "node:assert/strict"
import { test } from "node:test"
import { createRequest } from "../src/lib/apiClient.js"

const PAGE = "https://mmm.example/dashboard/bots?x=1"

function client({ pageUrl = PAGE, baseUrl } = {}) {
  const sent = []
  const request = createRequest({
    fetch: async (url, options) => {
      sent.push({ url, ...options })
      return new Response(null, { status: 204 })
    },
    pageUrl,
    baseUrl,
  })
  return { request, sent }
}

test("a normal path gets the token", async () => {
  const { request, sent } = client()
  await request("/api/users/me?full=1", { token: "t" })
  assert.equal(sent[0].url, "https://mmm.example/api/users/me?full=1")
  assert.equal(sent[0].headers.Authorization, "Bearer t")
})

test("the absolute address of our own API is allowed", async () => {
  const { request, sent } = client()
  await request("https://mmm.example/api/users/me", { token: "t" })
  assert.equal(sent.length, 1)
})

for (const path of [
  "https://evil.example/api/x",
  "HTTPS://evil.example/api/x",
  "http://mmm.example/api/x",
  "https://mmm.example:8443/api/x",
  "https://mmm.example@evil.example/api/x",
  "https://mmm.example.evil.example/api/x",
  "//evil.example/api/x",
  "/\\evil.example/api/x",
  "\\\\evil.example/api/x",
  "/\t/evil.example/api/x",
  "/\n/evil.example/api/x",
  " https://evil.example/api/x",
  "ht\ntps://evil.example/api/x",
  "blob:https://mmm.example/api/x",
  "data:application/json,{}",
  "/api/../x",
  "/api/%2e%2e/x",
  "/apiary/x",
  "api/x",
  "https:api/x",
]) {
  test(`refused, and nothing is sent: ${JSON.stringify(path)}`, async () => {
    const { request, sent } = client()
    await assert.rejects(request(path, { token: "t" }), TypeError)
    assert.equal(sent.length, 0)
  })
}

test("https:host on a page without TLS is another host", async () => {
  const { request, sent } = client({ pageUrl: "http://localhost:5173/" })
  await assert.rejects(request("https:evil.example/api/x", { token: "t" }), TypeError)
  assert.equal(sent.length, 0)
})

test("a configured API address cannot be extended to another host", async () => {
  const { request, sent } = client({ baseUrl: "https://api.example" })
  await request("/api/x", { token: "t" })
  assert.equal(sent[0].url, "https://api.example/api/x")
  for (const path of [".evil.example/api/x", "@evil.example/api/x", ":8443/api/x"]) {
    await assert.rejects(request(path, { token: "t" }), TypeError)
  }
  assert.equal(sent.length, 1)
})

test("redirects are not followed", async () => {
  const { request, sent } = client()
  await request("/api/x", { token: "t" })
  assert.equal(sent[0].redirect, "error")
})
