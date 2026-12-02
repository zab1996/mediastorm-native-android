package com.strmr.tv.home

import com.strmr.tv.api.ApiClient
import com.strmr.tv.api.ApiJson
import com.strmr.tv.app.App
import com.strmr.tv.app.AppBuild
import com.strmr.tv.app.AppLog
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * The server's answers behind the last Home a profile saw, kept on disk so the next launch can
 * draw that Home at once (from the same code, replaying the answers) while the real load runs
 * and replaces each row as it arrives.
 *
 * As a coroutine context element it either records every GET answer made under it (a full
 * load), or replays them: [ApiClient.sendRaw] answers from [bodies] and throws [Miss] for
 * anything not recorded, so a replay never touches the network. Keyed by path and query only,
 * since the host of a remote-access connection changes between launches.
 *
 * Stored in no-backup storage, one file per server, account, profile and Home view, from this
 * build only; deleted on sign-out.
 */
class HomeSnapshot private constructor(val replaying: Boolean, val bodies: MutableMap<String, String>) :
    AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<HomeSnapshot> {
        /** Older than this, a snapshot is more misleading than useful. */
        private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        private val writer = Executors.newSingleThreadExecutor()
        private val dir: File get() = File(App.context.noBackupFilesDir, "home-snapshot")

        fun recording() = HomeSnapshot(false, ConcurrentHashMap())

        /** The saved answers for this view, or null when there are none (or they are stale or from another build). */
        suspend fun replaying(view: String): HomeSnapshot? = withContext(Dispatchers.IO) {
            val file = file(view) ?: return@withContext null
            runCatching {
                if (!file.exists()) return@runCatching null
                val saved = ApiJson.decodeFromString<Saved>(file.readText())
                if (saved.build != AppBuild.VERSION_CODE || System.currentTimeMillis() - saved.savedAt > MAX_AGE_MS) null
                else HomeSnapshot(true, saved.bodies.toMutableMap())
            }.onFailure { AppLog.w("Home", "snapshot unreadable: ${it.message}") }.getOrNull()
        }

        /** The request key: path and query, without the host. */
        fun key(url: okhttp3.HttpUrl): String = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")

        fun clearAll() {
            writer.execute { runCatching { dir.deleteRecursively() } }
        }

        private fun file(view: String): File? {
            val account = ApiClient.session?.username ?: return null
            val id = "${ApiClient.baseUrl.host}:${ApiClient.baseUrl.port}|$account|${ApiClient.profileId}|$view"
            val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
            return File(dir, "${hash.take(32)}.json")
        }
    }

    /** Saves what this recording captured (on a background thread). */
    fun save(view: String) {
        if (replaying || bodies.isEmpty()) return
        val file = file(view) ?: return
        val saved = Saved(AppBuild.VERSION_CODE, System.currentTimeMillis(), HashMap(bodies))
        writer.execute {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.path + ".tmp")
                tmp.writeText(ApiJson.encodeToString(Saved.serializer(), saved))
                tmp.renameTo(file)
            }.onFailure { AppLog.w("Home", "snapshot not saved: ${it.message}") }
        }
    }

    /** A request the snapshot has no answer for; the replayed row is just left out. */
    class Miss(key: String) : IOException("not in the Home snapshot: $key")

    @Serializable
    private class Saved(val build: Int, val savedAt: Long, val bodies: Map<String, String>)
}
