package com.cloudrdp.app

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight on-device crash diagnostics (no network, no secrets).
 *
 * 1. Captures uncaught JVM exceptions to `filesDir/last_crash.txt` before chaining to the
 *    platform handler.
 * 2. On Android 11+ reads [ApplicationExitInfo] so that native crashes (SIGSEGV / SIGABRT in
 *    FreeRDP, EGL drivers, CheckJNI aborts) that bypass the JVM handler are still reported.
 */
object CrashDiagnostics {

    private const val TAG = "CrashDiagnostics"
    private const val CRASH_FILE = "last_crash.txt"
    private const val PREFS = "crash_diagnostics"
    private const val KEY_LAST_SEEN_EXIT_TS = "last_seen_exit_ts"
    private const val MAX_TRACE_CHARS = 6_000

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { writeJvmCrash(appContext, thread, throwable) }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
            }
        }
    }

    private fun writeJvmCrash(context: Context, thread: Thread, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val report = buildString {
            appendLine("Cloud RDP ${appVersion(context)} — JVM crash")
            appendLine("Time: ${formatTs(System.currentTimeMillis())}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Thread: ${thread.name}")
            appendLine()
            append(sw.toString().take(MAX_TRACE_CHARS))
        }
        File(context.filesDir, CRASH_FILE).writeText(report)
    }

    /**
     * Returns a human-readable report of the previous crash, if any and not yet dismissed.
     * Must be called off the main thread.
     */
    fun loadPendingReport(context: Context): String? {
        val parts = mutableListOf<String>()
        runCatching {
            val f = File(context.filesDir, CRASH_FILE)
            if (f.exists()) parts += f.readText()
        }.onFailure { Log.w(TAG, "Failed reading crash file", it) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { readLastAbnormalExit(context) }
                .onSuccess { if (it != null) parts += it }
                .onFailure { Log.w(TAG, "Failed reading exit reasons", it) }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n---\n\n")
    }

    fun markReportSeen(context: Context) {
        runCatching { File(context.filesDir, CRASH_FILE).delete() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching
                val latest = am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
                    .firstOrNull()?.timestamp ?: return@runCatching
                prefs(context).edit().putLong(KEY_LAST_SEEN_EXIT_TS, latest).apply()
            }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun readLastAbnormalExit(context: Context): String? {
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
            ?: return null
        val lastSeen = prefs(context).getLong(KEY_LAST_SEEN_EXIT_TS, 0L)
        if (info.timestamp <= lastSeen) return null

        val reasonName = when (info.reason) {
            ApplicationExitInfo.REASON_CRASH -> "JVM crash"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE crash (signal ${info.status})"
            ApplicationExitInfo.REASON_ANR -> "ANR (app not responding)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "Killed: low memory"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Killed: excessive resource usage"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Initialization failure"
            else -> return null
        }

        val trace = if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            info.reason == ApplicationExitInfo.REASON_ANR
        ) {
            runCatching {
                info.traceInputStream?.use { input ->
                    val bytes = input.readBytes()
                    extractPrintable(bytes)
                }
            }.getOrNull()
        } else {
            null
        }

        return buildString {
            appendLine("Cloud RDP ${appVersion(context)} — $reasonName")
            appendLine("Time: ${formatTs(info.timestamp)}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            info.description?.let { appendLine("Description: $it") }
            if (!trace.isNullOrBlank()) {
                appendLine()
                append(trace.take(MAX_TRACE_CHARS))
            }
        }
    }

    /** Tombstones on API 31+ are protobuf; keep readable runs (backtrace frames, abort msg). */
    private fun extractPrintable(bytes: ByteArray): String {
        val out = StringBuilder()
        val run = StringBuilder()
        fun flush() {
            if (run.length >= 6) out.append(run).append('\n')
            run.setLength(0)
        }
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E || c == '\t'.code) run.append(c.toChar()) else if (c == '\n'.code) flush() else flush()
            if (out.length > MAX_TRACE_CHARS) break
        }
        flush()
        return out.toString()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun appVersion(context: Context): String = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        "v${pi.versionName}"
    }.getOrDefault("v?")

    private fun formatTs(ts: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ts))
}
