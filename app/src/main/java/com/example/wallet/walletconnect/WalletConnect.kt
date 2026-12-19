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
 * WalletConnect (Reown WalletKit), CONNECT ONLY. Pairing, showing the app, approving or rejecting the connection, listing and disconnecting connections.
 * Every signing or sending request is refused, see [WcPolicy]. Off unless the build has WALLETCONNECT_PROJECT_ID.
 *
 * The Reown API calls below are written from Reown's published usage page and were NOT compiled before this commit; the first Actions run is the first check.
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

    class SessionInfo(val topic: String, val name: String, val url: String)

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

    fun clearNotice() { notice = null }

    fun init(app: Application) {
        val projectId = BuildConfig.WALLETCONNECT_PROJECT_ID
        if (projectId.isBlank()) return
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
                telemetryEnabled = false
            )
            WalletKit.initialize(
                Wallet.Params.Init(core = CoreClient),
                onSuccess = {
                    WalletKit.setWalletDelegate(delegate)
                    available = true
                    status = "Ready."
                    refreshSessions()
                }
            ) { error ->
                status = "WalletConnect could not start: ${error.throwable.message}"
            }
        } catch (t: Throwable) {
            status = "WalletConnect could not start: ${t.message}"
        }
    }

    private val delegate = object : WalletKit.WalletDelegate {
        override fun onSessionProposal(sessionProposal: Wallet.Model.SessionProposal, verifyContext: Wallet.Model.VerifyContext) {
            val validation = verifyContext.validation.name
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

        override fun onSessionAuthenticate(sessionAuthenticate: Wallet.Model.SessionAuthenticate, verifyContext: Wallet.Model.VerifyContext) {
            notice = "An app asked to sign in with this wallet. Ignored: this wallet is connect-only and does not sign for apps yet."
        }

        override fun onSessionRequest(sessionRequest: Wallet.Model.SessionRequest, verifyContext: Wallet.Model.VerifyContext) {
            refuse(sessionRequest)
        }

        override fun onAuthRequest(authRequest: Wallet.Model.AuthRequest, verifyContext: Wallet.Model.VerifyContext) {
            notice = "An app asked to sign in with this wallet. Ignored: this wallet is connect-only and does not sign for apps yet."
        }

        override fun onSessionDelete(sessionDelete: Wallet.Model.SessionDelete) { refreshSessions() }
        override fun onSessionExtend(session: Wallet.Model.Session) { refreshSessions() }
        override fun onSessionSettleResponse(settleSessionResponse: Wallet.Model.SettledSessionResponse) { refreshSessions() }
        override fun onSessionUpdateResponse(sessionUpdateResponse: Wallet.Model.SessionUpdateResponse) { }
        override fun onProposalExpired(proposal: Wallet.Model.ExpiredProposal) { this@WalletConnect.proposal = null }
        override fun onRequestExpired(request: Wallet.Model.ExpiredRequest) { }
        override fun onConnectionStateChange(state: Wallet.Model.ConnectionState) { }
        override fun onError(error: Wallet.Model.Error) { notice = "WalletConnect error: ${error.throwable.message}" }
    }

    /** Pairs with the app behind a `wc:` link it shows as text or QR code. The app's proposal then arrives in the delegate. */
    fun pair(uri: String) {
        if (!available) { notice = status; return }
        if (!WcPolicy.looksLikePairingLink(uri)) { notice = "That is not a WalletConnect link. It starts with wc:"; return }
        WalletKit.pair(
            Wallet.Params.Pair(uri.trim()),
            onSuccess = { notice = "Pairing started. The app's connection request shows up here in a moment." },
            onError = { e -> notice = "Pairing failed: ${e.throwable.message}" }
        )
    }

    /** Approves the pending connection with these (chain id, address) pairs. The addresses are public; nothing secret is involved. */
    fun approve(accounts: List<Pair<Long, String>>) {
        val p = proposal ?: return
        if (accounts.isEmpty()) { notice = "This wallet has no EVM networks to offer right now."; return }
        try {
            val supported = mapOf(
                "eip155" to Wallet.Model.Namespace.Session(
                    chains = accounts.map { WcPolicy.chain(it.first) },
                    methods = WcPolicy.METHODS,
                    events = WcPolicy.EVENTS,
                    accounts = accounts.map { WcPolicy.account(it.first, it.second) }
                )
            )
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
            WalletKit.getListOfActiveSessions().map { SessionInfo(it.topic, it.metaData?.name ?: "Unknown app", it.metaData?.url.orEmpty()) }
        }.getOrDefault(sessions)
    }

    /** Every signing or sending request gets a refusal. The request's contents are not stored or shown. */
    private fun refuse(request: Wallet.Model.SessionRequest) {
        val app = runCatching { WalletKit.getListOfActiveSessions().firstOrNull { it.topic == request.topic }?.metaData?.name }.getOrNull()
        notice = WcPolicy.refusedNotice(request.request.method, app)
        WalletKit.respondSessionRequest(
            Wallet.Params.SessionRequestResponse(
                sessionTopic = request.topic,
                jsonRpcResponse = Wallet.Model.JsonRpcResponse.JsonRpcError(
                    id = request.request.id, code = WcPolicy.REJECT_CODE, message = WcPolicy.REJECT_MESSAGE
                )
            ),
            onSuccess = { },
            onError = { e -> notice = "Could not answer a request: ${e.throwable.message}" }
        )
    }
}
