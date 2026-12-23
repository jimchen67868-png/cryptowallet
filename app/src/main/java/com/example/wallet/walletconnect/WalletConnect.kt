package com.example.wallet.walletconnect

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.wallet.BuildConfig
import com.reown.android.Core
import com.reown.android.CoreClient
import com.reown.android.relay.ConnectionType
import com.reown.walletkit.client.Wallet
import com.reown.walletkit.client.WalletKit

/**
 * WalletConnect (Reown WalletKit): pairing, connections, and requests from connected apps. Requests for anything but personal_sign and eth_sendTransaction,
 * and requests whose origin check failed, are refused at once; the two supported ones are queued here and decoded, verified and approved by the user in the
 * ViewModel (see [WcTx]). The manager never signs and never holds a key. Off unless the build has WALLETCONNECT_PROJECT_ID.
 */
object WalletConnect {
    class Proposal(
        val sdk: Wallet.Model.SessionProposal,
        val name: String,
        val url: String,
        val description: String,
        val verification: String,
        val warning: Boolean,
        val requestedChains: List<String>
    )

    class SessionInfo(val topic: String, val name: String, val url: String, val shares: String = "")

    /** A request waiting for the user (queued only for the two supported methods). [params] is the app's JSON, kept in memory only. */
    class Raw(
        val topic: String,
        val id: Long,
        val method: String,
        val chain: String?,
        val params: String,
        val app: String,
        val url: String,
        val verification: String,
        val receivedAtMs: Long
    )

    var available by mutableStateOf(false)
        private set
    var status by mutableStateOf("WalletConnect is off: this build has no WALLETCONNECT_PROJECT_ID.")
        private set
    var proposal by mutableStateOf<Proposal?>(null)
        private set
    var sessions by mutableStateOf<List<SessionInfo>>(emptyList())
        private set
    /** The last thing worth telling the user (a refused request, an error). */
    var notice by mutableStateOf<String?>(null)

    /** The last refused request with its reason, shown as a pop-up so a refusal is never silent (an app just sits there otherwise). */
    var refusal by mutableStateOf<String?>(null)
        private set

    /** The refused request as the app sent it (method, network, parameters): public data, copied with the refusal so a refusal can be examined. */
    var refusalDetails by mutableStateOf<String?>(null)
        private set

    /** The last refused request with its reason and its parameters (public data), kept after the pop-up is dismissed so it can still be copied. */
    var lastRefusedRequest by mutableStateOf<String?>(null)
        private set

    fun clearRefusal() { refusal = null; refusalDetails = null }

    private fun details(method: String, chain: String?, params: String): String = "method: $method\nnetwork: ${chain ?: "unknown"}\nparams: $params"

    /** Requests waiting for the wallet to be unlocked and for the user's decision, oldest first. */
    var queue by mutableStateOf<List<Raw>>(emptyList())
        private set

    /** What the wallet has seen from WalletConnect, newest last (kept in memory only, no request contents): for finding out why nothing showed up. */
    var log by mutableStateOf<List<String>>(emptyList())
        private set

    /** Adds a line to [log]. Never put request contents or keys in it. */
    fun note(line: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        log = (log + "$time $line").takeLast(60)
    }

    private var initializing = false
    /** A wc: link that arrived before the SDK finished starting. */
    private var pendingLink: String? = null

    fun clearNotice() { notice = null }

    fun init(app: Application) {
        val projectId = BuildConfig.WALLETCONNECT_PROJECT_ID
        if (projectId.isBlank()) return
        initializing = true
        note("starting WalletConnect")
        try {
            val meta = Core.Model.AppMetaData(
                name = "CryptoWallet",
                description = "Non-custodial wallet (connect only)",
                url = "https://github.com/jimchen67688-png/cryptowallet",
                icons = emptyList(),
                redirect = "cryptowallet-wc:/request"
            )
            CoreClient.initialize(
                projectId = projectId,
                connectionType = ConnectionType.AUTOMATIC,
                application = app,
                metaData = meta,
                relay = null,
                keyServerUrl = null,
                networkClientTimeout = null,
                telemetryEnabled = false,
                onError = { error -> status = "WalletConnect could not start: ${error.throwable.message}" }
            )
            WalletKit.initialize(
                Wallet.Params.Init(core = CoreClient),
                onSuccess = {
                    WalletKit.setWalletDelegate(delegate)
                    available = true
                    initializing = false
                    status = "Ready."
                    note("ready")
                    refreshSessions()
                    pendingLink?.let { link -> pendingLink = null; pair(link) }
                }
            ) { error ->
                initializing = false
                status = "WalletConnect could not start: ${error.throwable.message}"
            }
        } catch (t: Throwable) {
            initializing = false
            status = "WalletConnect could not start: ${t.message}"
        }
    }

    private val delegate = object : WalletKit.WalletDelegate {
        override fun onSessionProposal(sessionProposal: Wallet.Model.SessionProposal, verifyContext: Wallet.Model.VerifyContext) {
            val validation = verifyContext.validation.name
            note("connection request from ${sessionProposal.name} (origin check: $validation)")
            val chains = (sessionProposal.requiredNamespaces.values + sessionProposal.optionalNamespaces.values)
                .flatMap { it.chains.orEmpty() }.distinct()
            proposal = Proposal(
                sdk = sessionProposal,
                name = sessionProposal.name,
                url = sessionProposal.url,
                description = sessionProposal.description,
                verification = WcPolicy.verificationText(validation),
                warning = WcPolicy.isWarning(validation),
                requestedChains = chains
            )
        }

        override fun onSessionRequest(sessionRequest: Wallet.Model.SessionRequest, verifyContext: Wallet.Model.VerifyContext) {
            val method = sessionRequest.request.method
            val session = runCatching { WalletKit.getListOfActiveSessions().firstOrNull { it.topic == sessionRequest.topic } }.getOrNull()
            val app = session?.metaData?.name ?: "an app"
            val validation = verifyContext.validation.name
            note("request $method from $app on ${sessionRequest.chainId} (origin check: $validation)")
            when {
                WcPolicy.isWarning(validation) ->
                    answerError(
                        sessionRequest.topic, sessionRequest.request.id, "Refused a $method request from $app: the request does not come from the website it claims.",
                        details = details(method, sessionRequest.chainId, sessionRequest.request.params)
                    )
                !WcPolicy.isQueuedMethod(method) ->
                    answerError(
                        sessionRequest.topic, sessionRequest.request.id, WcPolicy.refusedNotice(method, app),
                        details = details(method, sessionRequest.chainId, sessionRequest.request.params)
                    )
                else -> {
                    note("queued: waits for you to unlock and approve")
                    queue = queue + Raw(
                        topic = sessionRequest.topic,
                        id = sessionRequest.request.id,
                        method = method,
                        chain = sessionRequest.chainId,
                        params = sessionRequest.request.params,
                        app = app,
                        url = session?.metaData?.url.orEmpty(),
                        verification = WcPolicy.verificationText(validation),
                        receivedAtMs = System.currentTimeMillis()
                    )
                }
            }
        }

        override fun onSessionDelete(sessionDelete: Wallet.Model.SessionDelete) { note("an app disconnected"); refreshSessions() }
        override fun onSessionExtend(session: Wallet.Model.Session) { refreshSessions() }
        override fun onSessionSettleResponse(settleSessionResponse: Wallet.Model.SettledSessionResponse) { refreshSessions() }
        override fun onSessionUpdateResponse(sessionUpdateResponse: Wallet.Model.SessionUpdateResponse) { }
        override fun onProposalExpired(proposal: Wallet.Model.ExpiredProposal) { this@WalletConnect.proposal = null }
        override fun onRequestExpired(request: Wallet.Model.ExpiredRequest) { note("a request expired before it was answered") }
        override fun onConnectionStateChange(state: Wallet.Model.ConnectionState) { note("connection to the relay: $state") }
        override fun onError(error: Wallet.Model.Error) { note("error: ${error.throwable.message}"); notice = "WalletConnect error: ${error.throwable.message}" }
    }

    /** A message for the user about pairing (a QR code or shared text that could not be used), shown as a pop-up wherever the app is. */
    var alert by mutableStateOf<String?>(null)
        private set

    fun clearAlert() { alert = null }

    /** Pairing from text another app shared to this one: the first `wc:` link in it. */
    fun pairFromSharedText(text: String?) {
        val link = text?.let { WcPolicy.extractPairingLink(it) }
        if (link == null) {
            alert = "The text you shared has no WalletConnect link (it would start with wc:)."
            note("shared text has no WalletConnect link")
            return
        }
        note("WalletConnect link received from a shared text")
        pair(link)
    }

    /** Pairing from a scanned or photographed QR code: only a `wc:` link is accepted; anything else a QR code can hold (a web address, a payment request) is refused. */
    fun pairFromQr(text: String?, source: String) {
        if (text == null) {
            notice = "No QR code could be read from the $source."
            alert = notice
            note("no QR code read from the $source")
            return
        }
        if (!WcPolicy.looksLikePairingLink(text)) {
            notice = "That QR code is not a WalletConnect pairing code (it must contain a link that starts with wc:)."
            alert = notice
            note("QR code from the $source is not a WalletConnect link")
            return
        }
        note("QR code read from the $source")
        pair(text)
    }

    /** Pairs with the app behind a `wc:` link it shows as text or QR code. The app's proposal then arrives in the delegate. */
    fun pair(uri: String) {
        note("pairing link received")
        if (!available && initializing) { pendingLink = uri; return }
        if (!available) { notice = status; return }
        if (!WcPolicy.looksLikePairingLink(uri)) { notice = "That is not a WalletConnect link. It starts with wc:"; return }
        WalletKit.pair(
            Wallet.Params.Pair(uri.trim()),
            onSuccess = { notice = "Pairing started. The app's connection request shows up here in a moment." },
            onError = { e -> notice = "Pairing failed: ${e.throwable.message}" }
        )
    }

    /** Approves the pending connection with these (chain id, address) pairs. The addresses are public; nothing secret is involved. */
    fun approve(accounts: List<Pair<Long, String>>, solana: List<Pair<String, String>> = emptyList()) {
        val p = proposal ?: return
        if (accounts.isEmpty() && solana.isEmpty()) { notice = "This wallet has no networks to offer right now."; return }
        try {
            val supported = LinkedHashMap<String, Wallet.Model.Namespace.Session>()
            if (accounts.isNotEmpty()) {
                supported["eip155"] = Wallet.Model.Namespace.Session(
                    chains = accounts.map { WcPolicy.chain(it.first) },
                    methods = WcPolicy.METHODS,
                    events = WcPolicy.EVENTS,
                    accounts = accounts.map { WcPolicy.account(it.first, it.second) }
                )
            }
            if (solana.isNotEmpty()) {
                // solana: the CAIP-2 chain (cluster) and this wallet's address on it; only the methods WcSolana can verify are announced
                supported["solana"] = Wallet.Model.Namespace.Session(
                    chains = solana.map { it.first },
                    methods = WcPolicy.SOLANA_METHODS,
                    events = emptyList(),
                    accounts = solana.map { WcPolicy.solanaAccount(it.first, it.second) }
                )
            }
            val namespaces = WalletKit.generateApprovedNamespaces(p.sdk, supported)
            WalletKit.approveSession(
                Wallet.Params.SessionApprove(p.sdk.proposerPublicKey, namespaces),
                onSuccess = { refreshSessions() },
                onError = { e -> notice = "Could not connect: ${e.throwable.message}" }
            )
            proposal = null
        } catch (t: Throwable) {
            // typically: the app requires a network or method this wallet does not offer
            notice = "Could not connect: ${t.message ?: "the app needs something this wallet does not offer"}"
            reject()
        }
    }

    fun reject() {
        val p = proposal ?: return
        proposal = null
        WalletKit.rejectSession(
            Wallet.Params.SessionReject(p.sdk.proposerPublicKey, "Rejected by the user"),
            onSuccess = { },
            onError = { e -> notice = "Could not reject: ${e.throwable.message}" }
        )
    }

    fun disconnect(topic: String) {
        WalletKit.disconnectSession(
            Wallet.Params.SessionDisconnect(topic),
            onSuccess = { refreshSessions() },
            onError = { e -> notice = "Could not disconnect: ${e.throwable.message}" }
        )
    }

    fun refreshSessions() {
        sessions = runCatching {
            WalletKit.getListOfActiveSessions().map { s ->
                val ids = runCatching { s.namespaces.values.flatMap { it.accounts } }.getOrDefault(emptyList())
                SessionInfo(s.topic, s.metaData?.name ?: "Unknown app", s.metaData?.url.orEmpty(), WcPolicy.sharedSummary(ids))
            }
        }.getOrDefault(sessions)
    }

    /** Answers a request with an error and tells the user why. */
    private fun answerError(
        topic: String, id: Long, notice: String, code: Int = WcPolicy.REJECT_CODE, message: String = WcPolicy.REJECT_MESSAGE, details: String? = null
    ) {
        this.notice = notice
        this.refusal = notice
        this.refusalDetails = details
        if (details != null) lastRefusedRequest = "$notice\n\n--- request ---\n$details"
        note("refused: $notice")
        sendResponse(topic, Wallet.Model.JsonRpcResponse.JsonRpcError(id = id, code = code, message = message))
    }

    private fun sendResponse(topic: String, response: Wallet.Model.JsonRpcResponse) {
        WalletKit.respondSessionRequest(
            Wallet.Params.SessionRequestResponse(sessionTopic = topic, jsonRpcResponse = response),
            onSuccess = { },
            onError = { e -> notice = "Could not answer a request: ${e.throwable.message}" }
        )
    }

    /** Refuses a queued request and removes it. [reason] is shown to the user and sent to the app. */
    fun refuse(raw: Raw, reason: String) {
        queue = queue.filter { it !== raw }
        answerError(raw.topic, raw.id, "Refused a ${raw.method} request from ${raw.app}: $reason", WcPolicy.REJECT_CODE, reason, details(raw.method, raw.chain, raw.params))
    }

    /** The user said no. */
    fun rejectRequest(raw: Raw) {
        note("you rejected ${raw.method} from ${raw.app}")
        queue = queue.filter { it !== raw }
        notice = "Rejected a ${raw.method} request from ${raw.app}."
        sendResponse(raw.topic, Wallet.Model.JsonRpcResponse.JsonRpcError(id = raw.id, code = WcPolicy.REJECT_CODE, message = "Rejected by the user"))
    }

    /** The request was carried out; [result] is the signature or the transaction hash. */
    fun respondResult(raw: Raw, result: String) {
        note("approved ${raw.method} from ${raw.app}")
        queue = queue.filter { it !== raw }
        sendResponse(raw.topic, Wallet.Model.JsonRpcResponse.JsonRpcResult(id = raw.id, result = result))
    }

    /** The request was accepted but could not be carried out (not enough funds, network error). */
    fun respondFailure(raw: Raw, message: String) {
        note("${raw.method} from ${raw.app} failed: $message")
        queue = queue.filter { it !== raw }
        sendResponse(raw.topic, Wallet.Model.JsonRpcResponse.JsonRpcError(id = raw.id, code = -32603, message = message))
    }

    /** Requests older than the apps wait for (five minutes) are dropped. */
    fun dropStale(nowMs: Long = System.currentTimeMillis()) {
        val fresh = queue.filter { nowMs - it.receivedAtMs < 5 * 60_000L }
        if (fresh.size != queue.size) { note("dropped ${queue.size - fresh.size} request(s) that waited more than five minutes"); queue = fresh }
    }

    /** Asks for the connection to be kept longer. */
    fun extend(topic: String) {
        WalletKit.extendSession(
            Wallet.Params.SessionExtend(topic),
            onSuccess = { notice = "Connection extended."; refreshSessions() },
            onError = { e -> notice = "Could not extend: ${e.throwable.message}" }
        )
    }
}
