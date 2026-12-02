package com.strmr.tv.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * The settings documents (the server's, the profile's, this device's) and the profile's custom
 * lists, shared for a few seconds. Each feature reads its own slice of them (Home, badges,
 * playback, details info, subtitles, the menu tabs…), so a launch asked for the same three
 * documents 14 times, and every details page asked again for its prewarm.
 *
 * Requests already in flight for the same URL share one call; an answer is reused for
 * [TTL_MS]. Any request that changes something on the server clears everything, and an answer
 * that was in flight while it ran is not kept. Callers that read a document to write it back
 * whole bypass this (`fresh = true` on [ApiClient.sendRaw]).
 */
internal object ReadCache {
    const val TTL_MS = 30_000L

    private class Entry(val value: Deferred<String>, val at: Long, val epoch: Int)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    /** Bumped by [clear]: an answer begun before a change is never stored after it. */
    private var epoch = 0

    fun cacheable(method: String, path: String): Boolean = method == "GET" && (
        path == "/api/settings" ||
            (path.startsWith("/api/users/") && (path.endsWith("/settings") || path.endsWith("/custom-lists"))) ||
            (path.startsWith("/api/clients/") && path.endsWith("/settings"))
        )

    /**
     * Writes that never touch these documents, so they leave them cached: log uploads, playback
     * (progress reports run every few seconds), registering this device, watch state. Any other
     * write clears everything.
     */
    fun keepsCache(path: String): Boolean =
        path.startsWith("/api/logs/") || path.startsWith("/api/playback/") || path.startsWith("/api/video/") || path == "/api/clients/register" ||
            path.contains("/history/progress") || path.contains("/history/watched")

    suspend fun get(key: String, scope: CoroutineScope, load: suspend () -> String): String {
        val now = System.nanoTime() / 1_000_000
        val entry = synchronized(lock) {
            entries[key]?.takeIf { now - it.at < TTL_MS }
                ?: Entry(scope.async { load() }, now, epoch).also { entries[key] = it }
        }
        val value = try {
            entry.value.await()
        } catch (e: Throwable) {
            // A failure is never reused; a caller's own cancellation leaves the shared call running.
            if (e !is CancellationException || entry.value.isCancelled) forget(key, entry)
            throw e
        }
        synchronized(lock) { if (entry.epoch != epoch) forget(key, entry) }
        return value
    }

    private fun forget(key: String, entry: Entry) = synchronized(lock) {
        if (entries[key] === entry) entries.remove(key)
    }

    fun clear() = synchronized(lock) {
        epoch++
        entries.clear()
    }
}
