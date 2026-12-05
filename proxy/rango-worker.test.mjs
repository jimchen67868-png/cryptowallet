// Run with: node --test rango-worker.test.mjs (Node 20+, no dependencies; the Rango API is faked).
import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { handle, route, checkQuery, tokensMatch } from "./rango-worker.js";

const ENV = { RANGO_API_KEY: "rango-secret-key-123", APP_TOKEN: "app-token-abc" };
const A = "0x" + "ab".repeat(20);
const USDC = "BSC.USDC--0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d";
const USDT = "BSC.USDT--0x55d398326f99059fF775485246999027B3197955";
const QUOTE = `from=${USDC}&to=${USDT}&amount=10000000000000000`;
const SWAP = `${QUOTE}&fromAddress=${A}&toAddress=${A}&slippage=1.5&disableEstimate=true`;
let calls;
let upstreamReply;

beforeEach(() => {
  calls = [];
  upstreamReply = () => new Response('{"resultType":"OK"}', { status: 200, headers: { "set-cookie": "x=1", "x-secret": "leak" } });
  globalThis.fetch = async (url, init) => { calls.push({ url, init }); return upstreamReply(url, init); };
});

const get = (path, { token = ENV.APP_TOKEN, headers = {} } = {}) =>
  new Request("https://proxy.example" + path, { method: "GET", headers: { ...(token === null ? {} : { "x-app-token": token }), ...headers } });

test("route(): exactly quote and swap, GET only", () => {
  assert.equal(route("GET", "/basic/quote"), "/basic/quote");
  assert.equal(route("GET", "/basic/swap"), "/basic/swap");
  const no = [["POST", "/basic/swap"], ["GET", "/basic/status"], ["GET", "/basic/meta"], ["GET", "/basic/quote/"], ["GET", "/basic/swap/x"],
    ["GET", "/"], ["GET", "/basic/balance"], ["GET", "/tx/check-status"], ["DELETE", "/basic/quote"]];
  for (const [m, p] of no) assert.equal(route(m, p), null, `${m} ${p}`);
});

test("refuses to run without both secrets or with a bad RANGO_BASE", async () => {
  for (const env of [{}, { RANGO_API_KEY: "k" }, { APP_TOKEN: "t" }, undefined, { ...ENV, RANGO_BASE: "https://evil.example" },
    { ...ENV, RANGO_BASE: "http://api.rango.exchange" }, { ...ENV, RANGO_BASE: "https://api.rango.exchange.evil.example" }]) {
    assert.equal((await handle(get(`/basic/quote?${QUOTE}`), env)).status, 500);
  }
  assert.equal(calls.length, 0);
});

test("the app token is required and checked", async () => {
  for (const token of [null, "", "wrong", ENV.APP_TOKEN + "x", ENV.RANGO_API_KEY]) {
    const r = await handle(get(`/basic/quote?${QUOTE}`, { token }), ENV);
    assert.equal(r.status, 401, String(token));
  }
  assert.equal(calls.length, 0);
});

test("unknown paths are 404 with or without a token, never forwarded", async () => {
  for (const token of [ENV.APP_TOKEN, null]) assert.equal((await handle(get("/basic/status?x=1", { token }), ENV)).status, 404);
  assert.equal(calls.length, 0);
});

test("quote: key added by the proxy, only validated params forwarded, client headers not forwarded", async () => {
  const r = await handle(get(`/basic/quote?${QUOTE}&slippage=1.5`, { headers: { cookie: "c=1", authorization: "Bearer x" } }), ENV);
  assert.equal(r.status, 200);
  const { url, init } = calls[0];
  assert.equal(url, `https://api.rango.exchange/basic/quote?from=${encodeURIComponent(USDC)}&to=${encodeURIComponent(USDT)}&amount=10000000000000000&slippage=1.5&apiKey=${ENV.RANGO_API_KEY}`);
  assert.equal(init.method, "GET");
  assert.equal(init.redirect, "manual");
  assert.ok(!JSON.stringify(init.headers).includes("Bearer"));
  assert.equal(r.headers.get("set-cookie"), null);
  assert.equal(r.headers.get("x-secret"), null);
  assert.equal(r.headers.get("cache-control"), "no-store");
});

test("RANGO_BASE can select the public test host", async () => {
  await handle(get(`/basic/quote?${QUOTE}`), { ...ENV, RANGO_BASE: "https://public-api.rango.exchange/" });
  assert.ok(calls[0].url.startsWith("https://public-api.rango.exchange/basic/quote?"));
});

test("swap needs both addresses and forwards them", async () => {
  assert.equal((await handle(get(`/basic/swap?${SWAP}`), ENV)).status, 200);
  assert.ok(calls[0].url.includes("fromAddress=") && calls[0].url.includes("toAddress=") && calls[0].url.includes("disableEstimate=true"));
  assert.equal((await handle(get(`/basic/swap?${QUOTE}`), ENV)).status, 400);
});

test("the Rango key never reaches the app, even if Rango echoes it", async () => {
  upstreamReply = () => new Response(`{"error":"bad request for apiKey=${ENV.RANGO_API_KEY}"}`, { status: 400 });
  const r = await handle(get(`/basic/quote?${QUOTE}`), ENV);
  assert.equal(r.status, 400);
  const text = await r.text();
  assert.ok(!text.includes(ENV.RANGO_API_KEY));
  assert.ok(text.includes("***"));
});

test("checkQuery(): options that could redirect, charge or need the user's IP are refused, not dropped", () => {
  const bad = ["referrerAddress=" + A, "referrerFee=1", "messagingProtocols=x", "swappers=x", "apiKey=1", "contractCall=true", "infiniteApprove=true",
    "from=BSC.BNB", "disableEstimate=true"];
  for (const extra of bad) assert.ok(checkQuery("/basic/quote", new URLSearchParams(`${QUOTE}&${extra}`)).error, extra);
  assert.ok(checkQuery("/basic/swap", new URLSearchParams(`${SWAP}&fromAddress=${A}`)).error); // repeated
  assert.ok(checkQuery("/basic/swap", new URLSearchParams(`${SWAP}&infiniteApprove=true`)).error);
  assert.ok(checkQuery("/basic/quote", new URLSearchParams(`${QUOTE}&toAddress=${A}`)).error, "quote does not take addresses");
});

test("checkQuery(): value checks", () => {
  const ok = (p, q) => !checkQuery(p, new URLSearchParams(q)).error;
  assert.ok(ok("/basic/quote", QUOTE));
  assert.ok(ok("/basic/quote", QUOTE.replace(USDC, "BSC.BNB")));
  assert.ok(ok("/basic/quote", QUOTE.replace(USDC, "AVAX_CCHAIN.USDT.E--0xc7198437980c041c805a1edcba50c1ce5db95118")));
  assert.ok(ok("/basic/quote", QUOTE.replace(USDC, "AVAX_CCHAIN--0xc7198437980c041c805a1edcba50c1ce5db95118")));
  assert.ok(!ok("/basic/quote", QUOTE.replace(USDC, "bsc.usdc")));
  assert.ok(!ok("/basic/quote", QUOTE.replace(USDC, "BSC.BNB&x=1")));
  assert.ok(!ok("/basic/quote", QUOTE.replace(USDC, "BSC.USDC--0x123")));
  assert.ok(!ok("/basic/quote", QUOTE.replace("amount=10000000000000000", "amount=0")));
  assert.ok(!ok("/basic/quote", QUOTE.replace("amount=10000000000000000", "amount=1e16")));
  assert.ok(!ok("/basic/quote", QUOTE.replace("amount=10000000000000000", "amount=-1")));
  for (const s of ["0", "5.01", "6", "100", "-1", "1e1", "abc", ".5"]) assert.ok(!ok("/basic/quote", `${QUOTE}&slippage=${s}`), "slippage " + s);
  for (const s of ["0.5", "1", "1.5", "5", "2.25"]) assert.ok(ok("/basic/quote", `${QUOTE}&slippage=${s}`), "slippage " + s);
  assert.ok(!ok("/basic/swap", SWAP.replace(`fromAddress=${A}`, "fromAddress=0x1")));
  assert.ok(!ok("/basic/swap", SWAP.replace("disableEstimate=true", "disableEstimate=yes")));
  for (const k of ["from", "to", "amount"]) {
    const without = QUOTE.split("&").filter((p) => !p.startsWith(k + "=")).join("&");
    assert.ok(!ok("/basic/quote", without), "missing " + k);
  }
});

test("a bad query is 400 and nothing is forwarded", async () => {
  const r = await handle(get(`/basic/quote?${QUOTE}&referrerFee=1`), ENV);
  assert.equal(r.status, 400);
  assert.equal(calls.length, 0);
});

test("upstream unreachable is a 502", async () => {
  upstreamReply = () => { throw new Error("boom"); };
  assert.equal((await handle(get(`/basic/quote?${QUOTE}`), ENV)).status, 502);
});

test("tokensMatch is exact", async () => {
  assert.equal(await tokensMatch("a", "a"), true);
  assert.equal(await tokensMatch("a", "b"), false);
});
