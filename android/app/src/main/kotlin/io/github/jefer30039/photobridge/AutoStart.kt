package io.github.jefer30039.photobridge

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.core.content.edit

/**
 * Enciende el servidor mientras la tablet carga en el Wi-Fi, para que el iPhone la encuentre de
 * noche. Android no avisa a una app cerrada de que se enchufó el cargador, así que se usa un
 * trabajo periódico que solo corre si se cumplen las dos condiciones.
 */
object AutoStart {
    private const val JOB_ID = 1
    private const val PERIOD_MILLIS = 15 * 60 * 1000L
    private const val SNOOZE_MILLIS = 12 * 60 * 60 * 1000L
    private const val ENABLED = "enabled"
    private const val SNOOZED_UNTIL = "snoozedUntil"

    private fun preferences(context: Context) = context.getSharedPreferences("autostart", Context.MODE_PRIVATE)

    fun isEnabled(context: Context) = preferences(context).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit {
            putBoolean(ENABLED, enabled)
            remove(SNOOZED_UNTIL)
        }
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (!enabled) return scheduler.cancel(JOB_ID)
        scheduler.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(context, AutoStartJob::class.java))
                .setRequiresCharging(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPeriodic(PERIOD_MILLIS)
                .setPersisted(true)
                .build(),
        )
    }

    /** Si alguien lo apaga a mano, que no se vuelva a encender a los 15 minutos. */
    fun snooze(context: Context) = preferences(context).edit {
        putLong(SNOOZED_UNTIL, System.currentTimeMillis() + SNOOZE_MILLIS)
    }

    fun clearSnooze(context: Context) = preferences(context).edit { remove(SNOOZED_UNTIL) }

    fun isSnoozed(context: Context) =
        System.currentTimeMillis() < preferences(context).getLong(SNOOZED_UNTIL, 0)
}

class AutoStartJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val running = (application as PhotoBridgeApp).serverState.value is ServerState.On
        if (!running && AutoStart.isEnabled(this) && !AutoStart.isSnoozed(this)) {
            try {
                ServerService.startAutomatically(this)
            } catch (e: IllegalStateException) {
                // Desde Android 12 hace falta que la app esté excluida del ahorro de batería.
                Log.w("PhotoBridge", "Android no dejó encender el servidor", e)
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters) = false
}
