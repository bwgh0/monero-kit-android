package io.horizontalsystems.monerokit

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import java.net.HttpURLConnection
import java.net.URL

/** The local regtest chain of `mo regtest`. No real funds. */
internal class Regtest(val faucetAddress: String) {
    companion object {
        private val HOST: String by lazy { InstrumentationRegistry.getArguments().getString("regtestHost").orEmpty() }
        val WALLET_NODE get() = "$HOST:18095"

        fun require(): Regtest {
            assumeTrue("needs -e regtestHost <host> (mo regtest status)", HOST.isNotEmpty())
            val address = runCatching {
                rpc("http://$HOST:18081/json_rpc", "get_info", JSONObject())
                rpc("http://$HOST:18095/json_rpc", "get_info", JSONObject())
                rpc("http://$HOST:18083/json_rpc", "get_address", JSONObject()).getString("address")
            }.getOrNull()
            assumeTrue("the regtest chain is not running (mo regtest status)", address != null)
            return Regtest(address!!)
        }

        fun rpc(url: String, method: String, params: JSONObject): JSONObject {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 3_000
            connection.readTimeout = 120_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject().put("jsonrpc", "2.0").put("id", "0").put("method", method).put("params", params)
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val response = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            response.optJSONObject("error")?.let { throw IllegalStateException("$method: $it") }
            return response.getJSONObject("result")
        }
    }

    fun height(): Long = rpc("http://$HOST:18081/json_rpc", "get_info", JSONObject()).getLong("height")

    /** Returns the hash of the faucet's transfer. */
    fun fund(address: String, atomic: Long): String {
        val destination = JSONObject().put("amount", atomic).put("address", address)
        return rpc("http://$HOST:18083/json_rpc", "transfer", JSONObject().put("destinations", JSONArray().put(destination)).put("priority", 0))
            .getString("tx_hash")
    }

    fun mine(blocks: Int) {
        rpc("http://$HOST:18081/json_rpc", "generateblocks", JSONObject().put("amount_of_blocks", blocks).put("wallet_address", faucetAddress))
    }
}
