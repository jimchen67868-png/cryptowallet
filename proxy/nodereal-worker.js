// NodeReal (BNB Chain history and token list) proxy for the wallet, as a Cloudflare Worker. Same idea as the other Workers:
// NodeReal wants its API key inside the URL path, so the key lives here and never in the app or in GitHub.
//
// Accepts exactly one call: POST /bsc with a single JSON-RPC request for one of two read-only methods, and forwards a clean copy
// to https://bsc-mainnet.nodereal.io/v1/{key}:
//   nr_getTransactionByAddress  params: [ { category, address, order?, excludeZeroValue?, maxCount? } ]
//   nr_getTokenHoldings         params: [ address, page, pageSize ]
// Every field is checked and the request is rebuilt from the checked values, so nothing else (other methods, extra fields, batches)
// can pass through this key. The app must send X-App-Token (a separate, revocable secret, not the NodeReal key).
// Secrets: NODEREAL_API_KEY and APP_TOKEN.

const UPSTREAM_HOST = "https://bsc-mainnet.nodereal.io/v1/";
const UPSTREAM_TIMEOUT_MS = 15000;
const MAX_BODY_BYTES = 2048;
const KEY_RE = /^[A-Za-z0-9]{16,64}$/;
const ADDRESS = /^0x[0-9a-fA-F]{40}$/;
const HEX_SMALL = /^0x[0-9a-f]{1,3}$/;
const CATEGORIES = new Set(["external", "internal", "20"]);
const MAX_COUNT = 100;

const JSON_HEADERS = { "Content-Type": "application/json", "Cache-Control": "no-store" };

function fail(status, code, message) {
  return new Response(JSON.stringify({ code, message, details: null }), { status, headers: JSON_HEADERS });
}

const hexValue = (s) => (typeof s === "string" && HEX_SMALL.test(s) ? parseInt(s, 16) : NaN);
const isPlainObject = (v) => v !== null && typeof v === "object" && !Array.isArray(v);

/** Returns { request } (a clean JSON-RPC object) or { error }. */
export function checkRpc(body) {
  if (!isPlainObject(body)) return { error: "Send one JSON-RPC request object." };
  const extra = Object.keys(body).filter((k) => !["jsonrpc", "id", "method", "params"].includes(k));
  if (extra.length) return { error: `Field not allowed: ${extra[0].slice(0, 30)}` };
  if (body.jsonrpc !== "2.0") return { error: "jsonrpc must be 2.0." };
  const id = body.id;
  if (!(Number.isSafeInteger(id) || (typeof id === "string" && id.length > 0 && id.length <= 40))) return { error: "Invalid id." };
  if (!Array.isArray(body.params)) return { error: "params must be an array." };
  const p = body.params;

  if (body.method === "nr_getTransactionByAddress") {
    if (p.length !== 1 || !isPlainObject(p[0])) return { error: "Expected one parameter object." };
    const o = p[0];
    const bad = Object.keys(o).filter((k) => !["category", "address", "order", "excludeZeroValue", "maxCount"].includes(k));
    if (bad.length) return { error: `Parameter not allowed: ${bad[0].slice(0, 30)}` };
    if (!Array.isArray(o.category) || o.category.length < 1 || o.category.length > 3 ||
        !o.category.every((c) => CATEGORIES.has(c)) || new Set(o.category).size !== o.category.length) return { error: "Invalid category." };
    if (typeof o.address !== "string" || !ADDRESS.test(o.address)) return { error: "Invalid address." };
    const clean = { category: o.category, address: o.address };
    if ("order" in o) { if (o.order !== "asc" && o.order !== "desc") return { error: "Invalid order." }; clean.order = o.order; }
    if ("excludeZeroValue" in o) { if (typeof o.excludeZeroValue !== "boolean") return { error: "Invalid excludeZeroValue." }; clean.excludeZeroValue = o.excludeZeroValue; }
    if ("maxCount" in o) {
      const n = hexValue(o.maxCount);
      if (!(n >= 1 && n <= MAX_COUNT)) return { error: "Invalid maxCount." };
      clean.maxCount = o.maxCount;
    }
    return { request: { jsonrpc: "2.0", id, method: body.method, params: [clean] } };
  }

  if (body.method === "nr_getTokenHoldings") {
    if (p.length !== 3) return { error: "Expected address, page and page size." };
    if (typeof p[0] !== "string" || !ADDRESS.test(p[0])) return { error: "Invalid address." };
    const page = hexValue(p[1]);
    const size = hexValue(p[2]);
    if (!(page >= 1 && page <= 100)) return { error: "Invalid page." };
    if (!(size >= 1 && size <= MAX_COUNT)) return { error: "Invalid page size." };
    return { request: { jsonrpc: "2.0", id, method: body.method, params: [p[0], p[1], p[2]] } };
  }

  return { error: "Method not allowed." };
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
  if (!env || !env.NODEREAL_API_KEY || !env.APP_TOKEN) {
    return fail(500, "proxy_not_configured", "The proxy is missing its NODEREAL_API_KEY or APP_TOKEN secret.");
  }
  if (!KEY_RE.test(env.NODEREAL_API_KEY)) return fail(500, "proxy_not_configured", "NODEREAL_API_KEY does not look like a NodeReal key.");
  const url = new URL(request.url);
  if (request.method !== "POST" || url.pathname !== "/bsc") return fail(404, "proxy_not_found", "Not found.");

  if (!(await tokensMatch(request.headers.get("x-app-token"), env.APP_TOKEN))) {
    return fail(401, "proxy_unauthorized", "Missing or invalid app token.");
  }
  if (url.search) return fail(400, "proxy_bad_request", "No query string allowed.");

  const raw = await request.text();
  if (raw.length > MAX_BODY_BYTES) return fail(413, "proxy_bad_request", "Request too large.");
  let parsed;
  try { parsed = JSON.parse(raw); } catch (e) { return fail(400, "proxy_bad_request", "Body is not JSON."); }
  const checked = checkRpc(parsed);
  if (checked.error) return fail(400, "proxy_bad_request", checked.error);

  let upstream;
  try {
    upstream = await fetch(UPSTREAM_HOST + env.NODEREAL_API_KEY, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify(checked.request),
      redirect: "manual",
      signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MS),
    });
  } catch (e) {
    return fail(502, "proxy_upstream_unreachable", "Could not reach NodeReal.");
  }
  // A refusal of OUR key is a proxy problem, not the app's: never pass it on as a 401/403 the app might read as its own token.
  if (upstream.status === 401 || upstream.status === 403) return fail(502, "proxy_upstream_rejected_key", "NodeReal rejected the proxy's key.");
  // The key is in the upstream URL, so make sure it can never be echoed back to the app.
  const text = (await upstream.text()).split(env.NODEREAL_API_KEY).join("***");
  return new Response(text, { status: upstream.status, headers: JSON_HEADERS });
}

export default { fetch: handle };
