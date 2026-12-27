package io.github.jefer30039.photobridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.text.format.DateFormat
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.github.jefer30039.photobridge.server.DEFAULT_PORT
import io.github.jefer30039.photobridge.server.PROTOCOL_VERSION
import io.github.jefer30039.photobridge.server.PhotoBridgeServer
import io.github.jefer30039.photobridge.server.SERVICE_TYPE
import io.ktor.server.engine.EmbeddedServer
import java.net.BindException
import java.net.Inet4Address
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServerService : LifecycleService() {
    private val app get() = application as PhotoBridgeApp
    private val nsd by lazy { getSystemService(NsdManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }

    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private lateinit var summaryLock: PowerManager.WakeLock

    private var starting: Job? = null
    private var engine: EmbeddedServer<*, *>? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var address: String? = null

    /** Se encendió sola al cargar, y por tanto se apaga sola al desenchufar. */
    private var automatic = false
    private var stopping: Job? = null
    @Volatile private var lastUpload = 0L

    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            stopping?.cancel()
            stopping = if (intent.action == Intent.ACTION_POWER_DISCONNECTED) {
                lifecycleScope.launch { stopWhenQuiet() }
            } else {
                null
            }
        }
    }

    /** No corta un envío a mitad: espera un par de minutos sin recibir nada. */
    private suspend fun stopWhenQuiet() {
        waitUntilQuiet()
        if (automatic) stopSelf()
    }

    private suspend fun waitUntilQuiet() {
        var wait = QUIET_MILLIS
        while (wait > 0) {
            delay(wait)
            val idle = SystemClock.elapsedRealtime() - lastUpload
            wait = if (app.activeUploads.value > 0) QUIET_MILLIS else QUIET_MILLIS - idle
        }
    }

    /** El iPhone no avisa de que terminó: se da por terminado cuando deja de enviar. */
    private suspend fun summarizeWhenQuiet(): Nothing = app.arrivals.current.collectLatest { arrival ->
        if (arrival == null) return@collectLatest
        // Con la pantalla apagada la tablet se dormiría y el aviso saldría al encenderla.
        summaryLock.acquire(2 * QUIET_MILLIS)
        waitUntilQuiet()
        notifySummary(app)
        if (summaryLock.isHeld) summaryLock.release()
    }

    private suspend fun showProgress() = app.arrivals.current.drop(1).collect {
        updateNotification()
        delay(1_000) // Android descarta las notificaciones que cambian demasiado rápido.
    }

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoBridge:upload")
        summaryLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoBridge:summary")
            .apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION") // LOW_LATENCY solo actúa con la pantalla encendida.
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhotoBridge:upload")
        ContextCompat.registerReceiver(
            this,
            unplugged,
            IntentFilter(Intent.ACTION_POWER_DISCONNECTED).apply { addAction(Intent.ACTION_POWER_CONNECTED) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        lifecycleScope.launch { showProgress() }
        lifecycleScope.launch { summarizeWhenQuiet() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            AutoStart.snooze(this)
            stopSelf()
            return START_NOT_STICKY
        }
        // Si ya la encendió alguien, o el inicio de la tablet, el cargador no la vuelve automática.
        automatic = (automatic || starting == null) && intent?.getBooleanExtra(EXTRA_AUTOMATIC, false) == true
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: IllegalStateException) {
            fail("Android no deja encender el servidor ahora. Abre la app y prueba de nuevo.", e)
            return START_NOT_STICKY
        }
        if (starting == null) starting = lifecycleScope.launch { startServer() }
        return START_REDELIVER_INTENT // Conserva si se encendió sola.
    }

    private suspend fun startServer() {
        try {
            engine = withContext(Dispatchers.IO) { bind() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return fail("No se pudo abrir el puerto $DEFAULT_PORT.", e)
        }
        app.serverState.value = ServerState.On(address)
        val lan = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        connectivity.registerNetworkCallback(lan, networkCallback)
    }

    /** Al apagar y encender seguido, el servidor anterior puede tardar un momento en soltar el puerto. */
    private suspend fun bind(): EmbeddedServer<*, *> {
        var attempt = 0
        while (true) {
            try {
                return PhotoBridgeServer(
                    app.store, app.pairing, app.serverId, app.deviceName,
                    onUpload = ::holdLocks, onContact = { app.contact.seen() }, remoteAddress = app::remoteAddress,
                )
                    .engine(DEFAULT_PORT)
                    .also { it.start(wait = false) }
            } catch (e: BindException) {
                if (++attempt == 6) throw e
                delay(500)
            }
        }
    }

    private fun fail(reason: String, cause: Exception) {
        Log.e(TAG, reason, cause)
        app.serverState.value = ServerState.Failed(reason)
        stopSelf()
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val ip = properties.linkAddresses.map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
            lifecycleScope.launch { onAddress(ip) }
        }

        override fun onLost(network: Network) {
            lifecycleScope.launch { onAddress(null) }
        }
    }

    private fun onAddress(ip: String?) {
        if (ip == address) return
        address = ip
        app.serverState.value = ServerState.On(ip)
        updateNotification()
        unadvertise()
        if (ip != null) advertise(ip)
    }

    /** La IP va en el registro TXT: el iPhone la guarda y no tiene que resolver el servicio. */
    private fun advertise(ip: String) {
        val info = NsdServiceInfo().apply {
            serviceName = "PhotoBridge ${app.deviceName}".take(63)
            serviceType = SERVICE_TYPE
            port = DEFAULT_PORT
            setAttribute("v", PROTOCOL_VERSION.toString())
            setAttribute("id", app.serverId)
            setAttribute("ip", ip)
            setAttribute("port", DEFAULT_PORT.toString())
            setAttribute("name", app.deviceName)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                Log.w(TAG, "NSD no se pudo anunciar: $error")
            }
        }
        registration = listener
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun unadvertise() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    /** Los bloqueos cuentan referencias, así que dos subidas a la vez no se pisan. */
    private fun holdLocks(active: Boolean) {
        lastUpload = SystemClock.elapsedRealtime()
        app.activeUploads.update { if (active) it + 1 else it - 1 }
        if (active) {
            wakeLock.acquire(MAX_UPLOAD_MILLIS)
            wifiLock.acquire()
        } else {
            runCatching { wakeLock.release() } // Puede haber vencido por tiempo.
            runCatching { wifiLock.release() }
        }
    }

    override fun onDestroy() {
        unregisterReceiver(unplugged)
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        unadvertise()
        if (summaryLock.isHeld) summaryLock.release()
        val app = app
        engine?.let { running ->
            Thread {
                running.stop(500, 2_000)
                notifySummary(app) // Al final, por si terminaba de llegar un archivo.
            }.start()
        }
        if (app.serverState.value is ServerState.On) app.serverState.value = ServerState.Off
        super.onDestroy()
    }

    private fun updateNotification() =
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())

    private fun notification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .apply {
            val arrival = app.arrivals.current.value
            if (arrival != null) {
                setContentTitle("Recibiendo fotos")
                setContentText("${arrival.count} hasta ahora")
            } else {
                setContentTitle("Listo para recibir fotos")
                setContentText(address?.let { "$it:$DEFAULT_PORT" } ?: "Sin conexión a la red local")
            }
        }
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openApp(this))
        .addAction(
            0, "Apagar",
            PendingIntent.getService(this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE),
        )
        .also {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Servidor", NotificationManager.IMPORTANCE_LOW),
            )
        }
        .build()

    companion object {
        private const val TAG = "PhotoBridge"
        private const val CHANNEL_ID = "server"
        private const val SUMMARY_CHANNEL_ID = "summary"
        private const val SUMMARY_TAG = "summary"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "stop"
        private const val EXTRA_AUTOMATIC = "automatic"
        private const val QUIET_MILLIS = 2 * 60 * 1000L
        private const val MAX_UPLOAD_MILLIS = 60 * 60 * 1000L

        fun openApp(context: Context) = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )

        /** Deja un aviso por sincronización, solo si llegó algo nuevo. */
        private fun notifySummary(app: PhotoBridgeApp) {
            val arrival = app.arrivals.finish() ?: return
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(SUMMARY_CHANNEL_ID, "Fotos recibidas", NotificationManager.IMPORTANCE_LOW),
            )
            val title = if (arrival.count == 1) "Llegó 1 foto o video" else "Llegaron ${arrival.count} fotos y videos"
            val time = DateFormat.getTimeFormat(app).format(Date(arrival.lastAt))
            val summary = NotificationCompat.Builder(app, SUMMARY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText("Terminó a las $time")
                .setWhen(arrival.lastAt)
                .setAutoCancel(true)
                .setContentIntent(openApp(app))
                .build()
            manager.notify(SUMMARY_TAG, (arrival.startedAt / 1000).toInt(), summary)
        }

        private fun stopIntent(context: Context) =
            Intent(context, ServerService::class.java).setAction(ACTION_STOP)

        fun start(context: Context) {
            AutoStart.clearSnooze(context)
            ContextCompat.startForegroundService(context, Intent(context, ServerService::class.java))
        }

        fun startAutomatically(context: Context) = ContextCompat.startForegroundService(
            context, Intent(context, ServerService::class.java).putExtra(EXTRA_AUTOMATIC, true),
        )

        fun stop(context: Context) {
            AutoStart.snooze(context)
            context.stopService(Intent(context, ServerService::class.java))
        }
    }
}
