package com.v2ray.ang.handler

import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.max

/**
 * Cyperio: the customer's servers and how to pick one. Shared by the home screen (UI process)
 * and [CyperioWatchdog] (VPN service process); both read the same multi-process MMKV.
 */
object CyperioServers {

    const val KEY_COUNTRY = "cyperio_country"
    const val KEY_PREFER = "cyperio_prefer"
    const val KEY_PREFER_OUT = "cyperio_prefer_out"
    /** Last time (ms) the home screen was on screen; it does its own health checks then. */
    const val KEY_UI_SEEN = "cyperio_ui_seen"

    val IRAN_PREFERENCE = listOf("Bulgaria", "Sweden", "France", "Poland")
    /** One line of assets/cyperio_countries.txt (made by tools/make_countries.js, shared by all three apps). */
    data class Country(val code: String, val key: String, val fa: String, val words: Regex) {
        /** 🇹🇷 from "TR" */
        val flag: String get() = code.map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")
    }

    val COUNTRIES: List<Country> by lazy {
        try {
            AngApplication.application.assets.open("cyperio_countries.txt").bufferedReader().useLines { lines ->
                lines.map { it.split("|") }.filter { it.size == 4 }.map { p ->
                    val words = p[3].split(",").joinToString("|") { Regex.escape(it) }
                    Country(p[0], p[1], p[2], Regex("(?<![\\p{L}])(?:$words)(?![\\p{L}])", RegexOption.IGNORE_CASE))
                }.toList()
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Cyperio: country list", e)
            emptyList()
        }
    }

    /** The country a server name speaks of; the longest name wins ("Guinea-Bissau", not "Guinea"). */
    fun countryIn(place: String): Country? =
        COUNTRIES.mapNotNull { c -> c.words.find(place)?.let { c to it.value.length } }.maxByOrNull { it.second }?.first

    data class Candidate(
        val guid: String,
        val country: String,
        val viaIran: Boolean,
        val host: String,
        val port: Int,
        var latencyMs: Long = -1
    )

    fun currentSub(): SubscriptionCache? =
        MmkvManager.decodeSubscriptions().firstOrNull { it.subscription.url.isNotBlank() }

    /** VLESS servers of the customer's subscription, with the country read from the server name. */
    fun load(): List<Candidate> {
        val sub = currentSub() ?: return emptyList()
        return MmkvManager.decodeServerList(sub.guid).mapNotNull { guid ->
            val p = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            if (p.configType != EConfigType.VLESS) return@mapNotNull null
            val host = p.server ?: return@mapNotNull null
            val port = p.serverPort?.toIntOrNull() ?: return@mapNotNull null
            val label = p.remarks.substringAfter(" - ", p.remarks)
            val m = Regex("^Iran to (.+?)(\\s*\\(|$)", RegexOption.IGNORE_CASE).find(label)
            val place = m?.groupValues?.get(1) ?: label
            Candidate(guid, countryIn(place)?.key ?: place.trim(), m != null, host, port)
        }
    }

    /** TCP connect time to every candidate; unreachable ones are dropped, the best one comes first. */
    suspend fun rank(country: String, all: List<Candidate>): List<Candidate> = coroutineScope {
        // "automatic" never picks the Iranian-IP exit: that one is only for whoever asks for it by name
        val pool = all.filter { if (country.isEmpty()) it.country != "Iran" else it.country == country }.ifEmpty { all }
        pool.map { c ->
            async(Dispatchers.IO) {
                c.latencyMs = try {
                    val t0 = System.currentTimeMillis()
                    Socket().use { it.connect(InetSocketAddress(c.host, c.port), 2500) }
                    max(1L, System.currentTimeMillis() - t0)
                } catch (_: Exception) {
                    -1
                }
            }
        }.awaitAll()
        // Latency in 100 ms steps: entries that answer about equally fast count as equal, and then
        // the subscription order decides (the panel lists the entry with the faster line abroad first;
        // sortedBy is stable and `pool` is in subscription order). From Iran the exit country matters
        // more than a few ms to the entry server.
        // exit countries, best first: the panel's order (X-Cyperio-Prefer) if it sent one, else the built-in one
        val order = MmkvManager.decodeSettingsString(KEY_PREFER, "").orEmpty().split(",").map { it.trim() }
            .filter { it.isNotEmpty() }.ifEmpty { IRAN_PREFERENCE }
        // direct servers (customers outside Iran): the panel's order, unless a preferred one answers ~100 ms slower
        val outOrder = MmkvManager.decodeSettingsString(KEY_PREFER_OUT, "").orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        pool.filter { it.latencyMs > 0 }.sortedBy { c ->
            val pref = order.indexOf(c.country).let { if (it < 0) order.size else it }
            if (!c.viaIran && country.isEmpty() && outOrder.isNotEmpty()) {
                c.latencyMs / 100 * 100 + outOrder.indexOf(c.country).let { if (it < 0) outOrder.size else it } * 50
            } else {
                c.latencyMs / 100 * 100 + if (c.viaIran && country.isEmpty()) pref * 400 else 0
            }
        }
    }

    /** True if a request through the tunnel's local proxy reaches the internet. */
    suspend fun tunnelWorks(): Boolean = withContext(Dispatchers.IO) {
        try {
            HttpUtil.getUrlContentWithUserAgent(
                UrlContentRequest(
                    url = "https://www.gstatic.com/generate_204",
                    timeout = 8000,
                    httpPort = SettingsManager.getHttpPort(),
                    proxyUsername = SettingsManager.getSocksUsername(),
                    proxyPassword = SettingsManager.getSocksPassword()
                )
            )
            true
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Cyperio: tunnel test failed: ${e.message}")
            false
        }
    }
}
