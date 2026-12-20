package com.v2ray.ang.handler

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.ui.HomeActivity
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Cyperio: new app versions. The panel offers them in the X-Cyperio-Update header of the subscription
 * ("android-<abi>=<version>,<file>; android=<version>,<file>"). A newer version is announced once as a
 * notification (tap = download), and is downloaded by the app itself (fetch), because some phones have
 * no browser that opens links from other apps. When the download ends the installer is opened.
 */
object CyperioUpdate {
    const val KEY_LATEST = "cyperio_latest"
    const val KEY_LATEST_FILE = "cyperio_latest_file"
    const val EXTRA_UPDATE = "cyperio_update"
    private const val KEY_NOTIFIED = "cyperio_update_notified"
    private const val CHANNEL = "cyperio_messages"
    private const val NOTIFY_ID = 7_000_001

    /** (version, file) offered for this phone, or null. */
    fun pick(offered: String): Pair<String, String>? {
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val m = Regex("android-" + Regex.escape(abi) + "=([0-9.]+),([A-Za-z0-9._-]+)").find(offered)
            ?: Regex("android=([0-9.]+),([A-Za-z0-9._-]+)").find(offered)
        return m?.let { it.groupValues[1] to it.groupValues[2] }
    }

    fun isNewer(version: String): Boolean {
        val a = version.split(".").map { it.toIntOrNull() ?: 0 }
        val b = BuildConfig.VERSION_NAME.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until max(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Remember what the panel offers and announce a newer version once. */
    fun offer(context: Context, offered: String) {
        val p = pick(offered)
        MmkvManager.encodeSettings(KEY_LATEST, p?.first.orEmpty())
        MmkvManager.encodeSettings(KEY_LATEST_FILE, p?.second.orEmpty())
        if (p == null || !isNewer(p.first)) return
        if (MmkvManager.decodeSettingsString(KEY_NOTIFIED, "") == p.first) return
        if (notify(context, p.first)) MmkvManager.encodeSettings(KEY_NOTIFIED, p.first)
    }

    private fun notify(context: Context, version: String): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.cyperio_messages_channel), NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            context, 1, Intent(context, HomeActivity::class.java).putExtra(EXTRA_UPDATE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = context.getString(R.string.cyperio_update_notice, version)
        nm.notify(NOTIFY_ID, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle("Cyperio")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
        return true
    }

    private const val KEY_PENDING = "cyperio_update_pending"

    /**
     * Download the offered version into the app cache (subUrl = the customer's link: the file is on the same panel).
     * Not the system DownloadManager: its job runs under our uid, which is excluded from our own VPN, so while the
     * VPN is on Android never starts it. Tries the local xray HTTP port first (through the tunnel, as everything
     * else on the phone), then a direct connection. progress gets 0..100 (-1 = size unknown). Null = failed.
     */
    suspend fun fetch(context: Context, subUrl: String, progress: (Int) -> Unit): File? = withContext(Dispatchers.IO) {
        val version = MmkvManager.decodeSettingsString(KEY_LATEST, "").orEmpty()
        val file = MmkvManager.decodeSettingsString(KEY_LATEST_FILE, "").orEmpty()
        val i = subUrl.indexOf("/sub/")
        if (i < 0 || file.isEmpty() || !isNewer(version)) return@withContext null
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFY_ID)
        val url = subUrl.substring(0, i) + "/dl/" + file
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }   // older downloads
        val out = File(dir, "Cyperio-$version.apk")
        for (port in listOf(SettingsManager.getHttpPort(), 0)) {
            if (get(url, port, out, progress)) return@withContext out
        }
        null
    }

    private fun get(url: String, port: Int, out: File, progress: (Int) -> Unit): Boolean {
        val b = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        val user = SettingsManager.getSocksUsername()
        val pass = SettingsManager.getSocksPassword()
        if (port != 0) {
            b.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
            if (!user.isNullOrBlank() && !pass.isNullOrBlank()) b.proxyAuthenticator { _, r ->
                if (r.request.header("Proxy-Authorization") != null) null
                else r.request.newBuilder().header("Proxy-Authorization", Credentials.basic(user, pass)).build()
            }
        }
        val tmp = File(out.path + ".part")
        return try {
            val req = Request.Builder().url(url).header("User-Agent", "Cyperio-Android/${BuildConfig.VERSION_NAME}").build()
            b.build().newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("http ${r.code}")
                val body = r.body ?: throw IllegalStateException("no body")
                val total = body.contentLength()
                var done = 0L
                var shown = -2
                body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != shown) { shown = pct; progress(pct) }
                        }
                    }
                }
                if (total > 0 && done != total) throw IllegalStateException("short read $done/$total")
            }
            if (!tmp.renameTo(out)) throw IllegalStateException("rename failed")
            true
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Cyperio: update download via ${if (port != 0) "tunnel" else "direct"} failed: ${e.message}")
            tmp.delete()
            false
        }
    }

    /** Open the installer for a downloaded file. The first time Android asks to allow installs from Cyperio:
     *  the settings screen opens and resumePending() continues when the customer comes back. */
    fun installFile(activity: Activity, file: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
                MmkvManager.encodeSettings(KEY_PENDING, file.path)
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName)))
                return
            }
            MmkvManager.encodeSettings(KEY_PENDING, "")
            val uri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".cache", file)
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Cyperio: opening the installer failed", e)
        }
    }

    /** Back from the "install unknown apps" screen (onResume): open the installer if it was allowed. */
    fun resumePending(activity: Activity) {
        val path = MmkvManager.decodeSettingsString(KEY_PENDING, "").orEmpty()
        if (path.isEmpty()) return
        val file = File(path)
        if (!file.exists()) { MmkvManager.encodeSettings(KEY_PENDING, ""); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            MmkvManager.encodeSettings(KEY_PENDING, "")   // not allowed: the banner stays, a tap asks again
            return
        }
        installFile(activity, file)
    }
}
