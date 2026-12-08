package com.example.wallet.data

import android.content.Context
import com.example.wallet.chain.CctpPending
import com.example.wallet.chain.Chain
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

/** Remembers burns whose USDC has not been claimed yet, so a transfer is not lost if the app is closed. Holds public data only. */
interface CctpStore {
    fun all(): List<CctpPending>
    fun add(p: CctpPending)
    fun markClaimed(id: String, claimTx: String)
    fun remove(id: String)
}

class PrefsCctpStore(context: Context) : CctpStore {
    private val prefs = context.getSharedPreferences("cctp_pending", Context.MODE_PRIVATE)

    override fun all(): List<CctpPending> = runCatching { decode(prefs.getString("items", "[]") ?: "[]") }.getOrDefault(emptyList())

    override fun add(p: CctpPending) = save(all().filter { it.id != p.id } + p)

    override fun markClaimed(id: String, claimTx: String) =
        save(all().map { if (it.id == id) CctpPending(it.id, it.origin, it.dest, it.amountRaw, it.recipient, it.fast, it.createdAtSec, claimTx) else it })

    override fun remove(id: String) = save(all().filter { it.id != id })

    private fun save(list: List<CctpPending>) {
        prefs.edit().putString("items", encode(list)).apply()
    }

    companion object {
        fun encode(list: List<CctpPending>): String = JSONArray().apply {
            list.forEach {
                put(
                    JSONObject().put("id", it.id).put("origin", it.origin.name).put("dest", it.dest.name).put("amount", it.amountRaw.toString())
                        .put("recipient", it.recipient).put("fast", it.fast).put("at", it.createdAtSec).put("claimTx", it.claimTx ?: JSONObject.NULL)
                )
            }
        }.toString()

        fun decode(json: String): List<CctpPending> {
            val a = JSONArray(json)
            val out = ArrayList<CctpPending>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                runCatching {
                    out.add(
                        CctpPending(
                            id = o.getString("id"), origin = Chain.valueOf(o.getString("origin")), dest = Chain.valueOf(o.getString("dest")),
                            amountRaw = BigInteger(o.getString("amount")), recipient = o.getString("recipient"), fast = o.optBoolean("fast", false),
                            createdAtSec = o.optLong("at", 0L), claimTx = if (o.isNull("claimTx")) null else o.getString("claimTx")
                        )
                    )
                }
            }
            return out
        }
    }
}
