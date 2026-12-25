package io.github.jefer30039.photobridge.server

// La clave es «asset/archivo». Los archivos de una foto editada llevan además la marca de esa
// edición, que cambia si se vuelve a editar: «asset/IMG_1.HEIC» pasa a «asset/IMG_1~pb1735001234567.HEIC».
private val EDITION = Regex("""~pb\d+(?=(\.[^.]*)?$)""")

fun assetOf(key: String): String = key.substringBeforeLast('/')

/** Vacía en los originales. */
fun editionOf(key: String): String = EDITION.find(key.substringAfterLast('/'))?.value.orEmpty()
