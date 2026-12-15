package com.hikinggear.platform

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.hikinggear.geo.RecordingStatus

/**
 * Keeps Android GPS updates active with a foreground notification and partial wake lock
 * while a hike recording session is running with the screen locked.
 */
class HikeRecordingForegroundService : Service() {
    private var locationManager: LocationManager? = null
    private var locationListener: LocationListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isTracking = false
    private var lastGpsFixElapsedMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        initHikingGearAndroid(this)

        if (intent?.action == ACTION_STOP) {
            stopTracking()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val session = HikeRecordingManager.ensureHydrated(syncController = false)
        if (!hasLocationPermission(this)) {
            stopTracking()
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        val startedForeground = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        if (startedForeground.isFailure) {
            stopTracking()
            stopSelf()
            return START_NOT_STICKY
        }

        if (session?.status != RecordingStatus.RECORDING) {
            stopTracking()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startTracking()
        return START_STICKY
    }

    override fun onDestroy() {
        stopTracking()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val language = AppLanguage.fromCode(LocalFileStore.readLanguageCode())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channelName = if (language == AppLanguage.ENGLISH) {
                    "Hike Recording"
                } else {
                    "Rekaman Pendakian"
                }
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    channelName,
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }

        val title = if (language == AppLanguage.ENGLISH) {
            "Recording hike route"
        } else {
            "Merekam rute pendakian"
        }
        val body = if (language == AppLanguage.ENGLISH) {
            "GPS stays active while the screen is off."
        } else {
            "GPS tetap aktif meski layar dimatikan."
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        launchPendingIntent()?.let { builder.setContentIntent(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun launchPendingIntent(): PendingIntent? {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @SuppressLint("MissingPermission")
    private fun startTracking() {
        if (isTracking) return
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HikingGear:HikeRecording")?.apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }

        lastGpsFixElapsedMs = 0L
        val listener = simpleLocationListener(::handleLocation)

        locationManager = manager
        locationListener = listener
        isTracking = true

        if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            runCatching {
                manager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    MIN_GPS_TIME_MS,
                    MIN_GPS_DISTANCE_M,
                    listener,
                    Looper.getMainLooper(),
                )
            }
        }
        if (manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            runCatching {
                manager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    MIN_NET_TIME_MS,
                    MIN_NET_DISTANCE_M,
                    listener,
                    Looper.getMainLooper(),
                )
            }
        }
    }

    private fun handleLocation(location: Location) {
        val provider = location.provider
        val elapsedNow = SystemClock.elapsedRealtime()
        if (provider == LocationManager.GPS_PROVIDER) {
            lastGpsFixElapsedMs = elapsedNow
        } else if (provider == LocationManager.NETWORK_PROVIDER) {
            val hasRecentGps = lastGpsFixElapsedMs > 0L &&
                (elapsedNow - lastGpsFixElapsedMs) < GPS_FALLBACK_STALE_MS
            val acc = if (location.hasAccuracy()) location.accuracy else Float.MAX_VALUE
            if (hasRecentGps || acc <= 0f || acc > MAX_NETWORK_FALLBACK_ACCURACY_M) {
                return
            }
        }

        val sample = location.toLocationSample()
        HikeRecordingManager.onLocationSample(sample.location, sample.epochMs)
    }

    private fun stopTracking() {
        isTracking = false
        val listener = locationListener
        val manager = locationManager
        if (listener != null && manager != null) {
            runCatching { manager.removeUpdates(listener) }
        }
        locationListener = null
        locationManager = null

        val wl = wakeLock
        if (wl != null && wl.isHeld) {
            runCatching { wl.release() }
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.hikinggear.action.START_RECORDING"
        const val ACTION_STOP = "com.hikinggear.action.STOP_RECORDING"
        private const val CHANNEL_ID = "hiking_gear_recording"
        private const val NOTIFICATION_ID = 4101
        private const val MIN_GPS_TIME_MS = 2_000L
        private const val MIN_GPS_DISTANCE_M = 3f
        private const val MIN_NET_TIME_MS = 5_000L
        private const val MIN_NET_DISTANCE_M = 5f
        private const val GPS_FALLBACK_STALE_MS = 30_000L
        private const val MAX_NETWORK_FALLBACK_ACCURACY_M = 35f
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L
    }
}
