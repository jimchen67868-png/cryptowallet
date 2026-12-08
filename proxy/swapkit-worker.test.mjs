// Run with: node --test swapkit-worker.test.mjs (Node 20+, no dependencies; SwapKit is faked).
import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { handle, checkQuote, checkSwap, tokensMatch } from "./swapkit-worker.js";

const ENV = { SWAPKIT_API_KEY: "swapkit-secret-key-123", APP_TOKEN: "app-token-abc" };
const ME = "0x" + "ab".repeat(20);
const QUOTE = { sellAsset: "BASE.USDC-0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", buyAsset: "ARB.USDC-0xaf88d065e77c8cC2239327C5EDb3A432268e5831", sellAmount: "10", sourceAddress: ME, destinationAddress: ME, slippage: 1 };
const SWAP = { routeId: "14ddcf49-4adb-4817-a55e-1bfb1296283d", sourceAddress: ME, destinationAddress: ME, disableBalanceCheck: true };
let calls;
let upstreamReply;

beforeEach(() => {
  calls = [];
  upstreamReply = () => new Response('{"routes":[]}', { status: 200, headers: { "set-cookie": "x=1", "x-secret": "leak" } });
  globalThis.fetch = async (url, init) => { calls.push({ url, init }); return upstreamReply(url, init); };
});

const post = (path, body, { token = ENV.APP_TOKEN, method = "POST" } = {}) =>
  new Request("https://proxy.example" + path, { method, headers: token === null ? {} : { "x-app-token": token }, body: method === "GET" ? undefined : (typeof body === "string" ? body : JSON.stringify(body)) });

test("refuses to run without both secrets", async () => {
  for (const env of [{}, { SWAPKIT_API_KEY: "k" }, { APP_TOKEN: "t" }, undefined]) assert.equal((await handle(post("/v3/quote", QUOTE), env)).status, 500);
  assert.equal(calls.length, 0);
});

test("only POST /v3/quote and /v3/swap exist", async () => {
  for (const [path, method] of [["/v3/track", "POST"], ["/tokens", "GET"], ["/v3/quote", "GET"], ["/v3/swap/", "POST"], ["/", "POST"], ["/providers", "GET"], ["/v3/quote?x=1", "GET"]]) {
    assert.equal((await handle(post(path, QUOTE, { method }), ENV)).status, 404, `${method} ${path}`);
  }
  assert.equal(calls.length, 0);
});

test("the app token is required and checked", async () => {
  for (const token of [null, "", "wrong", ENV.APP_TOKEN + "x", ENV.SWAPKIT_API_KEY]) assert.equal((await handle(post("/v3/quote", QUOTE, { token }), ENV)).status, 401, String(token));
  assert.equal(calls.length, 0);
});

test("quote: key injected, a clean rebuilt body is forwarded, client headers are not", async () => {
  const r = await handle(post("/v3/quote", QUOTE), ENV);
  assert.equal(r.status, 200);
  assert.equal(calls[0].url, "https://api.swapkit.dev/v3/quote");
  assert.equal(calls[0].init.method, "POST");
  assert.equal(calls[0].init.headers["x-api-key"], ENV.SWAPKIT_API_KEY);
  assert.equal(calls[0].init.redirect, "manual");
  assert.deepEqual(JSON.parse(calls[0].init.body), QUOTE);
  assert.equal(r.headers.get("set-cookie"), null);
  assert.equal(r.headers.get("cache-control"), "no-store");
  // key order and whitespace in, canonical JSON out
  await handle(post("/v3/quote", `{ "slippage": 1, "destinationAddress": "${ME}", "sourceAddress": "${ME}", "sellAmount": "10", "buyAsset": "${QUOTE.buyAsset}", "sellAsset": "${QUOTE.sellAsset}" }`), ENV);
  assert.equal(calls[1].init.body, JSON.stringify(QUOTE));
});

test("swap: forwarded the same way", async () => {
  assert.equal((await handle(post("/v3/swap", SWAP), ENV)).status, 200);
  assert.equal(calls[0].url, "https://api.swapkit.dev/v3/swap");
  assert.deepEqual(JSON.parse(calls[0].init.body), SWAP);
});

test("quote: dangerous or unknown fields are refused, not dropped", () => {
  const bad = [{ affiliateFee: 1000 }, { quoteType: "EXACT_OUTPUT" }, { quoteType: "FLEX_INPUT" }, { buyAmount: "5" }, { usePrivacyMode: true }, { enableSweep: true },
    { cfBoost: true }, { gasCheck: true }, { refundAddress: "0x" + "cd".repeat(20) }, { refundAddressSetting: "STRICT" }, { apiKey: "x" }, { sourceAddress: ME + ";" + ME },
    { slippage: 3.01 }, { slippage: 0 }, { slippage: "1" }, { providers: [] }, { providers: ["thorchain"] }, { providers: ["A".repeat(40)] }, { txHints: ["other"] }, { txHints: [] }, { maxExecutionTime: 5 }];
  for (const extra of bad) assert.ok(checkQuote({ ...QUOTE, ...extra }).error, JSON.stringify(extra));
});

test("quote: good optional fields pass", () => {
  assert.ok(!checkQuote({ ...QUOTE, refundAddress: ME, providers: ["THORCHAIN", "NEAR"], txHints: ["transferWithMemo", "contractCall"], maxExecutionTime: 3600 }).error);
  assert.ok(!checkQuote({ sellAsset: "BTC.BTC", buyAsset: "ETH.ETH", sellAmount: "0.001" }).error);
  assert.ok(!checkQuote({ ...QUOTE, slippage: 3 }).error);
});

test("quote: value checks and required fields", () => {
  const q = (o) => checkQuote({ ...QUOTE, ...o });
  assert.ok(q({ sellAsset: "usdc" }).error);
  assert.ok(q({ sellAsset: "BASE.USDC-0x123" }).error);
  assert.ok(q({ buyAsset: QUOTE.sellAsset }).error);                // same asset
  for (const a of ["0", "0.0", "-1", "1e2", "abc", "", "1.", ".5", "10000000000000000"]) assert.ok(q({ sellAmount: a }).error, "amount " + a);
  for (const a of ["10", "0.5", "123.456", "0.000000000000000001"]) assert.ok(!q({ sellAmount: a }).error, "amount " + a);
  assert.ok(q({ sourceAddress: "0x123" }).error);
  assert.ok(q({ destinationAddress: 5 }).error);
  for (const k of ["sellAsset", "buyAsset", "sellAmount"]) { const o = { ...QUOTE }; delete o[k]; assert.ok(checkQuote(o).error, "missing " + k); }
  assert.ok(checkQuote([QUOTE]).error);
  assert.ok(checkQuote(null).error);
});

test("swap: bypass flags and bad values are refused", () => {
  const bad = [{ disableSecurityChecks: true }, { allowSmartContractSender: true }, { allowSmartContractReceiver: true }, { overrideSlippage: true }, { slippageSetting: "OVERRIDE" },
    { enableSweep: true }, { quoteType: "EXACT_INPUT" }, { gasCheck: true }, { refundAddress: "0x" + "cd".repeat(20) }, { disableBalanceCheck: "yes" }, { previousTxData: "SOME" },
    { includeNonWitnessUtxo: true }, { routeId: "not-a-uuid" }, { sourceAddress: ME + ";" + ME }];
  for (const extra of bad) assert.ok(checkSwap({ ...SWAP, ...extra }).error, JSON.stringify(extra));
  assert.ok(!checkSwap({ ...SWAP, slippageSetting: "STRICT", includeAttestation: true, disableEstimate: true, disableBuildTx: false, refundAddress: ME, previousTxData: "AUTO" }).error);
  for (const k of ["routeId", "sourceAddress", "destinationAddress"]) { const o = { ...SWAP }; delete o[k]; assert.ok(checkSwap(o).error, "missing " + k); }
});

test("bad bodies are refused before any upstream call", async () => {
  assert.equal((await handle(post("/v3/quote", "not json"), ENV)).status, 400);
  assert.equal((await handle(post("/v3/quote", "x".repeat(5000)), ENV)).status, 413);
  assert.equal((await handle(post("/v3/quote", { ...QUOTE, affiliateFee: 5 }), ENV)).status, 400);
  assert.equal((await handle(post("/v3/swap", { ...SWAP, disableSecurityChecks: true }), ENV)).status, 400);
  assert.equal(calls.length, 0);
});

test("the SwapKit key never reaches the app, even if echoed", async () => {
  upstreamReply = () => new Response(`{"error":"bad key ${ENV.SWAPKIT_API_KEY}"}`, { status: 400 });
  const text = await (await handle(post("/v3/quote", QUOTE), ENV)).text();
  assert.ok(!text.includes(ENV.SWAPKIT_API_KEY));
  assert.ok(text.includes("***"));
});

test("upstream refusing OUR key is a 502; other errors pass through", async () => {
  upstreamReply = () => new Response('{"error":"Invalid API key"}', { status: 401 });
  const r = await handle(post("/v3/quote", QUOTE), ENV);
  assert.equal(r.status, 502);
  assert.equal((await r.json()).code, "proxy_upstream_rejected_key");
  for (const status of [400, 403, 404, 429, 451]) {
    upstreamReply = () => new Response("{}", { status });
    assert.equal((await handle(post("/v3/quote", QUOTE), ENV)).status, status);
  }
});

test("upstream unreachable is a 502", async () => {
  upstreamReply = () => { throw new Error("boom"); };
  assert.equal((await handle(post("/v3/quote", QUOTE), ENV)).status, 502);
});

test("tokensMatch is exact", async () => {
  assert.equal(await tokensMatch("a", "a"), true);
  assert.equal(await tokensMatch("a", "b"), false);
});
