// Rango Exchange (Basic API) proxy for the wallet, as a Cloudflare Worker. Same idea as zerox-worker.js:
// Rango authenticates with an `apiKey` query parameter, so the key lives here and never in the app or in GitHub.
//
// Forwards exactly two GET calls and adds the key itself:
//   GET /basic/quote -> {RANGO_BASE}/basic/quote   (preview of the best single-step route, nothing to sign)
//   GET /basic/swap  -> {RANGO_BASE}/basic/swap    (final quote plus the transaction to sign)
// Only these query parameters are forwarded, each strictly checked; anything else is refused (never silently dropped), so the app
// cannot ask for a referrer fee, a messaging protocol that needs the user's IP, or other options through this key.
// Everything else is a 404 (no status or approval-check endpoints yet: their paths are not verified here).
// The app must send X-App-Token (a separate, revocable secret, not the Rango key).
// Secrets: RANGO_API_KEY and APP_TOKEN. Optional RANGO_BASE: https://api.rango.exchange (default, private key) or
// https://public-api.rango.exchange (Rango's public TEST key).

const ALLOWED_BASES = ["https://api.rango.exchange", "https://public-api.rango.exchange"];
const DEFAULT_BASE = "https://api.rango.exchange";
const UPSTREAM_TIMEOUT_MS = 15000;

// Rango asset names: BLOCKCHAIN, BLOCKCHAIN.SYMBOL, BLOCKCHAIN--0xADDRESS or BLOCKCHAIN.SYMBOL--0xADDRESS (e.g. BSC.BNB, AVAX_CCHAIN.USDT.E--0x...).
const ASSET = /^[A-Z0-9_]{2,24}(\.[A-Za-z0-9_.]{1,24})?(--0x[0-9a-fA-F]{40})?$/;
const AMOUNT = /^[1-9][0-9]{0,77}$/; // base units, no leading zeros
const ADDRESS = /^[A-Za-z0-9]{25,100}$/; // EVM, Solana, Tron, Bitcoin... shapes; Rango validates the rest
const SLIPPAGE = /^(?:[0-9]|[1-9][0-9])(?:\.[0-9]{1,2})?$/;
const CHECKS = {
  from: (v) => ASSET.test(v),
  to: (v) => ASSET.test(v),
  amount: (v) => AMOUNT.test(v),
  slippage: (v) => SLIPPAGE.test(v) && Number(v) > 0 && Number(v) <= 5,
  fromAddress: (v) => ADDRESS.test(v),
  toAddress: (v) => ADDRESS.test(v),
  disableEstimate: (v) => v === "true" || v === "false",
};
const REQUIRED = { "/basic/quote": ["from", "to", "amount"], "/basic/swap": ["from", "to", "amount", "fromAddress", "toAddress"] };
const ALLOWED_PER_PATH = {
  "/basic/quote": new Set(["from", "to", "amount", "slippage"]),
  "/basic/swap": new Set(["from", "to", "amount", "slippage", "fromAddress", "toAddress", "disableEstimate"]),
};

const JSON_HEADERS = { "Content-Type": "application/json", "Cache-Control": "no-store" };

function fail(status, code, message) {
  return new Response(JSON.stringify({ code, message, details: null }), { status, headers: JSON_HEADERS });
}

/** Maps a request to an upstream path, or null if it is not one of the two allowed calls. */
export function route(method, pathname) {
  if (method !== "GET") return null;
  return pathname === "/basic/quote" || pathname === "/basic/swap" ? pathname : null;
}

/** Returns { qs } with a rebuilt, validated query string (without the key), or { error }. Each parameter at most once. */
export function checkQuery(path, searchParams) {
  const allowed = ALLOWED_PER_PATH[path];
  const seen = new Map();
  for (const [k, v] of searchParams) {
    if (!allowed || !allowed.has(k)) return { error: `Parameter not allowed: ${k.slice(0, 40)}` };
    if (seen.has(k)) return { error: `Parameter repeated: ${k}` };
    if (!CHECKS[k](v)) return { error: `Invalid value for ${k}` };
    seen.set(k, v);
  }
  for (const k of REQUIRED[path] || []) if (!seen.has(k)) return { error: `Missing parameter: ${k}` };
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
  if (!env || !env.RANGO_API_KEY || !env.APP_TOKEN) {
    return fail(500, "proxy_not_configured", "The proxy is missing its RANGO_API_KEY or APP_TOKEN secret.");
  }
  const base = (env.RANGO_BASE || DEFAULT_BASE).replace(/\/+$/, "");
  if (!ALLOWED_BASES.includes(base)) return fail(500, "proxy_not_configured", "RANGO_BASE is not an allowed Rango API URL.");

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
    upstream = await fetch(`${base}${path}?${checked.qs}&apiKey=${encodeURIComponent(env.RANGO_API_KEY)}`, {
      method: "GET",
      headers: { Accept: "application/json" },
      redirect: "manual",
      signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MS),
    });
  } catch (e) {
    return fail(502, "proxy_upstream_unreachable", "Could not reach the Rango API.");
  }
  // The key travels in the URL, so make sure it can never be echoed back to the app, for example inside an error message.
  const text = (await upstream.text()).split(env.RANGO_API_KEY).join("***");
  return new Response(text, { status: upstream.status, headers: JSON_HEADERS });
}

export default { fetch: handle };
