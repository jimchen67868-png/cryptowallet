package com.example.wallet.chain

import org.json.JSONObject
import org.web3j.protocol.http.HttpService
import java.io.IOException
import java.io.InputStream
import java.net.URI

/**
 * A web3j HTTP service that tries a list of public RPC nodes in order. A node that fails (HTTP 403/429/5xx, a timeout, or a
 * message such as publicnode's "Archive requests require a personal token") is skipped and the next one is asked. A normal
 * JSON-RPC answer, including an error such as a revert, is returned as is and never retried elsewhere. Re-sending the same
 * signed transaction to another node is safe: it has the same hash.
 *
 * When every node fails, the error names the call (method and a short block tag such as "latest", never an address, key or
 * transaction data) and each node's reason, so a failure can be traced to one request.
 */
internal class FailoverHttpService(
    private val urls: List<String>,
    /** Test hook: replaces the network. Null in the app. */
    private val transport: ((url: String, request: String) -> InputStream)? = null
) : HttpService(urls.first()) {

    private class Node(url: String) : HttpService(url) {
        fun call(request: String): InputStream = performIO(request)
    }

    private val nodes: Map<String, Node> by lazy { urls.associateWith { Node(it) } }

    @Throws(IOException::class)
    public override fun performIO(request: String): InputStream {
        val failures = ArrayList<String>()
        for (url in urls) {
            try {
                val send = transport
                return if (send != null) send(url, request) else nodes.getValue(url).call(request)
            } catch (e: Exception) {
                failures.add(host(url) + ": " + (e.message ?: e::class.java.simpleName).replace('\n', ' ').take(100))
            }
        }
        throw IOException("${describe(request)} failed on every RPC node. " + failures.joinToString("; "))
    }

    companion object {
        private fun host(url: String) = runCatching { URI(url).host }.getOrNull() ?: url.take(30)

        /** "eth_call(latest)": the method plus the last parameter only when it is a short tag. */
        fun describe(request: String): String = runCatching {
            val o = JSONObject(request)
            val method = o.optString("method", "").ifBlank { "RPC call" }
            val params = o.optJSONArray("params")
            val last = if (params != null && params.length() > 0) params.opt(params.length() - 1) else null
            if (last is String && last.length <= 20) "$method($last)" else method
        }.getOrDefault("RPC call")
    }
}
