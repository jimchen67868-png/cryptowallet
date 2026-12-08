// SwapKit API proxy for the wallet, as a Cloudflare Worker. Same idea as the other Workers: the API key lives here (SwapKit authenticates with an
// `x-api-key` header), never in the app or in GitHub.
//
// Accepts exactly two calls, both POST with a JSON body, and forwards a CLEAN REBUILT COPY of the checked body:
//   POST /v3/quote -> https://api.swapkit.dev/v3/quote
//   POST /v3/swap  -> https://api.swapkit.dev/v3/swap
// Every field is checked; anything not listed is refused (never silently dropped). In particular these are refused: affiliateFee (a fee to an
// address of the caller's choice), quoteType, buyAmount and EXACT_OUTPUT, usePrivacyMode, enableSweep, cfBoost, gasCheck, any refund address that
// is not the sender (funds of a failed swap must come back to you), multi-address sources (";"), and on /v3/swap the safety-bypass flags
// (disableSecurityChecks, allowSmartContractSender/Receiver, overrideSlippage and slippageSetting OVERRIDE).
// The app must send X-App-Token (a separate, revocable secret, not the SwapKit key). Secrets: SWAPKIT_API_KEY and APP_TOKEN.

const UPSTREAM = "https://api.swapkit.dev";
const UPSTREAM_TIMEOUT_MS = 20000;
const MAX_BODY_BYTES = 4096;

const ASSET = /^[A-Z0-9]{2,10}\.[A-Za-z0-9_./]{1,24}(-[A-Za-z0-9]{20,66})?$/; // CHAIN.TICKER or CHAIN.TICKER-contractAddress
const ADDRESS = /^[A-Za-z0-9]{25,100}$/;
const AMOUNT = /^(?:0\.[0-9]{1,18}|[1-9][0-9]{0,15}(?:\.[0-9]{1,18})?)$/; // human units with a dot, greater than zero
const UUID = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
const PROVIDER = /^[A-Z][A-Z0-9_]{1,30}$/;
const TX_HINTS = new Set(["simpleTransfer", "transferWithMemo", "contractCall"]);
const MAX_SLIPPAGE_PERCENT = 3;

const isObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
const isStr = (v, re) => typeof v === "string" && re.test(v);
const isBool = (v) => typeof v === "boolean";

function checkCommon(o, out, allowed) {
  const extra = Object.keys(o).filter((k) => !allowed.has(k));
  if (extra.length) return `Field not allowed: ${extra[0].slice(0, 40)}`;
  if ("sourceAddress" in o) { if (!isStr(o.sourceAddress, ADDRESS)) return "Invalid sourceAddress."; out.sourceAddress = o.sourceAddress; }
  if ("destinationAddress" in o) { if (!isStr(o.destinationAddress, ADDRESS)) return "Invalid destinationAddress."; out.destinationAddress = o.destinationAddress; }
  if ("refundAddress" in o) {
    if (!isStr(o.refundAddress, ADDRESS) || o.refundAddress !== o.sourceAddress) return "refundAddress must be the sender's own address.";
    out.refundAddress = o.refundAddress;
  }
  return null;
}

/** Returns { request } (a clean object) or { error } for POST /v3/quote. */
export function checkQuote(body) {
  if (!isObj(body)) return { error: "Send one JSON object." };
  const allowed = new Set(["sellAsset", "buyAsset", "sellAmount", "sourceAddress", "destinationAddress", "refundAddress", "providers", "slippage", "txHints", "maxExecutionTime"]);
  const out = {};
  if (!isStr(body.sellAsset, ASSET)) return { error: "Invalid sellAsset." };
  if (!isStr(body.buyAsset, ASSET)) return { error: "Invalid buyAsset." };
  if (body.sellAsset.toLowerCase() === body.buyAsset.toLowerCase()) return { error: "Source and destination are the same." };
  if (!isStr(body.sellAmount, AMOUNT) || !/[1-9]/.test(body.sellAmount)) return { error: "Invalid sellAmount." }; // not zero, e.g. "0.0"
  out.sellAsset = body.sellAsset; out.buyAsset = body.buyAsset; out.sellAmount = body.sellAmount;
  const err = checkCommon(body, out, allowed);
  if (err) return { error: err };
  if ("providers" in body) {
    if (!Array.isArray(body.providers) || body.providers.length < 1 || body.providers.length > 8 || !body.providers.every((p) => isStr(p, PROVIDER))) return { error: "Invalid providers." };
    out.providers = body.providers;
  }
  if ("slippage" in body) {
    if (typeof body.slippage !== "number" || !(body.slippage > 0 && body.slippage <= MAX_SLIPPAGE_PERCENT)) return { error: "Invalid slippage." };
    out.slippage = body.slippage;
  }
  if ("txHints" in body) {
    if (!Array.isArray(body.txHints) || body.txHints.length < 1 || body.txHints.length > 3 || !body.txHints.every((h) => TX_HINTS.has(h))) return { error: "Invalid txHints." };
    out.txHints = body.txHints;
  }
  if ("maxExecutionTime" in body) {
    if (!Number.isInteger(body.maxExecutionTime) || body.maxExecutionTime < 30 || body.maxExecutionTime > 86400) return { error: "Invalid maxExecutionTime." };
    out.maxExecutionTime = body.maxExecutionTime;
  }
  return { request: out };
}

/** Returns { request } or { error } for POST /v3/swap. */
export function checkSwap(body) {
  if (!isObj(body)) return { error: "Send one JSON object." };
  const allowed = new Set(["routeId", "sourceAddress", "destinationAddress", "refundAddress", "disableBuildTx", "disableBalanceCheck", "disableEstimate", "slippageSetting", "includeAttestation", "previousTxData"]);
  const out = {};
  if (!isStr(body.routeId, UUID)) return { error: "Invalid routeId." };
  if (!isStr(body.sourceAddress, ADDRESS)) return { error: "Invalid sourceAddress." };
  if (!isStr(body.destinationAddress, ADDRESS)) return { error: "Invalid destinationAddress." };
  out.routeId = body.routeId;
  const err = checkCommon(body, out, allowed);
  if (err) return { error: err };
  for (const k of ["disableBuildTx", "disableBalanceCheck", "disableEstimate", "includeAttestation"]) {
    if (k in body) { if (!isBool(body[k])) return { error: `Invalid ${k}.` }; out[k] = body[k]; }
  }
  if ("slippageSetting" in body) {
    if (body.slippageSetting !== "STRICT" && body.slippageSetting !== "WARNING") return { error: "Invalid slippageSetting." };
    out.slippageSetting = body.slippageSetting;
  }
  if ("previousTxData" in body) {
    if (!["AUTO", "ALL", "NONE"].includes(body.previousTxData)) return { error: "Invalid previousTxData." };
    out.previousTxData = body.previousTxData;
  }
  return { request: out };
}

const JSON_HEADERS = { "Content-Type": "application/json", "Cache-Control": "no-store" };

function fail(status, code, message) {
  return new Response(JSON.stringify({ code, message, details: null }), { status, headers: JSON_HEADERS });
}

async function sha256(text) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
}

export async function tokensMatch(given, expected) {
  const a = await sha256(given || "");
  const b = await sha256(expected || "");
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

export async function handle(request, env) {
  if (!env || !env.SWAPKIT_API_KEY || !env.APP_TOKEN) return fail(500, "proxy_not_configured", "The proxy is missing its SWAPKIT_API_KEY or APP_TOKEN secret.");
  const url = new URL(request.url);
  const path = url.pathname;
  if (request.method !== "POST" || (path !== "/v3/quote" && path !== "/v3/swap")) return fail(404, "proxy_not_found", "Not found.");
  if (!(await tokensMatch(request.headers.get("x-app-token"), env.APP_TOKEN))) return fail(401, "proxy_unauthorized", "Missing or invalid app token.");
  if (url.search) return fail(400, "proxy_bad_request", "No query string allowed.");

  const raw = await request.text();
  if (raw.length > MAX_BODY_BYTES) return fail(413, "proxy_bad_request", "Request too large.");
  let parsed;
  try { parsed = JSON.parse(raw); } catch (e) { return fail(400, "proxy_bad_request", "Body is not JSON."); }
  const checked = path === "/v3/quote" ? checkQuote(parsed) : checkSwap(parsed);
  if (checked.error) return fail(400, "proxy_bad_request", checked.error);

  let upstream;
  try {
    upstream = await fetch(UPSTREAM + path, {
      method: "POST",
      headers: { "x-api-key": env.SWAPKIT_API_KEY, "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify(checked.request),
      redirect: "manual",
      signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MS),
    });
  } catch (e) {
    return fail(502, "proxy_upstream_unreachable", "Could not reach SwapKit.");
  }
  // A refusal of OUR key is a proxy problem, never the app's: do not pass it on as a 401 the app might read as its own token.
  if (upstream.status === 401) return fail(502, "proxy_upstream_rejected_key", "SwapKit rejected the proxy's API key.");
  const text = (await upstream.text()).split(env.SWAPKIT_API_KEY).join("***");
  return new Response(text, { status: upstream.status, headers: JSON_HEADERS });
}

export default { fetch: handle };
