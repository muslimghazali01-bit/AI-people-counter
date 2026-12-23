package com.peoplecounter.ai

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight crash & runtime warning recorder so any device-specific issue
 * can be viewed and copied straight from the Remote/Diagnostics tab.
 */
object CrashLogger {
    private const val TAG = "CrashLogger"
    private const val FILE_NAME = "last_crash.txt"

    @Volatile
    private var lastRuntimeWarning: String = ""

    fun install(context: Context) {
        val appCtx = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrash(appCtx, "UNCAUGHT [${thread.name}]", throwable)
            } catch (_: Throwable) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun recordWarning(context: Context, source: String, throwable: Throwable) {
        val msg = "$source: ${throwable.javaClass.simpleName}: ${throwable.message}"
        lastRuntimeWarning = msg
        Log.e(TAG, msg, throwable)
        try {
            writeCrash(context.applicationContext, "CAUGHT [$source]", throwable)
        } catch (_: Throwable) {
        }
    }

    fun getLastLog(context: Context): String {
        return try {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (file.exists()) file.readText(Charsets.UTF_8).trim() else ""
        } catch (_: Throwable) {
            lastRuntimeWarning
        }
    }

    fun clearLog(context: Context) {
        lastRuntimeWarning = ""
        try {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
    }

    private fun writeCrash(context: Context, kind: String, t: Throwable) {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val content = buildString {
            appendLine("Masa: $ts")
            appendLine("Jenis: $kind")
            appendLine("Peranti: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT})")
            appendLine("---")
            append(sw.toString().take(3500))
        }
        File(context.filesDir, FILE_NAME).writeText(content, Charsets.UTF_8)
    }
}
