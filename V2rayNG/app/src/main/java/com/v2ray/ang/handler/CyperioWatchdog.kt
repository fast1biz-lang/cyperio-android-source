package com.v2ray.ang.handler

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Cyperio: keeps the tunnel alive while the app is in the background (VPN service process).
 *
 * Every 30 s it asks whether traffic still gets through the tunnel. After two failures in a row
 * (about a minute) it moves the running tunnel to the next server that answers, e.g. when an Iran
 * entry server goes down, without the customer opening the app. The VPN stays up during the move
 * (see [CoreServiceManager.switchServer]). While the home screen is on screen it does nothing:
 * the screen runs its own check and reconnect then.
 *
 * Nothing answers directly (phone offline, internet down): it leaves the tunnel alone. A full round
 * with no working server (e.g. data used up): it waits 5 minutes before the next round.
 */
object CyperioWatchdog {

    private const val CHECK_MS = 30_000L
    private const val BACKOFF_MS = 5 * 60_000L
    private const val UI_FRESH_MS = 150_000L   // the home screen marks itself every 60 s

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Synchronized
    fun start(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        job = scope.launch {
            var fails = 0
            while (isActive) {
                delay(CHECK_MS)
                if (uiOpen() || !CoreServiceManager.isRunning() || CyperioServers.currentSub() == null) {
                    fails = 0
                    continue
                }
                if (CyperioServers.tunnelWorks()) {
                    fails = 0
                    continue
                }
                if (++fails < 2) continue
                fails = 0
                LogUtil.w(AppConfig.TAG, "Cyperio watchdog: the tunnel passes no traffic, looking for another server")
                if (!recover(app)) delay(BACKOFF_MS)
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    private fun uiOpen(): Boolean =
        System.currentTimeMillis() - MmkvManager.decodeSettingsLong(CyperioServers.KEY_UI_SEEN, 0L) < UI_FRESH_MS

    /** True when the tunnel works again (or the home screen took over). */
    private suspend fun recover(context: Context): Boolean {
        val country = MmkvManager.decodeSettingsString(CyperioServers.KEY_COUNTRY, "").orEmpty()
        val ranked = CyperioServers.rank(country, CyperioServers.load())
        if (ranked.isEmpty()) {
            LogUtil.w(AppConfig.TAG, "Cyperio watchdog: no server answers directly (offline?), leaving the tunnel as it is")
            return true   // nothing to switch to; check again in 30 s as usual
        }
        val current = MmkvManager.getSelectServer()
        // the other servers first; the current one last (it may have been a short hiccup)
        val order = ranked.filter { it.guid != current } + ranked.filter { it.guid == current }
        for (c in order.take(4)) {
            if (uiOpen() || !CoreServiceManager.isRunning()) return true
            // same rule as the home screen: via Iran, Iranian sites go direct; outside Iran everything is tunneled
            SettingsManager.resetRoutingRulesetsFromPresets(context, if (c.viaIran) 3 else 2)
            if (!CoreServiceManager.switchServer(c.guid)) {
                if (!CoreServiceManager.isRunning()) return true   // the switch took the VPN down: nothing left to watch
                continue
            }
            delay(1500)
            if (CyperioServers.tunnelWorks()) {
                LogUtil.i(AppConfig.TAG, "Cyperio watchdog: moved to ${c.country} (${c.host}:${c.port})")
                return true
            }
        }
        LogUtil.w(AppConfig.TAG, "Cyperio watchdog: no server works now, trying again later")
        return false
    }
}
