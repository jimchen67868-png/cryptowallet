// 0x Swap API proxy for the wallet, as a Cloudflare Worker. Same idea as worker.js (Across) and relay-worker.js:
// 0x v2 requires an API key (header 0x-api-key), so the key lives here and never in the app or in GitHub.
//
// Forwards exactly two GET calls, adds the key and the version header itself:
//   GET /swap/allowance-holder/price -> https://api.0x.org/swap/allowance-holder/price   (indicative, nothing to sign)
//   GET /swap/allowance-holder/quote -> https://api.0x.org/swap/allowance-holder/quote   (firm quote with the transaction)
// Only these query parameters are forwarded, each strictly checked; anything else is refused (never silently dropped),
// so the app cannot ask for a fee recipient, a different recipient, or other options through this key.
// Everything else is a 404. The app must send X-App-Token (a separate, revocable secret, not the 0x key).
// Secrets: ZEROX_API_KEY and APP_TOKEN.

const UPSTREAM = "https://api.0x.org";
const UPSTREAM_TIMEOUT_MS = 12000;
const CHAIN_IDS = new Set(["1", "8453", "42161", "137", "56"]); // Ethereum, Base, Arbitrum, Polygon, BNB Chain
const ADDRESS = /^0x[0-9a-fA-F]{40}$/;
const AMOUNT = /^[1-9][0-9]{0,77}$/; // base units, no leading zeros, fits in 256 bits
const BPS = /^(?:[0-9]|[1-9][0-9]{1,3}|10000)$/;
const CHECKS = {
  chainId: (v) => CHAIN_IDS.has(v),
  sellToken: (v) => ADDRESS.test(v),
  buyToken: (v) => ADDRESS.test(v),
  sellAmount: (v) => AMOUNT.test(v),
  taker: (v) => ADDRESS.test(v),
  slippageBps: (v) => BPS.test(v),
};
const REQUIRED = ["chainId", "sellToken", "buyToken", "sellAmount", "taker"];

const JSON_HEADERS = { "Content-Type": "application/json", "Cache-Control": "no-store" };

function fail(status, code, message) {
  return new Response(JSON.stringify({ code, message, details: null }), { status, headers: JSON_HEADERS });
}

/** Maps a request to an upstream path, or null if it is not one of the two allowed calls. */
export function route(method, pathname) {
  if (method !== "GET") return null;
  if (pathname === "/swap/allowance-holder/price" || pathname === "/swap/allowance-holder/quote") return pathname;
  return null;
}

/** Returns { qs } with a rebuilt, validated query string, or { error }. Each parameter must appear at most once. */
export function checkQuery(searchParams) {
  const seen = new Map();
  for (const [k, v] of searchParams) {
    if (!(k in CHECKS)) return { error: `Parameter not allowed: ${k.slice(0, 40)}` };
    if (seen.has(k)) return { error: `Parameter repeated: ${k}` };
    if (!CHECKS[k](v)) return { error: `Invalid value for ${k}` };
    seen.set(k, v);
  }
  for (const k of REQUIRED) if (!seen.has(k)) return { error: `Missing parameter: ${k}` };
  const qs = [...seen.entries()].map(([k, v]) => `${k}=${encodeURIComponent(v)}`).join("&");
  return { qs };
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
  if (!env || !env.ZEROX_API_KEY || !env.APP_TOKEN) {
    return fail(500, "proxy_not_configured", "The proxy is missing its ZEROX_API_KEY or APP_TOKEN secret.");
  }
  const url = new URL(request.url);
  const path = route(request.method, url.pathname);
  if (!path) return fail(404, "proxy_not_found", "Not found.");

  if (!(await tokensMatch(request.headers.get("x-app-token"), env.APP_TOKEN))) {
    return fail(401, "proxy_unauthorized", "Missing or invalid app token.");
  }
  const checked = checkQuery(url.searchParams);
  if (checked.error) return fail(400, "proxy_bad_request", checked.error);

  let upstream;
  try {
    upstream = await fetch(`${UPSTREAM}${path}?${checked.qs}`, {
      method: "GET",
      headers: { "0x-api-key": env.ZEROX_API_KEY, "0x-version": "v2", Accept: "application/json" },
      redirect: "manual",
      signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MS),
    });
  } catch (e) {
    return fail(502, "proxy_upstream_unreachable", "Could not reach the 0x API.");
  }
  return new Response(await upstream.text(), { status: upstream.status, headers: JSON_HEADERS });
}

export default { fetch: handle };
