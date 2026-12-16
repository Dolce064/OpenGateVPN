package com.payaq.opengatevpn.data.quality

import android.content.Context
import android.util.AtomicFile
import com.payaq.opengatevpn.ui.main.LogEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Local, bounded diagnostics. Never upload automatically or collect raw system logs. */
object Diagnostics {
    const val LIMIT = 400
    private val writer = Executors.newSingleThreadScheduledExecutor()
    private val pending = LatestSnapshot<List<LogEntry>>()
    private const val SAVE_INTERVAL_MS = 350L
    private val installed = AtomicBoolean(false)
    private fun history(context: Context) = AtomicFile(File(context.noBackupFilesDir, "diagnostics.json"))
    private fun crash(context: Context) = AtomicFile(File(context.noBackupFilesDir, "last-crash.txt"))
    private fun write(file: AtomicFile, data: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
    fun load(context: Context): List<LogEntry> = try {
        val array = JSONArray(String(history(context).readFully(), Charsets.UTF_8))
        (0 until array.length()).mapNotNull { i ->
            val obj = array.optJSONObject(i) ?: return@mapNotNull null
            LogEntry(timestamp = obj.getLong("time"), event = obj.getString("event"),
                detail = obj.getString("detail"), id = obj.getString("id"))
        }.distinctBy { it.id }.takeLast(LIMIT)
    } catch (_: Exception) { emptyList() }

    fun save(context: Context, logs: List<LogEntry>) {
        val app = context.applicationContext
        if (pending.offer(logs.takeLast(LIMIT))) scheduleWrite(app)
    }

    private fun scheduleWrite(app: Context) {
        writer.schedule({
            try {
                val snapshot = pending.take()
                if (snapshot != null) {
                    val array = JSONArray()
                    snapshot.forEach {
                        array.put(JSONObject().put("time", it.timestamp).put("event", it.event)
                            .put("detail", it.detail.take(1000)).put("id", it.id))
                    }
                    write(history(app), array.toString().toByteArray(Charsets.UTF_8))
                }
            } catch (_: Exception) {
                // Diagnostics must not terminate the VPN controller.
            } finally {
                if (pending.finish()) scheduleWrite(app)
            }
        }, SAVE_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    fun lastCrash(context: Context): String? = try {
        String(crash(context).readFully(), Charsets.UTF_8).take(12000)
    } catch (_: Exception) { null }

    fun clearCrash(context: Context) {
        try { crash(context).delete() } catch (_: Exception) { }
    }

    fun installCrashRecorder(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val report = buildString {
                    appendLine("App crash at " + System.currentTimeMillis())
                    // No exception messages, configuration, credentials or system dump.
                    var cause: Throwable? = error
                    var depth = 0
                    while (cause != null && depth++ < 4) {
                        val current = cause
                        appendLine(current.javaClass.name)
                        current.stackTrace.take(40).forEach { appendLine("  at " + it.toString()) }
                        cause = current.cause
                    }
                }
                write(crash(app), report.take(12000).toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) { }
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }
}
