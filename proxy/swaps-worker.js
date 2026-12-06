// Swaps.xyz API proxy for the wallet, as a Cloudflare Worker. Same idea as the other Workers: the API key lives here, never in the
// app or in GitHub (Swaps.xyz authenticates with an `x-api-key` header).
//
// Forwards exactly two GET calls, adds the key itself:
//   GET /getQuote  -> https://api-v2.swaps.xyz/api/getQuote   (priced only: no transaction, no deposit address)
//   GET /getAction -> https://api-v2.swaps.xyz/api/getAction  (the signable transaction), ONLY with actionType=swap-action
// Only the query parameters below are forwarded, each strictly checked; anything else is refused (never silently dropped). In particular
// these are refused: the other action types (evm-calldata-tx would let a caller submit arbitrary calldata, polymarket is unrelated),
// to / data / value / erc20Amount / erc20Spender, refundTo (a different refund address), appFees (fees to an address of the caller's choice),
// returnDepositAddress and gasless flows, solanaSponsor, bridgeIds and userId. Everything else is a 404.
// The app must send X-App-Token (a separate, revocable secret, not the Swaps.xyz key). Secrets: SWAPS_API_KEY and APP_TOKEN.

const UPSTREAM = "https://api-v2.swaps.xyz/api";
const UPSTREAM_TIMEOUT_MS = 20000;
const CHAIN_IDS = new Set(["1", "8453", "42161", "137", "56"]); // Ethereum, Base, Arbitrum, Polygon, BNB Chain
const TOKEN = /^(?:native|0x[0-9a-fA-F]{40})$/;
const EVM_ADDRESS = /^0x[0-9a-fA-F]{40}$/;
const AMOUNT = /^[1-9][0-9]{0,77}$/; // base units, no leading zeros
const MAX_SLIPPAGE_BPS = 300;

const CHECKS = {
  actionType: (v) => v === "swap-action",
  sender: (v) => EVM_ADDRESS.test(v),
  recipient: (v) => EVM_ADDRESS.test(v),
  srcChainId: (v) => CHAIN_IDS.has(v),
  dstChainId: (v) => CHAIN_IDS.has(v),
  srcToken: (v) => TOKEN.test(v),
  dstToken: (v) => TOKEN.test(v),
  amount: (v) => AMOUNT.test(v),
  swapDirection: (v) => v === "exact-amount-in",
  slippage: (v) => /^(?:0|[1-9][0-9]{0,3})$/.test(v) && Number(v) <= MAX_SLIPPAGE_BPS,
};
const SPECS = {
  "/getQuote": {
    allowed: new Set(["srcChainId", "srcToken", "dstChainId", "dstToken", "amount", "swapDirection", "slippage"]),
    required: ["srcChainId", "srcToken", "dstChainId", "dstToken", "amount", "swapDirection"],
  },
  "/getAction": {
    allowed: new Set(["actionType", "sender", "recipient", "srcChainId", "srcToken", "dstChainId", "dstToken", "amount", "swapDirection", "slippage"]),
    required: ["actionType", "sender", "srcChainId", "srcToken", "dstChainId", "dstToken", "amount", "swapDirection", "slippage"],
  },
};

const JSON_HEADERS = { "Content-Type": "application/json", "Cache-Control": "no-store" };

function fail(status, code, message) {
  return new Response(JSON.stringify({ code, message, details: null }), { status, headers: JSON_HEADERS });
}

/** Maps a request to an upstream path, or null if it is not one of the two allowed calls. */
export function route(method, pathname) {
  if (method !== "GET") return null;
  return pathname === "/getQuote" || pathname === "/getAction" ? pathname : null;
}

/** Returns { qs } with a rebuilt, validated query string, or { error }. Each parameter at most once. */
export function checkQuery(path, searchParams) {
  const spec = SPECS[path];
  const seen = new Map();
  for (const [k, v] of searchParams) {
    if (!spec || !spec.allowed.has(k)) return { error: `Parameter not allowed: ${k.slice(0, 40)}` };
    if (seen.has(k)) return { error: `Parameter repeated: ${k}` };
    if (!CHECKS[k](v)) return { error: `Invalid value for ${k}` };
    seen.set(k, v);
  }
  for (const k of spec.required) if (!seen.has(k)) return { error: `Missing parameter: ${k}` };
  if (seen.get("srcChainId") === seen.get("dstChainId") && seen.get("srcToken").toLowerCase() === seen.get("dstToken").toLowerCase()) {
    return { error: "Source and destination are the same" };
  }
  return { qs: [...seen.entries()].map(([k, v]) => `${k}=${encodeURIComponent(v)}`).join("&") };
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
  if (!env || !env.SWAPS_API_KEY || !env.APP_TOKEN) {
    return fail(500, "proxy_not_configured", "The proxy is missing its SWAPS_API_KEY or APP_TOKEN secret.");
  }
  const url = new URL(request.url);
  const path = route(request.method, url.pathname);
  if (!path) return fail(404, "proxy_not_found", "Not found.");

  if (!(await tokensMatch(request.headers.get("x-app-token"), env.APP_TOKEN))) {
    return fail(401, "proxy_unauthorized", "Missing or invalid app token.");
  }
  const checked = checkQuery(path, url.searchParams);
  if (checked.error) return fail(400, "proxy_bad_request", checked.error);

  let upstream;
  try {
    upstream = await fetch(`${UPSTREAM}${path}?${checked.qs}`, {
      method: "GET",
      headers: { "x-api-key": env.SWAPS_API_KEY, Accept: "application/json" },
      redirect: "manual",
      signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MS),
    });
  } catch (e) {
    return fail(502, "proxy_upstream_unreachable", "Could not reach the Swaps.xyz API.");
  }
  // A refusal of OUR key is a proxy problem, never the app's: do not pass it on as a 401 the app might read as its own token.
  if (upstream.status === 401) return fail(502, "proxy_upstream_rejected_key", "Swaps.xyz rejected the proxy's API key.");
  const text = (await upstream.text()).split(env.SWAPS_API_KEY).join("***");
  return new Response(text, { status: upstream.status, headers: JSON_HEADERS });
}

export default { fetch: handle };
