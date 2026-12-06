// Run with: node --test swaps-worker.test.mjs (Node 20+, no dependencies; the Swaps.xyz API is faked).
import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { handle, route, checkQuery, tokensMatch } from "./swaps-worker.js";

const ENV = { SWAPS_API_KEY: "swaps-secret-key-123", APP_TOKEN: "app-token-abc" };
const A = "0x" + "ab".repeat(20);
const B = "0x" + "cd".repeat(20);
const T = "0x" + "12".repeat(20);
const QUOTE = `srcChainId=8453&srcToken=${A}&dstChainId=42161&dstToken=${B}&amount=10000000&swapDirection=exact-amount-in`;
const ACTION = `actionType=swap-action&sender=${T}&recipient=${T}&srcChainId=8453&srcToken=${A}&dstChainId=42161&dstToken=${B}&amount=10000000&swapDirection=exact-amount-in&slippage=50`;
let calls;
let upstreamReply;

beforeEach(() => {
  calls = [];
  upstreamReply = () => new Response('{"success":true}', { status: 200, headers: { "set-cookie": "x=1", "x-secret": "leak" } });
  globalThis.fetch = async (url, init) => { calls.push({ url, init }); return upstreamReply(url, init); };
});

const get = (path, { token = ENV.APP_TOKEN, headers = {}, method = "GET" } = {}) =>
  new Request("https://proxy.example" + path, { method, headers: { ...(token === null ? {} : { "x-app-token": token }), ...headers } });

test("route(): exactly getQuote and getAction, GET only", () => {
  assert.equal(route("GET", "/getQuote"), "/getQuote");
  assert.equal(route("GET", "/getAction"), "/getAction");
  for (const [m, p] of [["POST", "/getAction"], ["GET", "/getStatus"], ["GET", "/getPaths"], ["GET", "/getChainList"], ["POST", "/registerTxs"],
    ["GET", "/getAction/"], ["GET", "/"], ["GET", "/api/getAction"], ["DELETE", "/getQuote"]]) assert.equal(route(m, p), null, `${m} ${p}`);
});

test("refuses to run without both secrets", async () => {
  for (const env of [{}, { SWAPS_API_KEY: "k" }, { APP_TOKEN: "t" }, undefined]) assert.equal((await handle(get(`/getQuote?${QUOTE}`), env)).status, 500);
  assert.equal(calls.length, 0);
});

test("the app token is required and checked", async () => {
  for (const token of [null, "", "wrong", ENV.APP_TOKEN + "x", ENV.SWAPS_API_KEY]) {
    assert.equal((await handle(get(`/getQuote?${QUOTE}`, { token }), ENV)).status, 401, String(token));
  }
  assert.equal(calls.length, 0);
});

test("unknown paths are 404, never forwarded", async () => {
  for (const token of [ENV.APP_TOKEN, null]) assert.equal((await handle(get("/getStatus?x=1", { token }), ENV)).status, 404);
  assert.equal((await handle(get(`/getAction?${ACTION}`, { method: "POST" }), ENV)).status, 404);
  assert.equal(calls.length, 0);
});

test("getAction: key injected, validated params forwarded, client headers not forwarded", async () => {
  const r = await handle(get(`/getAction?${ACTION}`, { headers: { cookie: "c=1", authorization: "Bearer x" } }), ENV);
  assert.equal(r.status, 200);
  const { url, init } = calls[0];
  assert.ok(url.startsWith("https://api-v2.swaps.xyz/api/getAction?actionType=swap-action&sender="));
  assert.ok(url.includes(`recipient=${T}`) && url.includes("slippage=50") && url.includes("swapDirection=exact-amount-in"));
  assert.equal(init.headers["x-api-key"], ENV.SWAPS_API_KEY);
  assert.equal(init.method, "GET");
  assert.equal(init.redirect, "manual");
  assert.ok(!JSON.stringify(init.headers).includes("Bearer"));
  assert.ok(!url.includes(ENV.SWAPS_API_KEY));
  assert.equal(r.headers.get("set-cookie"), null);
  assert.equal(r.headers.get("x-secret"), null);
  assert.equal(r.headers.get("cache-control"), "no-store");
});

test("getQuote works and takes no sender, recipient or action type", async () => {
  assert.equal((await handle(get(`/getQuote?${QUOTE}&slippage=50`), ENV)).status, 200);
  assert.ok(calls[0].url.startsWith("https://api-v2.swaps.xyz/api/getQuote?"));
  for (const extra of [`sender=${T}`, `recipient=${T}`, "actionType=swap-action"]) {
    assert.equal((await handle(get(`/getQuote?${QUOTE}&${extra}`), ENV)).status, 400, extra);
  }
});

test("dangerous options are refused, not dropped", async () => {
  const bad = ["actionType=evm-calldata-tx", "actionType=polymarket", `to=${A}`, "data=0xdeadbeef", "value=1", "erc20Amount=1", `erc20Spender=${A}`,
    `refundTo=${A}`, `appFees=[{"bps":50,"receiverAddress":"${A}"}]`, "returnDepositAddress=true", "gasless=true", `solanaSponsor=${A}`, "bridgeIds=across",
    "userId=1", "side=buy", "tokenID=1", "orderType=FOK", "tickSize=0.01", "negRisk=true", "apikey=1", "x-api-key=1"];
  for (const extra of bad) {
    const q = extra.startsWith("actionType=") ? ACTION.replace("actionType=swap-action", extra) : `${ACTION}&${extra}`;
    const r = await handle(get(`/getAction?${q}`), ENV);
    assert.equal(r.status, 400, extra);
  }
  assert.equal(calls.length, 0);
});

test("checkQuery(): value checks and required parameters", () => {
  const c = (p, q) => checkQuery(p, new URLSearchParams(q));
  assert.ok(!c("/getAction", ACTION).error);
  assert.ok(!c("/getAction", ACTION.replace(`srcToken=${A}`, "srcToken=native")).error);
  assert.ok(!c("/getAction", ACTION.replace("srcChainId=8453", "srcChainId=56")).error);
  assert.ok(c("/getAction", ACTION.replace("srcChainId=8453", "srcChainId=10")).error);        // unsupported chain
  assert.ok(c("/getAction", ACTION.replace("srcChainId=8453", "srcChainId=base")).error);
  assert.ok(c("/getAction", ACTION.replace(`srcToken=${A}`, "srcToken=ETH")).error);
  assert.ok(c("/getAction", ACTION.replace(`sender=${T}`, "sender=0x123")).error);
  assert.ok(c("/getAction", ACTION.replace(`sender=${T}`, `sender=${"So1".repeat(12)}`)).error); // non-EVM address
  assert.ok(c("/getAction", ACTION.replace("amount=10000000", "amount=0")).error);
  assert.ok(c("/getAction", ACTION.replace("amount=10000000", "amount=1e7")).error);
  assert.ok(c("/getAction", ACTION.replace("swapDirection=exact-amount-in", "swapDirection=exact-amount-out")).error);
  for (const s of ["301", "10000", "-1", "5.5", "abc", ""]) assert.ok(c("/getAction", ACTION.replace("slippage=50", `slippage=${s}`)).error, "slippage " + s);
  for (const s of ["0", "50", "300"]) assert.ok(!c("/getAction", ACTION.replace("slippage=50", `slippage=${s}`)).error, "slippage " + s);
  for (const k of ["actionType", "sender", "srcChainId", "srcToken", "dstChainId", "dstToken", "amount", "swapDirection", "slippage"]) {
    const without = ACTION.split("&").filter((p) => !p.startsWith(k + "=")).join("&");
    assert.ok(c("/getAction", without).error, "missing " + k);
  }
  assert.ok(c("/getAction", ACTION + `&sender=${T}`).error); // repeated
  assert.ok(c("/getAction", ACTION.replace("dstChainId=42161", "dstChainId=8453").replace(`dstToken=${B}`, `dstToken=${A}`)).error); // same asset
});

test("the Swaps.xyz key never reaches the app, even if echoed", async () => {
  upstreamReply = () => new Response(`{"error":"bad key ${ENV.SWAPS_API_KEY}"}`, { status: 400 });
  const text = await (await handle(get(`/getAction?${ACTION}`), ENV)).text();
  assert.ok(!text.includes(ENV.SWAPS_API_KEY));
  assert.ok(text.includes("***"));
});

test("upstream refusing OUR key is a 502; geo-block and other errors pass through", async () => {
  upstreamReply = () => new Response('{"success":false,"error":{"code":"INVALID_API_KEY"}}', { status: 401 });
  const r = await handle(get(`/getAction?${ACTION}`), ENV);
  assert.equal(r.status, 502);
  assert.equal((await r.json()).code, "proxy_upstream_rejected_key");
  upstreamReply = () => new Response('{"success":false,"error":{"code":"GEO_BLOCKED"}}', { status: 403 });
  assert.equal((await handle(get(`/getAction?${ACTION}`), ENV)).status, 403);
  upstreamReply = () => new Response("{}", { status: 400 });
  assert.equal((await handle(get(`/getAction?${ACTION}`), ENV)).status, 400);
});

test("upstream unreachable is a 502", async () => {
  upstreamReply = () => { throw new Error("boom"); };
  assert.equal((await handle(get(`/getAction?${ACTION}`), ENV)).status, 502);
});

test("tokensMatch is exact", async () => {
  assert.equal(await tokensMatch("a", "a"), true);
  assert.equal(await tokensMatch("a", "b"), false);
});
