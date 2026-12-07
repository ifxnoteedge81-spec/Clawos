package com.example.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CrashRecord(
    val id: String,
    val timestampIso: String,
    val threadName: String,
    val exceptionType: String,
    val message: String,
    val deviceSummary: String,
    val stackTrace: String
)

class CrashCatcher(private val context: Context) : Thread.UncaughtExceptionHandler {

    private val crashDir = File(context.filesDir, "crash_logs").apply { mkdirs() }
    private val historyFile = File(crashDir, "crash_history.jsonl")
    private val latestFile = File(crashDir, "latest_crash.txt")
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    private val _crashes = MutableStateFlow<List<CrashRecord>>(emptyList())
    val crashes: StateFlow<List<CrashRecord>> = _crashes.asStateFlow()

    fun install() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current !== this) {
            previousHandler = current
            Thread.setDefaultUncaughtExceptionHandler(this)
        }
        reloadCrashes()
    }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            val record = buildCrashRecord(thread, throwable)
            persistCrash(record)
        } catch (_: Throwable) {
            // Avoid infinite crash loop inside exception handler
        } finally {
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun recordNonFatal(tag: String, throwable: Throwable) {
        try {
            val record = buildCrashRecord(Thread.currentThread(), throwable, prefix = tag)
            persistCrash(record)
            reloadCrashes()
        } catch (_: Throwable) {
            // Safe no-op
        }
    }

    private fun buildCrashRecord(
        thread: Thread,
        throwable: Throwable,
        prefix: String = "FATAL"
    ): CrashRecord {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
        val memInfo = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        am?.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / (1024L * 1024L)
        val totalMb = memInfo.totalMem / (1024L * 1024L)
        val deviceSummary =
            "${Build.MANUFACTURER} ${Build.MODEL} | SDK ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE}) | RAM ${availMb}/${totalMb}MB"

        return CrashRecord(
            id = "${System.currentTimeMillis()}",
            timestampIso = iso,
            threadName = "$prefix:${thread.name}",
            exceptionType = throwable::class.java.name,
            message = throwable.message ?: "(no message)",
            deviceSummary = deviceSummary,
            stackTrace = sw.toString()
        )
    }

    private fun persistCrash(record: CrashRecord) {
        val json = JSONObject().apply {
            put("id", record.id)
            put("timestampIso", record.timestampIso)
            put("threadName", record.threadName)
            put("exceptionType", record.exceptionType)
            put("message", record.message)
            put("deviceSummary", record.deviceSummary)
            put("stackTrace", record.stackTrace)
        }
        historyFile.appendText(json.toString() + "\n")
        latestFile.writeText(
            buildString {
                appendLine("=== ClawOS Crash Report ===")
                appendLine("Time: ${record.timestampIso}")
                appendLine("Thread: ${record.threadName}")
                appendLine("Device: ${record.deviceSummary}")
                appendLine("Exception: ${record.exceptionType}: ${record.message}")
                appendLine()
                appendLine(record.stackTrace)
            }
        )
    }

    fun reloadCrashes() {
        if (!historyFile.exists()) {
            _crashes.value = emptyList()
            return
        }
        val list = historyFile.readLines()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                runCatching {
                    val obj = JSONObject(line)
                    CrashRecord(
                        id = obj.optString("id"),
                        timestampIso = obj.optString("timestampIso"),
                        threadName = obj.optString("threadName"),
                        exceptionType = obj.optString("exceptionType"),
                        message = obj.optString("message"),
                        deviceSummary = obj.optString("deviceSummary"),
                        stackTrace = obj.optString("stackTrace")
                    )
                }.getOrNull()
            }
            .reversed()
        _crashes.value = list
    }

    fun getLatestCrashReportText(): String {
        return if (latestFile.exists()) {
            latestFile.readText()
        } else {
            "No crashes recorded."
        }
    }

    fun clearAllCrashes() {
        historyFile.delete()
        latestFile.delete()
        _crashes.value = emptyList()
    }
}
