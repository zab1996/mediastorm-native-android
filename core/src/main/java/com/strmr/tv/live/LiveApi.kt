package com.strmr.tv.live

import com.strmr.tv.api.ApiClient
import com.strmr.tv.api.ApiError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** `GET /api/live/epg/status`: [enabled] is already resolved with the profile's override. */
@Serializable
data class EpgStatus(
    val enabled: Boolean = false,
    val refreshing: Boolean = false,
    val lastRefresh: String? = null,
    val lastError: String? = null,
)

@Serializable
private data class LiveStart(
    val streamUrl: String? = null,
    val isDirect: Boolean? = null,
    val sessionId: String? = null,
    val playlistUrl: String? = null,
    val stremioStreamIndex: Int? = null,
    val stremioStreamIndexes: List<Int>? = null,
    val timeshiftWindowSeconds: Int? = null,
)

/** The profile's settings document, read raw so writes keep every field this app doesn't model. */
private suspend fun ApiClient.userSettingsObject(fresh: Boolean = false): JsonObject =
    json.parseToJsonElement(sendRaw("GET", "$profilePath/settings", fresh = fresh)) as? JsonObject ?: JsonObject(emptyMap())

/** The profile's `liveTV` favorites and hidden channels, from user settings. */
suspend fun ApiClient.liveChannelLists(): Pair<List<String>, List<String>> {
    val live = userSettingsObject()["liveTV"] as? JsonObject
    fun ids(key: String) = (live?.get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
    return ids("favoriteChannels") to ids("hiddenChannels")
}

/**
 * Writes favorites / hidden channels. The settings PUT replaces the whole document, so it is
 * re-read and only these keys change (as the Expo app does).
 */
suspend fun ApiClient.saveLiveChannelLists(favorites: List<String>, hidden: List<String>) {
    val settings = userSettingsObject(fresh = true)
    val live = (settings["liveTV"] as? JsonObject ?: JsonObject(emptyMap())).toMutableMap()
    live["favoriteChannels"] = buildJsonArray { favorites.forEach { add(JsonPrimitive(it)) } }
    live["hiddenChannels"] = buildJsonArray { hidden.forEach { add(JsonPrimitive(it)) } }
    sendRaw("PUT", "$profilePath/settings", body = JsonObject(settings + ("liveTV" to JsonObject(live))))
}

/**
 * One page of channels. The server filters by source, category and search, and keeps
 * favorites (`favoriteIds`) first and through every filter.
 */
suspend fun ApiClient.liveChannels(
    favoriteIds: List<String>,
    favoritesOnly: Boolean,
    offset: Int,
    limit: Int,
    sourceId: String? = null,
    categories: List<String> = emptyList(),
    search: String = "",
): LiveChannelsPage {
    val body = buildJsonObject {
        put("profileId", profileId)
        put("offset", offset)
        put("limit", limit)
        put("favoritesOnly", favoritesOnly)
        putJsonArray("favoriteIds") { favoriteIds.forEach { add(JsonPrimitive(it)) } }
        sourceId?.let { put("sourceId", it) }
        if (categories.isNotEmpty()) putJsonArray("categories") { categories.forEach { add(JsonPrimitive(it)) } }
        if (search.isNotEmpty()) put("filter", search)
    }
    return send("POST", "/api/live/channels", body = body, timeoutMs = 60_000)
}

suspend fun ApiClient.epgStatus(): EpgStatus = send("GET", "/api/live/epg/status", mapOf("profileId" to profileId))

suspend fun ApiClient.epgEnabled(): Boolean = runCatching { epgStatus().enabled }.getOrDefault(false)

/** Has the server re-download its guide in the background; false when it couldn't start. */
suspend fun ApiClient.startEpgRefresh(): Boolean = runCatching { sendRaw("POST", "/api/live/epg/refresh") }.isSuccess

/** Now / next for up to 50 EPG keys. */
suspend fun ApiClient.epgNow(keys: List<String>): List<EpgNowPlaying> = send(
    "POST", "/api/live/epg/now", mapOf("profileId" to profileId),
    body = buildJsonObject { putJsonArray("channels") { keys.forEach { add(JsonPrimitive(it)) } } },
)

/** Programmes overlapping `[now + startOffset, + hours]` for each key (every key answers, null when it has none). */
suspend fun ApiClient.epgSchedule(keys: List<String>, startOffsetMinutes: Int, hours: Int): Map<String, List<EpgProgram>> {
    val raw = json.parseToJsonElement(
        sendRaw(
            "GET", "/api/live/epg/schedule/batch",
            mapOf("channels" to keys.joinToString(","), "hours" to hours.toString(), "startOffset" to startOffsetMinutes.toString(),
                  "profileId" to profileId),
        ),
    ) as? JsonObject ?: return emptyMap()
    return raw.mapValues { (_, v: JsonElement) ->
        if (v is JsonNull) emptyList() else runCatching { json.decodeFromJsonElement<List<EpgProgram>>(v) }
            .onFailure { com.strmr.tv.app.AppLog.w("Live", "schedule decode: ${it.message}") }.getOrDefault(emptyList())
    }
}

@Serializable
private data class StremioStreams(val streams: List<LiveStremioStream>? = null)

/** The streams a Stremio channel's addon lists for it, for Choose Source. */
suspend fun ApiClient.liveStremioStreams(channel: LiveChannel): List<LiveStremioStream> =
    send<StremioStreams>("GET", "/api/live/stremio/streams", mapOf("url" to channel.url, "profileId" to profileId),
                         timeoutMs = 60_000).streams.orEmpty()

/** Clears the server's channel cache. */
suspend fun ApiClient.clearLiveCache() {
    runCatching { sendRaw("POST", "/api/live/cache/clear") }
}

/**
 * Opens a channel on the server and returns the URL to play: a direct stream, or an HLS
 * session (kept alive with [keepLiveSessionAlive]). `token=` / `profileUnlock=` ride in the
 * query as on every header-less media URL. [forceHls]: an HLS session even when the source is
 * configured direct (multiscreen tiles, which each own and stop their session). [timeshift]: an
 * HLS session that keeps the server's timeshift window (`timeshift=1`), so the channel can be
 * paused and rewound; with timeshift off on the server it tunes as usual. [target] `cast` asks
 * for a session a Chromecast or DLNA TV can read (H.264 / AAC, segments kept for a late join).
 */
suspend fun ApiClient.startLive(
    channel: LiveChannel, programTitle: String?, forceHls: Boolean = false, timeshift: Boolean = false,
    target: String = "native",
): LiveStream {
    val q = buildMap {
        if (forceHls) put("format", "hls")
        if (timeshift) put("timeshift", "1")
        put("url", channel.url)
        put("target", target)
        put("profileId", profileId)
        put("mediaType", "channel")
        put("title", programTitle ?: channel.name)
        put("channelId", channel.playbackId ?: channel.id)
        put("channelName", channel.name)
        put("liveSourceUrl", channel.url)
        profileName?.takeIf { it.isNotEmpty() }?.let { put("profileName", it) }
        channel.sourceId?.let { put("sourceId", it); put("liveSourceId", it) }
        channel.tvgId?.let { put("itemId", it) }
        channel.tvgName?.let { put("tvgName", it) }
        channel.group?.let { put("category", it) }
        channel.logo?.let { put("liveChannelLogo", it) }
        channel.stremioStreamIndex?.takeIf { it >= 0 }?.let { put("stremioStreamIndex", it.toString()) }
    }
    val start = send<LiveStart>("GET", "/api/live/hls/start", q, timeoutMs = 60_000)
    val direct = start.isDirect == true
    val path = (if (direct) start.streamUrl else start.playlistUrl)?.ifEmpty { null }
        ?: throw ApiError.NotReady("The server did not return a stream for this channel")
    return LiveStream(mediaUrl(path), if (direct) null else start.sessionId, start.stremioStreamIndex, start.stremioStreamIndexes,
                      timeshiftWindowSeconds = if (direct) 0 else start.timeshiftWindowSeconds ?: 0)
}

@Serializable
private data class KeepAlive(val growing: Boolean = false)

/**
 * Keeps a server HLS session open. With the position (a recording's growing session),
 * returns whether the server still reports the source as growing; null when it couldn't say.
 */
suspend fun ApiClient.keepLiveSessionAlive(
    sessionId: String, positionSeconds: Double? = null, paused: Boolean? = null, buffering: Boolean? = null,
): Boolean? = runCatching {
    val q = buildMap {
        positionSeconds?.let { put("time", "%.3f".format(java.util.Locale.US, it)) }
        paused?.let { put("paused", it.toString()) }
        buffering?.let { put("buffering", it.toString()) }
    }
    val text = sendRaw("POST", "/api/video/hls/${segment(sessionId)}/keepalive", q, promptOnLock = false, timeoutMs = 10_000)
    runCatching { json.decodeFromString<KeepAlive>(text).growing }.getOrNull()
}.getOrNull()

suspend fun ApiClient.stopLiveSession(sessionId: String) {
    runCatching { stopLiveSessionStrict(sessionId) }
}

/** Like [stopLiveSession], but throws when the server didn't confirm, so the caller can retry. */
suspend fun ApiClient.stopLiveSessionStrict(sessionId: String) {
    sendRaw("POST", "/api/video/hls/${segment(sessionId)}/stop", promptOnLock = false, timeoutMs = 10_000)
}

/** `GET /api/live/usage`: the provider's open streams against its connection limit. */
@Serializable
data class LiveUsage(
    val currentStreams: Int = 0,
    val maxStreams: Int = 0,
    val availableStreams: Int = 0,
    val atLimit: Boolean = false,
) {
    /** Room for one more stream; a limit of 0 or less is unlimited (as Expo's `hasCapacity`). */
    val hasCapacity: Boolean
        get() = !atLimit && (maxStreams <= 0 || (availableStreams > 0 && currentStreams < maxStreams))
}

/** The stream usage for `sourceId`'s provider (every source when null, empty or "all"). */
suspend fun ApiClient.liveUsage(sourceId: String?): LiveUsage = send(
    "GET", "/api/live/usage",
    buildMap {
        put("profileId", profileId)
        sourceId?.trim()?.takeIf { it.isNotEmpty() && it != "all" }?.let { put("sourceId", it) }
    },
    promptOnLock = false, timeoutMs = 10_000,
)

/** A server-relative media path (`/live/stream?…`, `/video/hls/…`) under `/api`, with token and unlock added. */
internal fun ApiClient.mediaUrl(apiPath: String): String {
    val path = apiPath.substringBefore('?')
    val existing = apiPath.substringAfter('?', "").ifEmpty { null }
    val extra = listOfNotNull(
        token?.let { "token=${segment(it)}" },
        unlocks.token(profileId)?.let { "profileUnlock=${segment(it)}" },
    )
    return url("/api$path", encodedQuery = (listOfNotNull(existing) + extra).joinToString("&")).toString()
}
