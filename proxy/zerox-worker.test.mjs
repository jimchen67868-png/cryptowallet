// Run with: node --test zerox-worker.test.mjs (Node 20+, no dependencies; the 0x API is faked).
import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { handle, route, checkQuery, tokensMatch } from "./zerox-worker.js";

const ENV = { ZEROX_API_KEY: "zerox-secret-key-123", APP_TOKEN: "app-token-abc" };
const A = "0x" + "ab".repeat(20);
const B = "0x" + "cd".repeat(20);
const T = "0x" + "12".repeat(20);
const GOOD = `chainId=8453&sellToken=${A}&buyToken=${B}&sellAmount=1000000&taker=${T}`;
let calls;
let upstreamReply;

beforeEach(() => {
  calls = [];
  upstreamReply = () => new Response('{"liquidityAvailable":true}', { status: 200, headers: { "set-cookie": "x=1", "x-secret": "leak" } });
  globalThis.fetch = async (url, init) => { calls.push({ url, init }); return upstreamReply(url, init); };
});

const req = (method, path, { token = ENV.APP_TOKEN, headers = {} } = {}) =>
  new Request("https://proxy.example" + path, { method, headers: { ...(token === null ? {} : { "x-app-token": token }), ...headers } });
const get = (path, opts) => req("GET", path, opts);

test("route(): exactly the two allowance-holder calls and the cross-chain quote, GET only", () => {
  assert.equal(route("GET", "/cross-chain/quotes"), "/cross-chain/quotes");
  assert.equal(route("POST", "/cross-chain/quotes"), null);
  assert.equal(route("GET", "/cross-chain/quotes/"), null);
  assert.equal(route("GET", "/cross-chain/stream-quotes"), null);
  assert.equal(route("GET", "/cross-chain/tx-history-beta"), null);
  assert.equal(route("GET", "/swap/allowance-holder/price"), "/swap/allowance-holder/price");
  assert.equal(route("GET", "/swap/allowance-holder/quote"), "/swap/allowance-holder/quote");
  const no = [["POST", "/swap/allowance-holder/quote"], ["GET", "/swap/permit2/quote"], ["GET", "/swap/permit2/price"], ["GET", "/swap/allowance-holder/quote/"],
    ["GET", "/swap/allowance-holder"], ["GET", "/gasless/quote"], ["GET", "/sources"], ["GET", "/"], ["GET", "/swap/allowance-holder/quote/extra"], ["DELETE", "/swap/allowance-holder/price"]];
  for (const [m, p] of no) assert.equal(route(m, p), null, `${m} ${p}`);
});

test("refuses to run without both secrets", async () => {
  for (const env of [{}, { ZEROX_API_KEY: "k" }, { APP_TOKEN: "t" }, undefined]) {
    assert.equal((await handle(get(`/swap/allowance-holder/quote?${GOOD}`), env)).status, 500);
  }
  assert.equal(calls.length, 0);
});

test("the app token is required and checked", async () => {
  for (const token of [null, "", "wrong", ENV.APP_TOKEN + "x", ENV.ZEROX_API_KEY]) {
    const r = await handle(get(`/swap/allowance-holder/quote?${GOOD}`, { token }), ENV);
    assert.equal(r.status, 401, String(token));
    assert.equal((await r.json()).code, "proxy_unauthorized");
  }
  assert.equal(calls.length, 0);
});

test("unknown paths are 404 with or without a token, never forwarded", async () => {
  for (const token of [ENV.APP_TOKEN, null]) assert.equal((await handle(get("/sources?chainId=1", { token }), ENV)).status, 404);
  assert.equal((await handle(req("POST", `/swap/allowance-holder/quote?${GOOD}`), ENV)).status, 404);
  assert.equal(calls.length, 0);
});

test("good quote: key and version injected, only validated params forwarded, client headers not forwarded", async () => {
  const r = await handle(get(`/swap/allowance-holder/quote?${GOOD}&slippageBps=100`, { headers: { cookie: "c=1", authorization: "Bearer x" } }), ENV);
  assert.equal(r.status, 200);
  assert.equal(calls.length, 1);
  const { url, init } = calls[0];
  assert.equal(url, `https://api.0x.org/swap/allowance-holder/quote?chainId=8453&sellToken=${A}&buyToken=${B}&sellAmount=1000000&taker=${T}&slippageBps=100`);
  assert.equal(init.headers["0x-api-key"], ENV.ZEROX_API_KEY);
  assert.equal(init.headers["0x-version"], "v2");
  assert.equal(init.method, "GET");
  assert.equal(init.redirect, "manual");
  assert.ok(!JSON.stringify(init.headers).includes("Bearer"));
  assert.equal(r.headers.get("set-cookie"), null);
  assert.equal(r.headers.get("x-secret"), null);
  assert.equal(r.headers.get("cache-control"), "no-store");
});

test("price works the same way", async () => {
  const r = await handle(get(`/swap/allowance-holder/price?${GOOD}`), ENV);
  assert.equal(r.status, 200);
  assert.ok(calls[0].url.startsWith("https://api.0x.org/swap/allowance-holder/price?"));
});

test("the 0x key never appears in anything returned to the app", async () => {
  upstreamReply = () => new Response('{"code":"x"}', { status: 403 });
  const r = await handle(get(`/swap/allowance-holder/quote?${GOOD}`), ENV);
  assert.equal(r.status, 403); // upstream status passed through
  assert.ok(!(await r.text()).includes(ENV.ZEROX_API_KEY));
});

test("checkQuery(): parameters that could redirect or charge are refused, not dropped", () => {
  const bad = [
    `${GOOD}&swapFeeRecipient=${A}`, `${GOOD}&recipient=${A}`, `${GOOD}&txOrigin=${A}`, `${GOOD}&swapFeeBps=100`, `${GOOD}&excludedSources=X`,
    `${GOOD}&sellEntireBalance=true`, `${GOOD}&apikey=1`, `${GOOD}&taker=${A}`, // taker repeated
  ];
  for (const q of bad) assert.ok(checkQuery("/swap/allowance-holder/quote", new URLSearchParams(q)).error, q);
});

test("checkQuery(): value checks and required parameters", () => {
  const ok = (q) => !checkQuery("/swap/allowance-holder/quote", new URLSearchParams(q)).error;
  assert.ok(ok(GOOD));
  assert.ok(!ok(GOOD.replace("chainId=8453", "chainId=10")));        // unsupported chain
  assert.ok(!ok(GOOD.replace("chainId=8453", "chainId=08453")));
  assert.ok(!ok(GOOD.replace(`sellToken=${A}`, "sellToken=ETH")));   // symbols are not addresses
  assert.ok(!ok(GOOD.replace("sellAmount=1000000", "sellAmount=0")));
  assert.ok(!ok(GOOD.replace("sellAmount=1000000", "sellAmount=1e6")));
  assert.ok(!ok(GOOD.replace("sellAmount=1000000", "sellAmount=-5")));
  assert.ok(!ok(GOOD.replace("sellAmount=1000000", "sellAmount=1.5")));
  assert.ok(!ok(GOOD.replace(`taker=${T}`, "taker=0x123")));
  assert.ok(!ok(GOOD + "&slippageBps=10001"));
  assert.ok(!ok(GOOD + "&slippageBps=-1"));
  assert.ok(ok(GOOD + "&slippageBps=0"));
  assert.ok(ok(GOOD + "&slippageBps=10000"));
  for (const k of ["chainId", "sellToken", "buyToken", "sellAmount", "taker"]) {
    const without = GOOD.split("&").filter((p) => !p.startsWith(k + "=")).join("&");
    assert.ok(!ok(without), "missing " + k);
  }
  assert.ok(ok(GOOD.replace(`sellToken=${A}`, "sellToken=0xEeeeeEeeeEeEeeEeEeEeeEEEeeeeEeeeeeeeEEeE"))); // native coin placeholder
});

test("a bad query is 400 and nothing is forwarded", async () => {
  const r = await handle(get(`/swap/allowance-holder/quote?${GOOD}&swapFeeRecipient=${A}`), ENV);
  assert.equal(r.status, 400);
  assert.equal((await r.json()).code, "proxy_bad_request");
  assert.equal(calls.length, 0);
});

test("upstream unreachable is a 502", async () => {
  upstreamReply = () => { throw new Error("boom"); };
  assert.equal((await handle(get(`/swap/allowance-holder/quote?${GOOD}`), ENV)).status, 502);
});

test("tokensMatch is exact", async () => {
  assert.equal(await tokensMatch("a", "a"), true);
  assert.equal(await tokensMatch("a", "b"), false);
  assert.equal(await tokensMatch("", "x"), false);
});

// ---- 0x Cross-Chain API (beta) ----
const CROSS = `originChain=8453&destinationChain=42161&sellToken=${A}&buyToken=${B}&sellAmount=10000000&originAddress=${T}&sortQuotesBy=price`;

test("cross-chain quote: forwarded with the key but WITHOUT the swap version header", async () => {
  const r = await handle(get(`/cross-chain/quotes?${CROSS}&slippageBps=50&maxNumQuotes=3&destinationAddress=${T}`), ENV);
  assert.equal(r.status, 200);
  const { url, init } = calls[0];
  assert.equal(url, `https://api.0x.org/cross-chain/quotes?originChain=8453&destinationChain=42161&sellToken=${A}&buyToken=${B}&sellAmount=10000000&originAddress=${T}&sortQuotesBy=price&slippageBps=50&maxNumQuotes=3&destinationAddress=${T}`);
  assert.equal(init.headers["0x-api-key"], ENV.ZEROX_API_KEY);
  assert.equal(init.headers["0x-version"], undefined);
  assert.equal(init.redirect, "manual");
});

test("cross-chain: needs the token, and fees, bridge lists and Solana options are refused", async () => {
  assert.equal((await handle(get(`/cross-chain/quotes?${CROSS}`, { token: "wrong" }), ENV)).status, 401);
  for (const extra of [`feeBps=100`, `feeRecipient=${A}`, `feeToken=${A}`, `includedBridges=x`, `excludedBridges=x`, `excludedSwapSources=x`,
    `gasPayer=${A}`, `solanaEphemeralSignerPubkey=x`, `taker=${T}`, `chainId=8453`, `maxNumQuotes=11`, `maxNumQuotes=0`, `sortQuotesBy=other`, `slippageBps=10001`]) {
    const r = await handle(get(`/cross-chain/quotes?${CROSS}&${extra}`), ENV);
    assert.equal(r.status, 400, extra);
  }
  assert.equal(calls.length, 0);
});

test("checkQuery(): cross-chain values and required parameters", () => {
  const c = (q) => checkQuery("/cross-chain/quotes", new URLSearchParams(q));
  assert.ok(!c(CROSS).error);
  assert.ok(!c(CROSS.replace("originChain=8453", "originChain=1")).error);
  assert.ok(c(CROSS.replace("originChain=8453", "originChain=base")).error);       // names are refused, ids only
  assert.ok(c(CROSS.replace("originChain=8453", "originChain=10")).error);          // unsupported chain
  assert.ok(c(CROSS.replace("destinationChain=42161", "destinationChain=8453")).error); // same chain
  assert.ok(c(CROSS.replace(`originAddress=${T}`, "originAddress=0x123")).error);
  assert.ok(c(CROSS.replace("sellAmount=10000000", "sellAmount=0")).error);
  for (const k of ["originChain", "destinationChain", "sellToken", "buyToken", "sellAmount", "originAddress", "sortQuotesBy"]) {
    const without = CROSS.split("&").filter((p) => !p.startsWith(k + "=")).join("&");
    assert.ok(c(without).error, "missing " + k);
  }
  assert.ok(c(CROSS + "&sortQuotesBy=speed").error); // repeated
});
