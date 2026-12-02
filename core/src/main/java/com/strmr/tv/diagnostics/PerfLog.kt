package com.strmr.tv.diagnostics

import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Response

/**
 * Measurement markers for the performance work (logcat tag `strmr.Perf`, never the log file):
 * `t=` is ms since the process started, so cold-start numbers need no clock matching.
 * `adb logcat -s strmr.Perf` reads them.
 */
object PerfLog {
    private val processStart = Process.getStartElapsedRealtime()
    private val firsts = ConcurrentHashMap.newKeySet<String>()

    fun now(): Long = SystemClock.elapsedRealtime() - processStart

    fun mark(event: String, detail: String = "") {
        Log.i("strmr.Perf", "t=${now()} $event" + if (detail.isEmpty()) "" else " $detail")
    }

    /** Only the first time this process reaches [event] (e.g. Home's first row). */
    fun first(event: String, detail: String = "") {
        if (firsts.add(event)) mark(event, detail)
    }

    /** Every API request: method, path, status, wall time and bytes off the wire (before gzip decoding). */
    val http = EventListener.Factory { CallTimer() }

    private class CallTimer : EventListener() {
        private var started = 0L
        private var code = 0
        private var bytes = 0L

        override fun callStart(call: Call) { started = SystemClock.elapsedRealtime() }
        override fun responseHeadersEnd(call: Call, response: Response) {
            code = response.code
            // A video stream's body runs for the whole playback: log it at its first byte.
            if (call.request().url.encodedPath.endsWith("/video/stream")) log(call, "headers")
        }
        override fun responseBodyEnd(call: Call, byteCount: Long) { bytes = byteCount }
        override fun callEnd(call: Call) { if (!call.request().url.encodedPath.endsWith("/video/stream")) log(call, "end") }
        override fun callFailed(call: Call, ioe: IOException) { log(call, "failed:${ioe.javaClass.simpleName}") }

        private fun log(call: Call, how: String) {
            val req = call.request()
            mark("http", "${req.method} ${req.url.encodedPath} code=$code ms=${SystemClock.elapsedRealtime() - started} bytes=$bytes $how")
        }
    }
}
