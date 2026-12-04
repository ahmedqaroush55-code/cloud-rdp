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
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight on-device crash diagnostics (no network, no secrets).
 *
 * 1. Captures uncaught JVM exceptions to `filesDir/last_crash.txt` using a self-healing handler
 *    wrapper that re-chains if an OEM ROM replaces the default uncaught exception handler.
 * 2. Records lightweight execution breadcrumbs (`filesDir/breadcrumbs.log`) for connect/GL steps.
 * 3. On Android 11+ reads [ApplicationExitInfo] and trace streams for both JVM and native crashes.
 * 4. Reads own-UID `logcat -d -b crash,main` lines after a crash so boot-classpath `AndroidRuntime`
 *    stack traces are captured even when an OEM handler skips `Thread.UncaughtExceptionHandler`.
 */
object CrashDiagnostics {

    private const val TAG = "CrashDiagnostics"
    private const val CRASH_FILE = "last_crash.txt"
    private const val BREADCRUMBS_FILE = "breadcrumbs.log"
    private const val PREFS = "crash_diagnostics"
    private const val KEY_LAST_SEEN_EXIT_TS = "last_seen_exit_ts"
    private const val MAX_TRACE_CHARS = 6_000
    private const val MAX_LOGCAT_CHARS = 4_500
    private const val MAX_BREADCRUMB_BYTES = 8 * 1024L
    private const val TRIM_BREADCRUMB_BYTES = 4 * 1024

    @Volatile
    private var appContextRef: Context? = null

    private val breadcrumbLock = Any()
    private val crashWriteLock = Any()

    @Volatile
    private var lastRecordedThrowable: WeakReference<Throwable>? = null

    private class CloudRdpUncaughtHandler(
        private val appContext: Context,
        private val delegate: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        private val handling = AtomicBoolean(false)

        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            if (!handling.compareAndSet(false, true)) {
                return
            }
            try {
                runCatching { writeJvmCrash(appContext, thread, throwable) }
                if (delegate != null && delegate !== this) {
                    delegate.uncaughtException(thread, throwable)
                } else {
                    Process.killProcess(Process.myPid())
                }
            } finally {
                handling.set(false)
            }
        }
    }

    /**
     * Ensures our [CloudRdpUncaughtHandler] sits at the top of the default uncaught exception chain.
     * Safe to call repeatedly across Application.onCreate / Activity.onCreate / Activity.onResume.
     */
    @Synchronized
    fun ensureInstalled(context: Context) {
        val appContext = context.applicationContext
        appContextRef = appContext
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current !is CloudRdpUncaughtHandler) {
            Thread.setDefaultUncaughtExceptionHandler(
                CloudRdpUncaughtHandler(appContext, current),
            )
        }
    }

    /** Backward-compatible alias for [ensureInstalled]. */
    fun install(context: Context) = ensureInstalled(context)

    /**
     * Installs [CloudRdpUncaughtHandler] directly on [Thread.currentThread] (e.g., `GLThread`),
     * wrapping any per-thread handler before falling back to the thread group / default handler.
     */
    fun installOnCurrentThread(context: Context) {
        val appContext = context.applicationContext
        if (appContextRef == null) {
            appContextRef = appContext
        }
        val thread = Thread.currentThread()
        val current = thread.uncaughtExceptionHandler
        if (current !is CloudRdpUncaughtHandler) {
            thread.uncaughtExceptionHandler = CloudRdpUncaughtHandler(appContext, current)
        }
    }

    fun breadcrumb(step: String) {
        breadcrumb(appContextRef, step)
    }

    fun breadcrumb(context: Context?, step: String) {
        val ctx = context?.applicationContext ?: appContextRef ?: return
        runCatching {
            val line = "${formatTs(System.currentTimeMillis())} [${Thread.currentThread().name}] $step\n"
            synchronized(breadcrumbLock) {
                val file = File(ctx.filesDir, BREADCRUMBS_FILE)
                if (file.exists() && file.length() > MAX_BREADCRUMB_BYTES) {
                    val bytes = file.readBytes()
                    val start = (bytes.size - TRIM_BREADCRUMB_BYTES).coerceAtLeast(0)
                    val newlineIdx = (start until bytes.size).firstOrNull { bytes[it] == '\n'.code.toByte() }
                    val cutStart = if (newlineIdx != null && newlineIdx + 1 < bytes.size) newlineIdx + 1 else start
                    file.writeBytes(bytes.copyOfRange(cutStart, bytes.size))
                }
                file.appendText(line)
            }
        }
    }

    fun resetBreadcrumbsForNewAttempt(context: Context? = null) {
        val ctx = context?.applicationContext ?: appContextRef ?: return
        runCatching {
            val header = "${formatTs(System.currentTimeMillis())} [${Thread.currentThread().name}] === New Connect Attempt ===\n"
            synchronized(breadcrumbLock) {
                File(ctx.filesDir, BREADCRUMBS_FILE).writeText(header)
            }
        }
    }

    private fun writeJvmCrash(context: Context, thread: Thread, throwable: Throwable) {
        synchronized(crashWriteLock) {
            if (lastRecordedThrowable?.get() === throwable) {
                return
            }
            lastRecordedThrowable = WeakReference(throwable)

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
    }

    /**
     * Returns a human-readable report of the previous crash, if any and not yet dismissed.
     * Must be called off the main thread.
     */
    fun loadPendingReport(context: Context): String? {
        val appContext = context.applicationContext
        val parts = mutableListOf<String>()

        var hasCrashFile = false
        runCatching {
            val f = File(appContext.filesDir, CRASH_FILE)
            if (f.exists()) {
                val txt = f.readText().trim()
                if (txt.isNotEmpty()) {
                    hasCrashFile = true
                    parts += txt
                }
            }
        }.onFailure { Log.w(TAG, "Failed reading crash file", it) }

        var abnormalExitReport: String? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            abnormalExitReport = runCatching { readLastAbnormalExit(appContext) }
                .onFailure { Log.w(TAG, "Failed reading exit reasons", it) }
                .getOrNull()
            if (abnormalExitReport != null) {
                parts += abnormalExitReport
            }
        }

        val detectedCrash = hasCrashFile || abnormalExitReport != null
        val logcatSnippet = if (detectedCrash) {
            runCatching { dumpOwnUidCrashLogcat() }
                .onFailure { Log.w(TAG, "Failed reading own-UID logcat", it) }
                .getOrNull()
        } else {
            null
        }
        val hasFatalInLogcat = logcatSnippet?.contains("FATAL EXCEPTION") == true
        if (!logcatSnippet.isNullOrBlank()) {
            parts += "Logcat (crash/main UID tail):\n$logcatSnippet"
        }

        if (detectedCrash || hasFatalInLogcat) {
            val crumbs = runCatching {
                synchronized(breadcrumbLock) {
                    val f = File(appContext.filesDir, BREADCRUMBS_FILE)
                    if (f.exists()) f.readText().trim() else null
                }
            }.getOrNull()
            if (!crumbs.isNullOrBlank()) {
                parts += "Breadcrumbs:\n${crumbs.takeLast(3_000)}"
            }
        }

        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n---\n\n")
    }

    fun markReportSeen(context: Context) {
        val appContext = context.applicationContext
        runCatching { File(appContext.filesDir, CRASH_FILE).delete() }
        runCatching {
            synchronized(breadcrumbLock) {
                File(appContext.filesDir, BREADCRUMBS_FILE).delete()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = appContext.getSystemService(ActivityManager::class.java) ?: return@runCatching
                val latest = am.getHistoricalProcessExitReasons(appContext.packageName, 0, 1)
                    .firstOrNull()?.timestamp ?: return@runCatching
                prefs(appContext).edit().putLong(KEY_LAST_SEEN_EXIT_TS, latest).apply()
            }
        }
        runCatching {
            ProcessBuilder("logcat", "-c", "-b", "crash")
                .redirectErrorStream(true)
                .start()
                .waitFor(500, TimeUnit.MILLISECONDS)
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

        val trace = runCatching {
            info.traceInputStream?.use { input ->
                val bytes = input.readBytes()
                extractPrintable(bytes)
            }
        }.getOrNull()

        return buildString {
            appendLine("Cloud RDP ${appVersion(context)} — $reasonName")
            appendLine("Time: ${formatTs(info.timestamp)}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Exit metadata: reason=${info.reason}, status=${info.status}, importance=${info.importance}, pssKb=${info.pss}")
            info.description?.let { appendLine("Description: $it") }
            if (!trace.isNullOrBlank()) {
                appendLine()
                append(trace.take(MAX_TRACE_CHARS))
            }
        }
    }

    private fun dumpOwnUidCrashLogcat(): String? {
        val proc = ProcessBuilder("logcat", "-d", "-b", "crash,main", "-v", "time", "-t", "350")
            .redirectErrorStream(true)
            .start()
        val captured = StringBuilder()
        val readerThread = Thread {
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    val matching = mutableListOf<String>()
                    for (line in lines) {
                        val relevant = line.contains("FATAL EXCEPTION") ||
                            line.contains("AndroidRuntime") ||
                            line.contains("CloudRdp") ||
                            line.contains("GLSurfaceView") ||
                            line.contains("EglHelper") ||
                            line.contains("CheckJNI", ignoreCase = true) ||
                            line.contains("Abort", ignoreCase = true) ||
                            line.contains("Caused by:") ||
                            line.contains("com.cloudrdp")
                        if (relevant) {
                            matching += line
                        }
                    }
                    // Keep the most recent lines up to MAX_LOGCAT_CHARS
                    var total = 0
                    val kept = ArrayList<String>()
                    for (line in matching.asReversed()) {
                        if (total + line.length + 1 > MAX_LOGCAT_CHARS && kept.isNotEmpty()) break
                        kept += line
                        total += line.length + 1
                    }
                    kept.asReversed().forEach { captured.appendLine(it) }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val exited = proc.waitFor(1500, TimeUnit.MILLISECONDS)
        if (!exited) {
            proc.destroyForcibly()
        }
        readerThread.join(400)
        return captured.toString().trim().takeIf { it.isNotEmpty() }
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
            if (c in 0x20..0x7E || c == '\t'.code) run.append(c.toChar()) else flush()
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
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ts))
}
