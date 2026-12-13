package com.lagradost.cloudstream3.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.safe

/**
 * Lightweight mediaPlayback foreground service that protects active video playback on
 * Amazon Fire TV Sticks and low-RAM Android TV devices from Fire OS's aggressive
 * Low Memory Killer (lmkd) and Wi-Fi/CPU idle sleep during 5-60+ minute sessions.
 */
class PlayerKeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelfSafely()
            return START_NOT_STICKY
        }

        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_name)

        ensureChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.netflix_play)
            .setContentTitle(title)
            .setContentText(getString(R.string.player_keep_alive_text))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        val startedForeground = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to promote PlayerKeepAliveService to foreground", t)
            false
        }

        if (!startedForeground) {
            stopSelfSafely()
            return START_NOT_STICKY
        }

        acquireLocks()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelfSafely()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        releaseLocks()
        isRunning = false
        super.onDestroy()
    }

    private fun stopSelfSafely() {
        safe { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        releaseLocks()
        isRunning = false
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            safe {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return@safe
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        "Video Playback",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        setShowBadge(false)
                        enableLights(false)
                        enableVibration(false)
                        setSound(null, null)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        safe {
            if (wakeLock == null) {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "MovieAdda:PlayerKeepAlive"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                // Safety timeout of 6 hours so a lock can never leak indefinitely
                wakeLock?.acquire(6L * 60L * 60L * 1000L)
            }
        }
        safe {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "MovieAdda:PlayerWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        safe {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        }
        safe {
            if (wifiLock?.isHeld == true) wifiLock?.release()
            wifiLock = null
        }
    }

    companion object {
        private const val TAG = "PlayerKeepAliveService"
        private const val CHANNEL_ID = "cloudstream3.player.keepalive"
        private const val NOTIFICATION_ID = 917194240
        private const val ACTION_STOP = "com.lagradost.cloudstream3.action.STOP_PLAYER_KEEP_ALIVE"
        private const val EXTRA_TITLE = "extra_title"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context, title: String? = null) {
            safe {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, PlayerKeepAliveService::class.java).apply {
                    if (!title.isNullOrBlank()) putExtra(EXTRA_TITLE, title)
                }
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        fun stop(context: Context?) {
            val appCtx = context?.applicationContext ?: return
            if (!isRunning) return
            safe {
                appCtx.stopService(Intent(appCtx, PlayerKeepAliveService::class.java))
            }
        }
    }
}
