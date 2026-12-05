// Run with: node --test nodereal-worker.test.mjs (Node 20+, no dependencies; NodeReal is faked).
import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { handle, checkRpc, tokensMatch } from "./nodereal-worker.js";

const ENV = { NODEREAL_API_KEY: "0123456789abcdef0123456789abcdef", APP_TOKEN: "app-token-abc" };
const A = "0x" + "ab".repeat(20);
const TX = { jsonrpc: "2.0", id: 1, method: "nr_getTransactionByAddress", params: [{ category: ["external", "internal", "20"], address: A, order: "desc", excludeZeroValue: false, maxCount: "0x64" }] };
const HOLD = { jsonrpc: "2.0", id: 1, method: "nr_getTokenHoldings", params: [A, "0x1", "0x32"] };
let calls;
let upstreamReply;

beforeEach(() => {
  calls = [];
  upstreamReply = () => new Response('{"jsonrpc":"2.0","id":1,"result":{"transfers":[]}}', { status: 200, headers: { "set-cookie": "x=1" } });
  globalThis.fetch = async (url, init) => { calls.push({ url, init }); return upstreamReply(url, init); };
});

const post = (body, { token = ENV.APP_TOKEN, path = "/bsc", method = "POST" } = {}) =>
  new Request("https://proxy.example" + path, { method, headers: token === null ? {} : { "x-app-token": token }, body: method === "GET" ? undefined : (typeof body === "string" ? body : JSON.stringify(body)) });

test("refuses to run without both secrets or with a malformed key", async () => {
  for (const env of [{}, { NODEREAL_API_KEY: ENV.NODEREAL_API_KEY }, { APP_TOKEN: "t" }, undefined, { ...ENV, NODEREAL_API_KEY: "../evil?x=" }, { ...ENV, NODEREAL_API_KEY: "short" }]) {
    assert.equal((await handle(post(TX), env)).status, 500);
  }
  assert.equal(calls.length, 0);
});

test("only POST /bsc exists", async () => {
  for (const [path, method] of [["/", "POST"], ["/bsc/", "POST"], ["/rpc", "POST"], ["/bsc", "GET"], ["/v1/x", "POST"]]) {
    assert.equal((await handle(post(TX, { path, method }), ENV)).status, 404, `${method} ${path}`);
  }
  assert.equal(calls.length, 0);
});

test("the app token is required and checked", async () => {
  for (const token of [null, "", "wrong", ENV.APP_TOKEN + "x", ENV.NODEREAL_API_KEY]) {
    assert.equal((await handle(post(TX, { token }), ENV)).status, 401, String(token));
  }
  assert.equal(calls.length, 0);
});

test("history request: forwarded to the keyed URL as a clean rebuilt copy", async () => {
  const r = await handle(post(TX), ENV);
  assert.equal(r.status, 200);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, `https://bsc-mainnet.nodereal.io/v1/${ENV.NODEREAL_API_KEY}`);
  assert.equal(calls[0].init.method, "POST");
  assert.equal(calls[0].init.redirect, "manual");
  assert.deepEqual(JSON.parse(calls[0].init.body), TX);
  assert.equal(r.headers.get("set-cookie"), null);
  assert.equal(r.headers.get("cache-control"), "no-store");
});

test("token holdings request works", async () => {
  assert.equal((await handle(post(HOLD), ENV)).status, 200);
  assert.deepEqual(JSON.parse(calls[0].init.body), HOLD);
});

test("only the validated fields are forwarded, never raw client JSON", async () => {
  // different key order and extra whitespace in, canonical rebuilt JSON out
  const raw = `{ "params": [ { "address": "${A}", "category": ["20"] } ], "method": "nr_getTransactionByAddress", "id": 7, "jsonrpc": "2.0" }`;
  await handle(post(raw), ENV);
  assert.equal(calls[0].init.body, JSON.stringify({ jsonrpc: "2.0", id: 7, method: "nr_getTransactionByAddress", params: [{ category: ["20"], address: A }] }));
});

test("a key the upstream echoes is scrubbed", async () => {
  upstreamReply = () => new Response(`{"error":{"message":"bad ${ENV.NODEREAL_API_KEY}"}}`, { status: 200 });
  const text = await (await handle(post(TX), ENV)).text();
  assert.ok(!text.includes(ENV.NODEREAL_API_KEY));
  assert.ok(text.includes("***"));
});

test("upstream refusing OUR key is a 502, not a 401/403 the app could mistake for its own token", async () => {
  for (const status of [401, 403]) {
    upstreamReply = () => new Response("nope", { status });
    const r = await handle(post(TX), ENV);
    assert.equal(r.status, 502);
    assert.equal((await r.json()).code, "proxy_upstream_rejected_key");
  }
});

test("rate limit and server errors pass through", async () => {
  upstreamReply = () => new Response("{}", { status: 429 });
  assert.equal((await handle(post(TX), ENV)).status, 429);
});

test("upstream unreachable is a 502", async () => {
  upstreamReply = () => { throw new Error("boom"); };
  assert.equal((await handle(post(TX), ENV)).status, 502);
});

test("methods other than the two reads are refused, batches too", () => {
  for (const method of ["eth_sendRawTransaction", "eth_call", "nr_getAssetTransfers", "nr_getNFTHoldings", "debug_traceTransaction", "", "NR_GETTOKENHOLDINGS"]) {
    assert.ok(checkRpc({ ...HOLD, method }).error, method);
  }
  assert.ok(checkRpc([HOLD]).error);
  assert.ok(checkRpc([HOLD, TX]).error);
  assert.ok(checkRpc(null).error);
  assert.ok(checkRpc("x").error);
});

test("envelope checks", () => {
  assert.ok(checkRpc({ ...HOLD, jsonrpc: "1.0" }).error);
  assert.ok(checkRpc({ ...HOLD, id: {} }).error);
  assert.ok(checkRpc({ ...HOLD, id: "x".repeat(41) }).error);
  assert.ok(checkRpc({ ...HOLD, extra: 1 }).error);
  assert.ok(checkRpc({ ...HOLD, params: "x" }).error);
  assert.ok(!checkRpc({ ...HOLD, id: "abc" }).error);
});

test("history parameter checks", () => {
  const mk = (o) => ({ ...TX, params: [{ ...TX.params[0], ...o }] });
  assert.ok(!checkRpc(mk({})).error);
  assert.ok(!checkRpc(mk({ category: ["external", "20"] })).error);
  assert.ok(checkRpc(mk({ category: [] })).error);
  assert.ok(checkRpc(mk({ category: ["721"] })).error);
  assert.ok(checkRpc(mk({ category: ["external", "external"] })).error);
  assert.ok(checkRpc(mk({ category: "external" })).error);
  assert.ok(checkRpc(mk({ address: "0x123" })).error);
  assert.ok(checkRpc(mk({ order: "random" })).error);
  assert.ok(checkRpc(mk({ excludeZeroValue: "no" })).error);
  assert.ok(checkRpc(mk({ maxCount: "0x65" })).error);
  assert.ok(checkRpc(mk({ maxCount: "0x0" })).error);
  assert.ok(checkRpc(mk({ maxCount: 100 })).error);
  assert.ok(checkRpc(mk({ fromBlock: "0x1" })).error);
  assert.ok(checkRpc(mk({ pageKey: "x" })).error);
  assert.ok(checkRpc({ ...TX, params: [] }).error);
  assert.ok(checkRpc({ ...TX, params: [TX.params[0], 1] }).error);
  const noAddr = { ...TX.params[0] }; delete noAddr.address;
  assert.ok(checkRpc({ ...TX, params: [noAddr] }).error);
});

test("holdings parameter checks", () => {
  assert.ok(checkRpc({ ...HOLD, params: [A, "0x1"] }).error);
  assert.ok(checkRpc({ ...HOLD, params: ["0x1", "0x1", "0x32"] }).error);
  assert.ok(checkRpc({ ...HOLD, params: [A, "0x0", "0x32"] }).error);
  assert.ok(checkRpc({ ...HOLD, params: [A, "0x1", "0x65"] }).error);
  assert.ok(checkRpc({ ...HOLD, params: [A, 1, 50] }).error);
  assert.ok(checkRpc({ ...HOLD, params: [A, "0x1", "0x32", "extra"] }).error);
});

test("query string, oversized and non-JSON bodies are refused before any upstream call", async () => {
  assert.equal((await handle(post(TX, { path: "/bsc?x=1" }), ENV)).status, 400);
  assert.equal((await handle(post("x".repeat(3000)), ENV)).status, 413);
  assert.equal((await handle(post("not json"), ENV)).status, 400);
  assert.equal(calls.length, 0);
});

test("tokensMatch is exact", async () => {
  assert.equal(await tokensMatch("a", "a"), true);
  assert.equal(await tokensMatch("a", "b"), false);
});
