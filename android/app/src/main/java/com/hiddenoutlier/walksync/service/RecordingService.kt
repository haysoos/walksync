package com.hiddenoutlier.walksync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.hiddenoutlier.walksync.R
import com.hiddenoutlier.walksync.ble.BlePermissions
import com.hiddenoutlier.walksync.ble.LinkState
import com.hiddenoutlier.walksync.ble.TreadmillLink
import com.hiddenoutlier.walksync.core.Fmt
import com.hiddenoutlier.walksync.core.TrackerState
import com.hiddenoutlier.walksync.core.TreadmillDataParser
import com.hiddenoutlier.walksync.core.Walk
import com.hiddenoutlier.walksync.core.WalkEvent
import com.hiddenoutlier.walksync.core.WalkTracker
import com.hiddenoutlier.walksync.data.Prefs
import com.hiddenoutlier.walksync.data.WalkRepo
import com.hiddenoutlier.walksync.ui.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Live state shared with the UI. */
object Live {
    val running = MutableStateFlow(false)
    val link = MutableStateFlow<LinkState>(LinkState.Stopped)
    val walk = MutableStateFlow<Walk?>(null)
    val speedKmh = MutableStateFlow(0.0)
}

/**
 * Keeps the treadmill connection and the walk recording alive with the screen locked: a connected-device foreground
 * service with a visible notification. Stopping it stops the app's tracking only; it never touches the belt.
 */
class RecordingService : LifecycleService() {
    private lateinit var link: TreadmillLink
    private lateinit var tracker: WalkTracker
    private val events = Mutex()
    private val repo by lazy { WalkRepo.get(this) }
    private val prefs by lazy { Prefs.get(this) }

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        link = TreadmillLink(this) { bytes -> lifecycleScope.launch { onPacket(bytes) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) { shutdown(); return START_NOT_STICKY }
        val address = prefs.device.value?.first
        if (address == null || !BlePermissions.granted(this)) { stopSelf(); return START_NOT_STICKY }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(null),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
        } catch (t: Exception) { // e.g. restarted in the background where Android forbids it; the walk is in Room
            stopSelf(); return START_NOT_STICKY
        }
        if (!Live.running.value) {
            Live.running.value = true
            lifecycleScope.launch { begin(address) }
        }
        return START_STICKY
    }

    private suspend fun begin(address: String) {
        val open = repo.recording()?.toWalk()
        tracker = WalkTracker(prefs.endAfterMin.value * 60_000L, { UUID.randomUUID().toString() },
            TrackerState(open, prefs.lastSeen))
        Live.walk.value = open
        handle(tracker.onTick(System.currentTimeMillis())) // a walk left open by a crash long ago ends now
        repo.retryUnsaved()
        link.start(address)
        lifecycleScope.launch { link.state.collect { Live.link.value = it } }
        lifecycleScope.launch {
            combine(Live.link, Live.walk, prefs.units) { l, w, u -> Triple(l, w, u) }.collect { (l, w, u) ->
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text(l, w, u)))
            }
        }
        lifecycleScope.launch {
            while (true) {
                delay(10_000)
                events.withLock { handle(tracker.onTick(System.currentTimeMillis())) }
            }
        }
    }

    private suspend fun onPacket(bytes: ByteArray) = events.withLock {
        if (!::tracker.isInitialized) return@withLock
        val d = TreadmillDataParser.parse(bytes) ?: return@withLock
        d.speedKmh?.let { Live.speedKmh.value = it }
        handle(tracker.onPacket(System.currentTimeMillis(), d))
        prefs.lastSeen = tracker.lastSeen
    }

    private suspend fun handle(list: List<WalkEvent>) {
        for (e in list) {
            repo.apply(e)
            Live.walk.value = if (e is WalkEvent.Ended) null else e.walk
        }
    }

    private fun text(l: LinkState, w: Walk?, u: com.hiddenoutlier.walksync.core.Units): String = when {
        w != null -> "Walking · ${w.totals.steps} steps · ${Fmt.distance(w.totals.distanceM, u)}"
        l == LinkState.Connected -> "Connected · waiting for the belt to start"
        l == LinkState.BluetoothOff -> "Bluetooth is off"
        else -> "Looking for the treadmill"
    }

    private fun notification(text: String?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text ?: "Looking for the treadmill")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop tracking", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun shutdown() {
        link.stop()
        Live.running.value = false
        Live.link.value = LinkState.Stopped
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // An open walk stays in Room as RECORDING and continues (or ends) next time.
        link.close()
        Live.running.value = false
        Live.link.value = LinkState.Stopped
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "tracking"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "stop"

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, RecordingService::class.java))
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, RecordingService::class.java).setAction(ACTION_STOP)) }

        fun createChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Treadmill tracking", NotificationManager.IMPORTANCE_LOW))
        }
    }
}
