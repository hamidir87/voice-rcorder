package com.example.voicenotes

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Logger {
    private var file: File? = null
    private var inited = false
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Synchronized
    fun init(c: Context) {
        if (inited) return
        val dir = File(c.getExternalFilesDir(null) ?: c.filesDir, "logs")
        dir.mkdirs()
        file = File(dir, "app_log.txt")
        inited = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            log("CRASH", Log.getStackTraceString(e))
            prev?.uncaughtException(t, e)
        }
        log("INFO", "logger ready: ${file?.absolutePath}")
    }

    @Synchronized
    fun log(tag: String, msg: String) {
        Log.d("VoiceNotes", "[$tag] $msg")
        val f = file ?: return
        try {
            if (f.length() > 1_000_000) {
                val old = File(f.parentFile, "app_log_old.txt")
                old.delete()
                f.renameTo(old)
            }
            f.appendText("${fmt.format(Date())} [$tag] $msg\n")
        } catch (_: Exception) {
        }
    }

    fun path(): String = file?.absolutePath ?: ""

    @Synchronized
    fun tail(n: Int, hideHb: Boolean = false): String {
        val f = file ?: return ""
        return try {
            var lines = f.readLines()
            if (hideHb) lines = lines.filter { !it.contains("[HB]") }
            lines.takeLast(n).joinToString("\n")
        } catch (e: Exception) {
            ""
        }
    }
}
