package com.refa3y.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.cloudstreampc.Boot
import com.cloudstreampc.server.ServerInfo
import com.cloudstreampc.util.Platform
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Runs REFA3Y (the same server as the Windows build) as a foreground service in its own process, so it keeps serving
 * other devices on the Wi-Fi while the screen is off. Keeps the CPU and Wi-Fi awake with locks.
 */
class ServerService : Service() {
    private val log by lazy { LoggerFactory.getLogger("service") }
    private var started = false
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private val ui = Handler(Looper.getMainLooper())

    companion object {
        const val ACTION_STOP = "com.refa3y.app.STOP"
        private const val CHANNEL = "server"
        private const val NOTIF_ID = 8787

        fun start(c: Context) { c.startForegroundService(Intent(c, ServerService::class.java)) }
        fun stop(c: Context) { c.startService(Intent(c, ServerService::class.java).setAction(ACTION_STOP)) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "REFA3Y server", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { shutDown(); return START_NOT_STICKY }
        // The system restarts a killed service with a null intent; only do that if the user did not press Stop.
        if (intent == null && !State.isWanted(this)) { stopSelf(); return START_NOT_STICKY }
        State.setWanted(this, true)
        goForeground("Starting REFA3Y…")
        if (!started) { started = true; Thread({ runServer() }, "refa3y-boot").start() }
        return START_STICKY
    }

    private fun goForeground(text: String) {
        val n = notification(text)
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, n)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("REFA3Y").setContentText(text)
            .setOngoing(true).setShowWhen(false).setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat), "Stop", stop).build())
            .build()
    }

    private fun refreshNotification() {
        val ip = lanAddresses().firstOrNull()?.second
        val text = if (ip != null) "Running · open http://$ip:$HTTP_PORT on other devices" else "Running · connect this phone to Wi-Fi to share it"
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    private fun runServer() {
        try {
            Thread.setDefaultUncaughtExceptionHandler { t, e -> log.error("Uncaught exception in thread '${t.name}'", e) }
            Platform.android = true
            Platform.dataDirOverride = File(filesDir, "data").apply { mkdirs() }
            Platform.appContext = applicationContext
            Platform.hostName = "refa3y"
            System.setProperty("org.sqlite.tmpdir", cacheDir.path)
            System.setProperty("org.sqlite.lib.path", applicationInfo.nativeLibraryDir)
            System.setProperty("org.sqlite.lib.name", "libsqlitejdbc.so")
            State.setStatus(this, "starting")
            Platform.webDir = WebAssets.unpack(this)
            acquireLocks()
            log.info("starting REFA3Y on Android ${Build.VERSION.RELEASE} (${Build.MODEL}), data ${Platform.dataDirOverride}")
            val err = Boot.start(HTTP_PORT, JELLYFIN_PORT)
            if (err != null) {
                State.setStatus(this, "error", err)
                ui.post { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification("Could not start: $err")) }
                return
            }
            State.setStatus(this, "running")
            ui.post { refreshNotification(); watchNetwork() }
            log.info("REFA3Y is up: ${ServerInfo.lanUrl}")
        } catch (t: Throwable) {
            log.error("server start failed", t)
            State.setStatus(this, "error", (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun acquireLocks() {
        runCatching {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "refa3y:server").apply { setReferenceCounted(false); acquire() }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "refa3y:wifi").apply { setReferenceCounted(false); acquire() }
            multicast = wm.createMulticastLock("refa3y:mdns").apply { setReferenceCounted(false); acquire() }
        }.onFailure { log.warn("locks: ${it.message}") }
    }

    private fun releaseLocks() {
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
        runCatching { multicast?.takeIf { it.isHeld }?.release() }
    }

    private fun watchNetwork() {
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                private fun changed() { Thread { runCatching { Boot.networkChanged() }; ui.post { refreshNotification() } }.start() }
                override fun onAvailable(network: Network) = changed()
                override fun onLost(network: Network) = changed()
                override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) = changed()
            }
            cm.registerDefaultNetworkCallback(cb); netCb = cb
        }.onFailure { log.warn("network watch: ${it.message}") }
    }

    private fun shutDown() {
        State.setWanted(this, false)
        Thread({
            runCatching { netCb?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
            runCatching { Boot.stop() }
            releaseLocks()
            State.setStatus(this, "stopped")
            ui.post {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                // The server lives in its own process: ending it frees everything and makes the next Start a clean one.
                ui.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 500)
            }
        }, "refa3y-stop").start()
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }
}
