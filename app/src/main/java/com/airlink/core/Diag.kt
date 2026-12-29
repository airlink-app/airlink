package com.airlink.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small log of what AirLink did, kept on the phone and shared only when the person chooses to.
 * It never holds file names, file contents or people's names; other phones appear by a short code.
 */
object Diag {
    private const val MAX_BYTES = 60_000L
    private var file: File? = null
    private var last = ""
    private val clock = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(target: File) {
        file = target
    }

    @Synchronized
    fun log(event: String) {
        val target = file ?: return
        val line = scrub(event)
        if (line == last) return // a repeating failure would push out everything else
        last = line
        runCatching {
            // Two halves: when the current one fills up it becomes the older one.
            if (target.length() > MAX_BYTES) {
                val old = File(target.path + ".old")
                old.delete()
                target.renameTo(old)
            }
            target.appendText("${clock.format(Date())} $line\n")
        }
    }

    fun error(event: String, error: Throwable) {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("com.airlink") }
        val where = frame?.let { " at ${it.fileName}:${it.lineNumber}" }.orEmpty()
        log("$event: ${error.javaClass.simpleName} ${error.message.orEmpty()}$where")
    }

    /** Removes file locations, which can contain names. */
    fun scrub(text: String): String =
        text.replace(Regex("(content|file)://\\S+"), "(uri)").replace(Regex("/(storage|data|sdcard)/[^:]*"), "(path)")

    @Synchronized
    fun read(): String {
        val target = file ?: return ""
        return listOf(File(target.path + ".old"), target)
            .joinToString("") { runCatching { it.readText() }.getOrDefault("") }
    }

    @Synchronized
    fun clear() {
        val target = file ?: return
        target.delete()
        File(target.path + ".old").delete()
        last = ""
    }
}
