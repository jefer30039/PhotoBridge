package io.github.jefer30039.photobridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Se da cuenta de que el iPhone dejó de conectarse. Allí no hay quien avise: si caduca la firma de
 * SideStore, la app no se abre ni iOS le da turnos.
 */
class ContactWatch(private val context: Context) {
    private val preferences = context.getSharedPreferences("contact", Context.MODE_PRIVATE)
    private val notifications = context.getSystemService(NotificationManager::class.java)

    private val _lastSeen = MutableStateFlow(preferences.getLong(LAST_SEEN, 0))
    /** 0 si nunca se conectó. */
    val lastSeen: StateFlow<Long> = _lastSeen.asStateFlow()

    /** El iPhone pregunta varias veces en cada envío: basta con anotarlo una vez por minuto. */
    @Synchronized
    fun seen(now: Long = System.currentTimeMillis()) {
        if (now - _lastSeen.value in 0..60_000) return
        _lastSeen.value = now
        preferences.edit { clear(); putLong(LAST_SEEN, now) }
        notifications.cancel(TAG, 0)
    }

    /** No vuelve a avisar hasta que se conecte otra vez. */
    fun mute() {
        preferences.edit { putBoolean(MUTED, true) }
        notifications.cancel(TAG, 0)
    }

    /** Mira una vez al día. También corre con el servidor apagado. */
    fun schedule() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB_ID) != null) return
        scheduler.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(context, ContactJob::class.java))
                .setPeriodic(DAY_MILLIS)
                .setPersisted(true)
                .build(),
        )
    }

    fun check(receives: Boolean, now: Long = System.currentTimeMillis()) {
        val days = silentDays(_lastSeen.value, now) ?: return
        // Un aviso, y después uno por semana.
        val told = preferences.getLong(TOLD_AT, 0)
        if (preferences.getBoolean(MUTED, false) || (told > 0 && now - told < 7 * DAY_MILLIS - HOUR_MILLIS)) return
        preferences.edit { putLong(TOLD_AT, now) }

        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Si deja de sincronizar", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val text = if (receives) "Abre PhotoBridge en el iPhone. Si no se abre, renueva su firma con SideStore."
        else "La recepción está apagada. Enciéndela para seguir recibiendo fotos."
        val mute = PendingIntent.getBroadcast(
            context, 2, Intent(context, MuteReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        notifications.notify(
            TAG, 0,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Hace $days días que el iPhone no se conecta")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(ServerService.openApp(context))
                .addAction(0, "No avisar más", mute)
                .build(),
        )
    }

    companion object {
        private const val JOB_ID = 2
        private const val CHANNEL_ID = "contact"
        private const val TAG = "contact"
        private const val LAST_SEEN = "lastSeen"
        private const val TOLD_AT = "toldAt"
        private const val MUTED = "muted"
        private const val HOUR_MILLIS = 60 * 60 * 1000L
        private const val DAY_MILLIS = 24 * HOUR_MILLIS

        /** `null` si no lleva tanto como para preocuparse. */
        fun silentDays(lastSeen: Long, now: Long): Long? =
            if (lastSeen == 0L) null else ((now - lastSeen) / DAY_MILLIS).takeIf { it >= 3 }
    }
}

class ContactJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as PhotoBridgeApp
        // Encendida ahora, o de las que se encienden solas.
        val receives = app.serverState.value is ServerState.On || AutoStart.isEnabled(this) || AutoStart.isOnBoot(this)
        app.contact.check(receives)
        return false
    }

    override fun onStopJob(params: JobParameters) = false
}

class MuteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = (context.applicationContext as PhotoBridgeApp).contact.mute()
}
