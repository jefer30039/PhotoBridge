package io.github.jefer30039.photobridge.storage

import io.github.jefer30039.photobridge.server.editionOf

/** Los dos archivos de una Live Photo. */
internal class LivePair(val photo: ReceivedFile, val video: ReceivedFile)

/** `null` si entre los archivos de esta versión del asset no están las dos mitades. */
internal suspend fun ReceivedDao.livePair(asset: String, edition: String): LivePair? {
    val files = filesOf(asset).filter { editionOf(it.key) == edition }
    val video = files.firstOrNull { it.extension == "mov" } ?: return null
    // Las dos mitades se llaman igual, salvo la extensión.
    val photo = files.firstOrNull { it.extension in STILLS && it.baseName == video.baseName } ?: return null
    return LivePair(photo, video)
}

private val STILLS = setOf("heic", "heif", "jpg", "jpeg")
private val ReceivedFile.original get() = key.substringAfterLast('/')
private val ReceivedFile.extension get() = original.substringAfterLast('.', "").lowercase()
private val ReceivedFile.baseName get() = original.substringBeforeLast('.')
