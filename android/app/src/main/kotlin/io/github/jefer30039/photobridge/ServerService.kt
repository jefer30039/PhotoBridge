package io.github.jefer30039.photobridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.PowerManager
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServerService : LifecycleService() {
    private val app get() = application as PhotoBridgeApp
    private val nsd by lazy { getSystemService(NsdManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }

    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock

    private var starting: Job? = null
    private var engine: EmbeddedServer<*, *>? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var address: String? = null

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoBridge:upload")
        @Suppress("DEPRECATION") // LOW_LATENCY solo actúa con la pantalla encendida.
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhotoBridge:upload")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: IllegalStateException) {
            // Android 15 lo rechaza cuando ya se gastaron las 6 horas del día.
            fail("Android no deja encender el servidor ahora. Abre la app y prueba de nuevo.", e)
            return START_NOT_STICKY
        }
        if (starting == null) starting = lifecycleScope.launch { startServer() }
        return START_STICKY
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
                return PhotoBridgeServer(app.store, app.pairing, app.serverId, app.deviceName, ::holdLocks)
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
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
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
        if (active) {
            wakeLock.acquire(MAX_UPLOAD_MILLIS)
            wifiLock.acquire()
        } else {
            runCatching { wakeLock.release() } // Puede haber vencido por tiempo.
            runCatching { wifiLock.release() }
        }
    }

    /** Android 15 avisa al llegar al límite diario; si no se detiene, cierra la app a la fuerza. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        app.serverState.value =
            ServerState.Failed("Android apagó el servidor: alcanzó el límite de 6 horas por día.")
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        unadvertise()
        engine?.let { running -> Thread { running.stop(500, 2_000) }.start() }
        if (app.serverState.value is ServerState.On) app.serverState.value = ServerState.Off
        super.onDestroy()
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Listo para recibir fotos")
        .setContentText(address?.let { "$it:$DEFAULT_PORT" } ?: "Sin conexión a la red local")
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            ),
        )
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
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "stop"
        private const val MAX_UPLOAD_MILLIS = 60 * 60 * 1000L

        private fun stopIntent(context: Context) =
            Intent(context, ServerService::class.java).setAction(ACTION_STOP)

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, ServerService::class.java))

        fun stop(context: Context) {
            context.stopService(Intent(context, ServerService::class.java))
        }
    }
}
