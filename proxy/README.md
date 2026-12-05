# Across proxy

The Across API needs a secret API key and Across says to keep it server-side. An Android app cannot keep a secret, so the key
lives in this small Cloudflare Worker and the app talks to the Worker instead. **The Across key is never in the app or in GitHub.**

## What it does
Forwards exactly three calls to `https://api.across.to` and adds the key itself:

| App calls | Forwarded as |
|---|---|
| `GET /v1/capabilities?...` | same |
| `POST /v1/quotes` (JSON object, max 8 KB) | same |
| `GET /v1/transfers/{orderId}` (full 0x + 64 hex id) | same |

Everything else is a 404, including executions, webhooks and listing transfers. Every call needs the header `X-App-Token`
(a second, separate secret that only lets someone reach these three calls through this proxy; it is revocable). Across's status
and JSON body are passed back unchanged. Request bodies are never logged. Client headers are not forwarded.

## Deploy (browser only, no tools)
1. Request an Across API key: form under "Get your API key" at https://docs.across.to/introduction. Approval is manual and can take a while.
2. Make an app token. In Termux: `head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n'` and keep the output.
3. Cloudflare dashboard (free plan is fine) -> Workers & Pages -> Create -> Worker -> name it e.g. `wallet-across-proxy` -> Deploy
   -> Edit code -> replace everything with the contents of `proxy/worker.js` -> Deploy.
4. Worker -> Settings -> Variables and Secrets -> add two **secrets**: `ACROSS_API_KEY` (from Across) and `APP_TOKEN` (from step 2). Deploy again.
5. Check it, in Termux (replace the values; the Across key is not needed here):
   ```
   export PROXY=https://wallet-across-proxy.YOURNAME.workers.dev
   export APP_TOKEN=the_token_from_step_2
   curl -s -H "X-App-Token: $APP_TOKEN" "$PROXY/v1/capabilities?originChainId=42161&destinationChainId=8453&include=chains"
   ```
   Wrong or missing token -> `proxy_unauthorized`. Unknown path -> `proxy_not_found`. A real answer means the key works.
6. GitHub repo -> Settings -> Secrets and variables -> Actions: add **variable** `ACROSS_PROXY_URL` (the https URL, no trailing path) and **secret**
   `ACROSS_PROXY_TOKEN` (same value as `APP_TOKEN`). The next build embeds them. With neither set, the bridge simply stays off.

## Test a quote through the proxy (prices only, sends nothing)
```
curl -s -X POST "$PROXY/v1/quotes" -H "X-App-Token: $APP_TOKEN" -H "Content-Type: application/json" \
 -d '{"origin":{"token":{"chainId":42161,"address":"0xaf88d065e77c8cC2239327C5EDb3A432268e5831"},"amount":"2000000","depositor":"0xYOUR_ADDRESS"},"destination":{"token":{"chainId":8453,"address":"0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"},"recipient":"0xYOUR_ADDRESS"},"amountType":"exact_input","capabilities":{"operations":["approve_token:evm","send_transaction:evm"]},"authorizationPolicy":{"allowedTypes":["approval"],"approvalAmount":"exact"}}'
```

## Limits you should know about
- The app token is inside the APK, so someone with the APK can extract it. It can only reach these three calls, can be rotated at any
  time (change `APP_TOKEN` in Cloudflare and `ACROSS_PROXY_TOKEN` in GitHub, rebuild), and is not the Across key. If the GitHub repo is
  **public**, anyone signed in to GitHub can download the debug APK artifact: keep the repo private, or treat the token as public and rotate it.
- Add a Cloudflare rate-limiting rule for the Worker's URL if your plan offers one, so a leaked token cannot burn through your Across quota.
- The proxy operator (you) can see wallet addresses and amounts in transit, as Across does.

## Tests
`cd proxy && node --test worker.test.mjs` (Node 20+, no dependencies; Across is faked).

## Relay proxy (testnet bridge, work in progress)
`relay-worker.js` is a second Worker, for the Relay API (Relay needs a key on `/quote/v2` since Oct 2, 2026; keys are self-serve in
dashboard.relay.link, no review). It forwards only `POST /quote/v2` and `GET /intents/status/v3?requestId=0x...`, adds the key as
`x-api-key`, defaults to the TESTNET API (`RELAY_BASE` selects mainnet), and needs `X-App-Token` like the Across one. Secrets:
`RELAY_API_KEY` and `APP_TOKEN`. Tests: `node --test relay-worker.test.mjs`. The app currently calls Relay's testnet API directly without a key (it worked keyless when the quote was captured), so this Worker is only needed if Relay starts requiring a key there; the app side for using it is not wired in.

## 0x proxy (swap quotes)
`zerox-worker.js` is a third Worker, for the 0x Swap API v2 (it needs an API key in the `0x-api-key` header; get one at dashboard.0x.org,
and check what its free tier allows before relying on it). It forwards only `GET /swap/allowance-holder/price` and
`GET /swap/allowance-holder/quote` to `https://api.0x.org`, adds the key and `0x-version: v2` itself, and needs `X-App-Token` like the others.
Only these query parameters pass, each strictly checked: `chainId` (1, 8453, 42161, 137, 56), `sellToken`, `buyToken`, `taker` (0x addresses),
`sellAmount` (digits, base units) and optional `slippageBps` (0-10000). Anything else, such as a fee recipient or a different recipient, is
refused with 400 and never forwarded. Secrets: `ZEROX_API_KEY` and `APP_TOKEN` (use a different token from the Across one).
Tests: `node --test zerox-worker.test.mjs`.

Deploy as in steps 3-5 above (new Worker, e.g. `wallet-zerox-proxy`, paste `zerox-worker.js`, add the two secrets), then check, replacing the values:
```
export ZPROXY=https://wallet-zerox-proxy.YOURNAME.workers.dev
export ZTOKEN=the_token_you_made
curl -s -H "X-App-Token: $ZTOKEN" "$ZPROXY/swap/allowance-holder/quote?chainId=8453&sellToken=0x4200000000000000000000000000000000000006&buyToken=0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913&sellAmount=1000000000000000&taker=0xYOUR_BASE_ADDRESS" | tee zerox-quote.json | jq .
```
This prices one swap and sends nothing. **The app does not use this Worker yet.** The next step is to build the app side against a real
quote: paste `zerox-quote.json` back (it holds no secrets: only your public address, token addresses and calldata) so the transaction guard
can be written and tested against the real response, the way the LI.FI guard was.

## Rango proxy (cross-chain and same-chain routes)
`rango-worker.js` is a fourth Worker, for Rango's Basic API. Rango authenticates with an `apiKey` query parameter, so the key lives in the Worker.
It forwards only `GET /basic/quote` and `GET /basic/swap`, adds the key itself, scrubs the key from anything Rango sends back, and needs
`X-App-Token`. Only these query parameters pass, each strictly checked: `from`, `to` (Rango asset names such as `BSC.BNB` or
`BSC.USDT--0x...`), `amount` (digits, base units), optional `slippage` (above 0, at most 5), and for `/basic/swap` also `fromAddress`,
`toAddress` and `disableEstimate`. Anything else (referrer fee, messaging protocols that need the user's IP, swapper lists, infinite approve) is
refused with 400. Secrets: `RANGO_API_KEY` and `APP_TOKEN` (a token of its own). Optional variable `RANGO_BASE`:
`https://api.rango.exchange` (default; for a private key) or `https://public-api.rango.exchange` (Rango's public TEST key, for testing only).
Tests: `node --test rango-worker.test.mjs`.

Get a key from Rango's docs ("get your API key", docs.rango.exchange; production keys are requested from Rango). Do not copy any key from
their examples into this repo. Deploy as for the 0x Worker, then capture one quote and one swap response (they price and build a transaction;
nothing is signed or sent):
```
export RPROXY=https://wallet-rango-proxy.YOURNAME.workers.dev
export RTOKEN=the_token_you_made
BSCUSDC='BSC.USDC--0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d'
BSCUSDT='BSC.USDT--0x55d398326f99059fF775485246999027B3197955'
curl -s -H "X-App-Token: $RTOKEN" "$RPROXY/basic/quote?from=$BSCUSDC&to=$BSCUSDT&amount=10000000000000000&slippage=1" | tee rango-quote.json | jq .
curl -s -H "X-App-Token: $RTOKEN" "$RPROXY/basic/swap?from=$BSCUSDC&to=$BSCUSDT&amount=10000000000000000&slippage=1&fromAddress=0xYOUR_BNB_ADDRESS&toAddress=0xYOUR_BNB_ADDRESS&disableEstimate=true" | tee rango-swap.json | jq .
```
**The app does not use this Worker yet.** Rango returns transactions that go to many different contracts depending on the route, so the transaction
guard is the hard part (much harder than for 0x or ParaSwap). It has to be written and tested against real responses, which is why the next step
is to paste `rango-quote.json` and `rango-swap.json` back.
