package io.github.jefer30039.photobridge

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Lo que llegó en la sincronización en curso. */
data class Arrival(val count: Int, val startedAt: Long, val lastAt: Long)

/** Cuenta fotos y videos, no archivos: las dos mitades de una Live Photo son una sola. */
class Arrivals {
    private val assets = HashSet<String>()
    private val _current = MutableStateFlow<Arrival?>(null)
    val current: StateFlow<Arrival?> = _current.asStateFlow()

    @Synchronized
    fun add(key: String, at: Long) {
        assets += key.substringBeforeLast('/')
        _current.value = Arrival(assets.size, _current.value?.startedAt ?: at, at)
    }

    /** Cierra la sincronización y devuelve su resumen, o null si no llegó nada nuevo. */
    @Synchronized
    fun finish(): Arrival? = _current.value.also {
        assets.clear()
        _current.value = null
    }
}
