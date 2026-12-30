package io.github.f0c.k10bleplus

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the app going with the screen off or another app in front, as long as the radio is connected or a pass is
 * armed: Android would stop the link, the recording and the Doppler otherwise. The work itself is done elsewhere;
 * this is the notification, and the processor kept awake while there is something to receive.
 */
class RadioService : Service() {
    /** All texts come from outside: before Android 13 a service does not know the language chosen in the app. [wake]: sound comes in or a pass is near. [wakeAt]: when to look again, before an armed pass; 0: never. */
    data class Need(val title: String, val text: String, val wake: Boolean, val wakeAt: Long = 0L, val stop: String = "", val channel: String = "")

    private var lock: PowerManager.WakeLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == STOP) { onStop?.invoke(); return START_NOT_STICKY }
        val n = need
        try {
            // even when it is to end at once: startForegroundService() demands it
            ServiceCompat.startForeground(this, 1, note(this, n ?: Need(getString(R.string.app_name), "", false, channel = getString(R.string.tab_radio))), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
        } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }      // no permission for Bluetooth, or not allowed from the background
        if (n == null) { stopSelf(); return START_NOT_STICKY }
        running = this
        if (i?.action == WAKE) onWake?.invoke()
        apply(n)
        return START_NOT_STICKY
    }

    @SuppressLint("WakelockTimeout")                    // let go in apply() and onDestroy()
    private fun apply(n: Need) {
        if (n.wake && lock == null) lock = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "k10bleplus:radio").apply { setReferenceCounted(false); acquire() }
        else if (!n.wake) { lock?.release(); lock = null }
    }

    override fun onDestroy() {
        lock?.release(); lock = null
        if (running === this) running = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "radio"
        private const val STOP = "stop"
        private const val WAKE = "wake"
        private var need: Need? = null
        private var running: RadioService? = null
        /** The button of the notification: disconnect, give up the armed pass. */
        var onStop: (() -> Unit)? = null
        var onWake: (() -> Unit)? = null
        val active: Boolean get() = need != null

        /** What there is to do now; null: nothing, the service ends. From the main thread. */
        fun update(c: Context, n: Need?) {
            if (n == need && (running != null) == (n != null)) return
            val before = need
            need = n
            if (n?.wakeAt != before?.wakeAt) alarm(c, n?.wakeAt ?: 0L)
            val s = running
            // one that is only starting ends by itself: stopped before it has shown its notification, Android ends the app
            if (n == null) { if (s != null) c.stopService(Intent(c, RadioService::class.java)); return }
            if (s != null) {
                s.apply(n)
                try { (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1, note(c, n)) } catch (_: Exception) { }
                return
            }
            if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(c, android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            // refused when the app is in the background: tried again with the next change
            try { ContextCompat.startForegroundService(c, Intent(c, RadioService::class.java)) } catch (_: Exception) { }
        }

        private fun alarm(c: Context, at: Long) {
            val m = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val p = PendingIntent.getForegroundService(c, 2, Intent(c, RadioService::class.java).setAction(WAKE), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            if (at > 0) m.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p) else m.cancel(p)
        }

        private fun note(c: Context, n: Need): android.app.Notification {
            (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel(CHANNEL, n.channel, NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getService(c, 1, Intent(c, RadioService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_radio).setContentTitle(n.title).setContentText(n.text)
                .setContentIntent(open).addAction(0, n.stop, stop).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE).build()
        }
    }
}
