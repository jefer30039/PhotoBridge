package io.github.jefer30039.photobridge

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.os.Build
import androidx.core.content.edit
import io.github.jefer30039.photobridge.server.Pairing
import io.github.jefer30039.photobridge.server.TokenStore
import io.github.jefer30039.photobridge.storage.LivePhotoJoiner
import io.github.jefer30039.photobridge.storage.MediaStoreFileStore
import io.github.jefer30039.photobridge.storage.ReceivedDatabase
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex

class PhotoBridgeApp : Application() {
    private val preferences by lazy { getSharedPreferences("photobridge", Context.MODE_PRIVATE) }

    val received by lazy { ReceivedDatabase.open(this).received() }
    private val galleryLock = Mutex()
    val livePhotos by lazy { LivePhotoJoiner(this, received, CoroutineScope(SupervisorJob()), galleryLock) }
    val arrivals = Arrivals()
    val store by lazy {
        MediaStoreFileStore(this, received, galleryLock) { file ->
            arrivals.add(file.key, file.receivedAt)
            livePhotos.onReceived(file)
        }
    }
    val pairing by lazy { Pairing(PreferencesTokenStore(preferences)) }

    val serverId: String by lazy {
        preferences.getString("serverId", null)
            ?: UUID.randomUUID().toString().also { preferences.edit { putString("serverId", it) } }
    }

    val deviceName: String by lazy {
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
    }

    override fun onCreate() {
        super.onCreate()
        livePhotos.joinEarlier()
    }

    val serverState = MutableStateFlow<ServerState>(ServerState.Off)

    /** Cuántos archivos están llegando ahora mismo. */
    val activeUploads = MutableStateFlow(0)
}

sealed interface ServerState {
    data object Off : ServerState

    /** [address] es null mientras la tablet no está en una red local. */
    data class On(val address: String?) : ServerState
    data class Failed(val reason: String) : ServerState
}

private class PreferencesTokenStore(private val preferences: SharedPreferences) : TokenStore {
    override fun hashes(): Set<String> = preferences.getStringSet(KEY, null).orEmpty()
    override fun add(hash: String) = preferences.edit { putStringSet(KEY, hashes() + hash) }
    override fun clear() = preferences.edit { remove(KEY) }

    private companion object {
        const val KEY = "tokenHashes"
    }
}
