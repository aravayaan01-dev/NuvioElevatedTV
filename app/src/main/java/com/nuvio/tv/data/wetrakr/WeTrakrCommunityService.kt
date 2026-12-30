package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.domain.model.CommentSource
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.TraktCommentReview
import com.nuvio.tv.domain.model.Video
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

private val WETRAKR_INLINE_SPOILER_REGEX = Regex(
    "\\[spoiler\\].*?\\[/spoiler\\]",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)
private val WETRAKR_INLINE_SPOILER_TAG_REGEX = Regex("\\[/?spoiler\\]", RegexOption.IGNORE_CASE)
private val WETRAKR_HTML_TAG_REGEX = Regex("<[^>]+>")
private val WETRAKR_BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val WETRAKR_P_CLOSE_REGEX = Regex("</p\\s*>", RegexOption.IGNORE_CASE)
private val WETRAKR_WHITESPACE_REGEX = Regex("\\n{3,}")

@Singleton
class WeTrakrCommunityService @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val api: WeTrakrApiClient,
    private val auth: WeTrakrAuthStore
) {
    private class CachedComments(val items: List<TraktCommentReview>, val atMs: Long)
    private class CachedRating(val value: Double?, val atMs: Long)

    private val diskLock = Any()
    @Volatile private var diskLoaded = false
    private val prefs by lazy {
        appContext.getSharedPreferences("wetrakr_community_cache", android.content.Context.MODE_PRIVATE)
    }

    private val lookupMutex = Mutex()
    private val inFlightMediaLookups = mutableMapOf<String, CompletableDeferred<Long?>>()
    private val mediaIds = WeTrakrLruCache<String, Long>(CACHE_SIZE)
    private val episodeIds = WeTrakrLruCache<String, Long>(CACHE_SIZE)
    private val commentsCache = WeTrakrLruCache<String, CachedComments>(CACHE_SIZE)
    private val ratingsCache = WeTrakrLruCache<String, CachedRating>(CACHE_SIZE)

    private fun ensureDiskCacheLoaded() {
        if (diskLoaded) return
        synchronized(diskLock) {
            if (diskLoaded) return
            val now = System.currentTimeMillis()
            runCatching {
                prefs.all.forEach { (key, value) ->
                    when {
                        key.startsWith("mid|") && value is Long -> {
                            mediaIds[key.removePrefix("mid|")] = value
                        }
                        key.startsWith("rat|") && value is String -> {
                            val sep = value.lastIndexOf('|')
                            if (sep > 0) {
                                val atMs = value.substring(sep + 1).toLongOrNull() ?: 0L
                                if (now - atMs <= RATINGS_CACHE_MS) {
                                    val rawScore = value.substring(0, sep)
                                    val score = if (rawScore == "null") null else rawScore.toDoubleOrNull()
                                    ratingsCache[key.removePrefix("rat|")] = CachedRating(score, atMs)
                                }
                            }
                        }
                    }
                }
            }
            diskLoaded = true
        }
    }

    fun getCachedCommunityRating(
        meta: Meta,
        fallbackItemId: String? = null
    ): Double? {
        if (!isConfigured()) return null
        ensureDiskCacheLoaded()
        val isShow = meta.type != ContentType.MOVIE && meta.apiType.lowercase() !in setOf("movie", "film")
        val external = listOfNotNull(meta.imdbId, meta.id, fallbackItemId)
            .map(::parseTrackingExternalIds)
            .map { it.toWeTrakrIds() }
            .fold(WeTrakrIds()) { acc, next -> acc.merged(next) }
        val lookup = external.imdb?.let { "imdb" to it }
            ?: external.tmdb?.let { "tmdb" to it.toString() }
            ?: external.tvdb?.let { "tvdb" to it.toString() }
            ?: return null
        val type = if (isShow) "show" else "movie"
        val mediaId = mediaIds["$type|${lookup.first}|${lookup.second}"] ?: return null
        val section = if (isShow) "shows" else "movies"
        val cached = ratingsCache["rating|$section|$mediaId"] ?: return null
        return if (System.currentTimeMillis() - cached.atMs <= RATINGS_CACHE_MS) cached.value else null
    }

    fun isConfigured(): Boolean = BuildConfig.WETRAKR_CLIENT_ID.isNotBlank()

    suspend fun getComments(
        meta: Meta,
        fallbackItemId: String? = null,
        targetEpisode: Video? = null,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): List<TraktCommentReview> = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext emptyList()
        val scope = auth.scope()
        if (!api.hasQuotaToSpare(scope)) return@withContext emptyList()

        val isShow = meta.type != ContentType.MOVIE && meta.apiType.lowercase() !in setOf("movie", "film")
        val mediaId = resolveMediaId(meta, fallbackItemId, isShow, scope) ?: return@withContext emptyList()

        val (path, cacheKey) = if (isShow && targetEpisode != null && targetEpisode.season != null && targetEpisode.episode != null) {
            val epId = resolveEpisodeId(mediaId, targetEpisode.season, targetEpisode.episode, scope)
                ?: return@withContext emptyList()
            "/episodes/$epId/comments" to "ep|$epId|$page"
        } else {
            val section = if (isShow) "shows" else "movies"
            "/$section/$mediaId/comments" to "$section|$mediaId|$page"
        }

        if (!forceRefresh) {
            commentsCache[cacheKey]?.takeIf { System.currentTimeMillis() - it.atMs <= COMMENTS_CACHE_MS }?.let {
                return@withContext it.items
            }
        }

        val response = runCatching {
            api.getOptionalAuth(
                path = path,
                query = mapOf("page" to page.toString(), "limit" to COMMENTS_LIMIT.toString(), "sort" to "top"),
                scope = scope,
                acceptedStatuses = setOf(403, 404)
            )
        }.getOrNull() ?: return@withContext emptyList()

        if (response.status != 200) return@withContext emptyList()

        val parsed = runCatching { decodeComments(response.body) }.getOrDefault(emptyList())
        val balanced = prioritizeOriginalWeTrakr(parsed)
        commentsCache[cacheKey] = CachedComments(balanced, System.currentTimeMillis())
        balanced
    }

    private fun prioritizeOriginalWeTrakr(items: List<TraktCommentReview>): List<TraktCommentReview> {
        if (items.size <= 1) return items
        val native = items.filter { it.sourceOrigin.equals("wetrakr", ignoreCase = true) }
        val imported = items.filterNot { it.sourceOrigin.equals("wetrakr", ignoreCase = true) }
        if (native.isEmpty() || imported.isEmpty()) return items
        val out = ArrayList<TraktCommentReview>(items.size)
        var ni = 0
        var ii = 0
        while (ni < native.size || ii < imported.size) {
            if (ni < native.size) out.add(native[ni++])
            if (ii < imported.size) out.add(imported[ii++])
        }
        return out
    }

    suspend fun getCommunityRating(
        meta: Meta,
        fallbackItemId: String? = null
    ): Double? = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext null
        ensureDiskCacheLoaded()
        val scope = auth.scope()
        if (!api.hasQuotaToSpare(scope)) return@withContext null

        val isShow = meta.type != ContentType.MOVIE && meta.apiType.lowercase() !in setOf("movie", "film")
        val mediaId = resolveMediaId(meta, fallbackItemId, isShow, scope) ?: return@withContext null
        val section = if (isShow) "shows" else "movies"
        val cacheKey = "rating|$section|$mediaId"

        ratingsCache[cacheKey]?.takeIf { System.currentTimeMillis() - it.atMs <= RATINGS_CACHE_MS }?.let {
            return@withContext it.value
        }

        val response = runCatching {
            api.getOptionalAuth(
                path = "/$section/$mediaId/ratings",
                scope = scope,
                acceptedStatuses = setOf(403, 404)
            )
        }.getOrNull() ?: return@withContext null

        if (response.status != 200) return@withContext null

        val rating = runCatching {
            val root = weTrakrJson(response.body).obj()
            val wetrakrObj = root?.obj("wetrakr")
            val score = wetrakrObj?.double("rating")
            val votes = wetrakrObj?.long("votes") ?: 1L
            if (score != null && score > 0.0 && votes > 0L) score else null
        }.getOrNull()

        val now = System.currentTimeMillis()
        ratingsCache[cacheKey] = CachedRating(rating, now)
        runCatching { prefs.edit().putString("rat|$cacheKey", "${rating ?: "null"}|$now").apply() }
        rating
    }

    private suspend fun resolveMediaId(
        meta: Meta,
        fallbackItemId: String?,
        isShow: Boolean,
        scope: WeTrakrAuthScope
    ): Long? {
        val external = listOfNotNull(meta.imdbId, meta.id, fallbackItemId)
            .map(::parseTrackingExternalIds)
            .map { it.toWeTrakrIds() }
            .fold(WeTrakrIds()) { acc, next -> acc.merged(next) }
        val lookup = external.imdb?.let { "imdb" to it }
            ?: external.tmdb?.let { "tmdb" to it.toString() }
            ?: external.tvdb?.let { "tvdb" to it.toString() }
            ?: return null
        val type = if (isShow) "show" else "movie"
        val key = "$type|${lookup.first}|${lookup.second}"
        ensureDiskCacheLoaded()
        mediaIds[key]?.let { return it }

        val (deferred, isOwner) = lookupMutex.withLock {
            val current = inFlightMediaLookups[key]
            if (current != null) current to false
            else CompletableDeferred<Long?>().also { inFlightMediaLookups[key] = it } to true
        }
        if (!isOwner) return deferred.await()

        try {
            mediaIds[key]?.let {
                deferred.complete(it)
                return it
            }
            val response = runCatching {
                api.getOptionalAuth(
                    path = "/media/external/${lookup.first}/${lookup.second}",
                    query = mapOf("type" to type),
                    scope = scope,
                    acceptedStatuses = setOf(404, 409)
                )
            }.getOrNull()
            val id = if (response != null && response.status == 200) {
                runCatching { weTrakrJson(response.body).obj()?.long("id")?.takeIf { it > 0L } }.getOrNull()
            } else {
                null
            }
            if (id != null) {
                mediaIds[key] = id
                runCatching { prefs.edit().putLong("mid|$key", id).apply() }
            }
            deferred.complete(id)
            return id
        } catch (t: Throwable) {
            deferred.complete(null)
            throw t
        } finally {
            lookupMutex.withLock {
                if (inFlightMediaLookups[key] === deferred) {
                    inFlightMediaLookups.remove(key)
                }
            }
        }
    }

    private suspend fun resolveEpisodeId(
        showId: Long,
        season: Int,
        episode: Int,
        scope: WeTrakrAuthScope
    ): Long? {
        val key = "$showId|$season|$episode"
        episodeIds[key]?.let { return it }
        val response = runCatching {
            api.getOptionalAuth(
                path = "/shows/$showId/seasons/$season/episodes/$episode",
                scope = scope,
                acceptedStatuses = setOf(404)
            )
        }.getOrNull() ?: return null
        if (response.status != 200) return null
        val id = runCatching { weTrakrJson(response.body).obj()?.long("id")?.takeIf { it > 0L } }.getOrNull()
        if (id != null) episodeIds[key] = id
        return id
    }

    private fun decodeComments(body: String): List<TraktCommentReview> {
        val root = weTrakrJson(body)
        val array = (root as? JsonArray) ?: root.obj()?.get("data") as? JsonArray ?: return emptyList()
        return array.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            if (obj.flag("hidden") == true) return@mapNotNull null
            val rawId = obj.long("id")?.takeIf { it > 0L } ?: return@mapNotNull null
            val rawText = obj.text("text", "comment") ?: return@mapNotNull null
            val hasInlineSpoilers = WETRAKR_INLINE_SPOILER_REGEX.containsMatchIn(rawText)
            val cleanedText = cleanWeTrakrCommentText(rawText)
            if (cleanedText.isBlank()) return@mapNotNull null

            val userObj = obj.obj("user")
            val infoObj = userObj?.obj("info")
            val username = infoObj?.text("username") ?: userObj?.text("username")
            val displayName = infoObj?.text("display_name") ?: userObj?.text("display_name") ?: username ?: "WeTrakr User"
            val likes = obj.int("likes") ?: obj.obj("interactions")?.obj("counter")?.int("likes") ?: 0
            val rating = obj.int("rating")?.takeIf { it in 1..10 }
            val origin = obj.text("source")?.lowercase() ?: "wetrakr"

            TraktCommentReview(
                id = WETRAKR_COMMENT_ID_OFFSET + rawId,
                authorDisplayName = displayName,
                authorUsername = username,
                comment = cleanedText,
                spoiler = obj.flag("spoiler") == true,
                containsInlineSpoilers = hasInlineSpoilers,
                review = obj.flag("is_long") == true,
                likes = likes.coerceAtLeast(0),
                rating = rating,
                createdAt = obj.text("comment_added_at", "created_at"),
                updatedAt = obj.text("comment_updated_at", "updated_at"),
                source = CommentSource.WETRAKR,
                sourceOrigin = origin,
                sourceUrl = "https://wetrakr.com/comments/$rawId"
            )
        }
    }

    private fun cleanWeTrakrCommentText(raw: String): String {
        val withoutSpoilers = raw.replace(WETRAKR_INLINE_SPOILER_TAG_REGEX, "")
        val withLineBreaks = withoutSpoilers
            .replace(WETRAKR_BR_REGEX, "\n")
            .replace(WETRAKR_P_CLOSE_REGEX, "\n\n")
            .replace(WETRAKR_HTML_TAG_REGEX, "")
        val decoded = withLineBreaks
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
        return decoded.replace(WETRAKR_WHITESPACE_REGEX, "\n\n").trim()
    }

    private companion object {
        const val COMMENTS_LIMIT = 100
        const val COMMENTS_CACHE_MS = 10L * 60_000L
        const val RATINGS_CACHE_MS = 6L * 60L * 60_000L
        const val CACHE_SIZE = 500
        const val WETRAKR_COMMENT_ID_OFFSET = 8_000_000_000_000L
    }
}

internal fun weTrakrSourceDisplayName(origin: String?): String = when (origin?.lowercase()) {
    "letterboxd" -> "Letterboxd"
    "tvtime", "tv_time" -> "TV Time"
    "trakt" -> "Trakt"
    "tmdb" -> "TMDB"
    "imdb" -> "IMDb"
    "serializd" -> "Serializd"
    "simkl" -> "SIMKL"
    "senscritique" -> "SensCritique"
    "wetrakr", null, "" -> "WeTrakr"
    else -> origin.replaceFirstChar { it.uppercase() }
}
