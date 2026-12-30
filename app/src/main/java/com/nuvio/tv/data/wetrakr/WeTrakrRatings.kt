package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingMediaKind
import com.nuvio.tv.core.tracking.TrackingMediaReference
import com.nuvio.tv.core.tracking.TrackingMutationResult
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingRatingProvider
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WeTrakrRatings @Inject constructor(
    private val api: WeTrakrApiClient,
    private val auth: WeTrakrAuthStore,
    private val sync: WeTrakrSyncRepository
) : TrackingRatingProvider {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ratingsMap = MutableStateFlow<Map<String, Double>>(emptyMap())
    private var loadedScope: WeTrakrAuthScope? = null

    override val providerId: TrackingProviderId = TrackingProviderId.WETRAKR
    override val changes: Flow<Any?> = ratingsMap

    override fun supports(media: TrackingMediaReference): Boolean =
        media.ids.toWeTrakrIds().let { !it.isEmpty }

    override fun rating(media: TrackingMediaReference): Double? {
        val current = auth.scope()
        if (auth.state.value.isAuthenticated && loadedScope != current) {
            refreshAsync(current)
        }
        val map = ratingsMap.value
        val ids = media.ids.toWeTrakrIds()
        val type = when {
            media.episode != null -> "episode"
            media.kind == TrackingMediaKind.MOVIE -> "movie"
            else -> "show"
        }
        val suffix = if (media.episode != null) {
            ":${media.episode.season ?: -1}:${media.episode.number}"
        } else {
            ""
        }
        for (alias in ids.aliases()) {
            map["$type|${alias.lowercase()}$suffix"]?.let { return it }
        }
        return null
    }

    override suspend fun rate(
        profileId: Int,
        media: TrackingMediaReference,
        rating: Int?
    ): TrackingMutationResult {
        val authScope = auth.scope()
        if (authScope.profileId != profileId || !auth.state.value.isAuthenticated) {
            return TrackingMutationResult(attemptedCount = 1, notFoundCount = 1)
        }
        val ids = media.ids.toWeTrakrIds()
        if (ids.isEmpty) return TrackingMutationResult(attemptedCount = 1, notFoundCount = 1)
        val isMovie = media.episode == null && media.kind == TrackingMediaKind.MOVIE
        val payload = buildRatingPayload(ids, isMovie, media.episode?.season, media.episode?.number, rating)
        val path = if (rating == null) "/sync/ratings/remove" else "/sync/ratings"
        return try {
            val response = api.post(path, payload.toString(), scope = authScope, acceptedStatuses = setOf(404))
            val failed = response.status == 404 || hasNotFound(response.body)
            if (!failed) {
                val type = when {
                    media.episode != null -> "episode"
                    isMovie -> "movie"
                    else -> "show"
                }
                val suffix = if (media.episode != null) {
                    ":${media.episode.season ?: -1}:${media.episode.number}"
                } else {
                    ""
                }
                ratingsMap.update { current ->
                    val next = current.toMutableMap()
                    for (alias in ids.aliases()) {
                        val key = "$type|${alias.lowercase()}$suffix"
                        if (rating == null) next.remove(key) else next[key] = rating.toDouble()
                    }
                    next
                }
                sync.refresh(TrackingRefreshIntent.INVALIDATED)
            }
            TrackingMutationResult(attemptedCount = 1, notFoundCount = if (failed) 1 else 0)
        } catch (_: Throwable) {
            TrackingMutationResult(attemptedCount = 1, notFoundCount = 1)
        }
    }

    override fun onEnabled() {
        val current = auth.scope()
        if (auth.state.value.isAuthenticated) {
            refreshAsync(current)
        }
    }

    private fun refreshAsync(targetScope: WeTrakrAuthScope) {
        loadedScope = targetScope
        scope.launch {
            try {
                val next = mutableMapOf<String, Double>()
                val targets = listOf(
                    "movies" to "movie",
                    "shows" to "show",
                    "episodes" to "episode"
                )
                for ((endpoint, type) in targets) {
                    val response = api.get(
                        "/sync/ratings/$endpoint",
                        scope = targetScope,
                        acceptedStatuses = setOf(404)
                    )
                    if (response.status !in 200..299) continue
                    val root = weTrakrJson(response.body)
                    val rows = when (root) {
                        is JsonArray -> root
                        is JsonObject -> (root["items"] as? JsonArray) ?: (root["results"] as? JsonArray) ?: JsonArray(emptyList())
                        else -> JsonArray(emptyList())
                    }
                    for (el in rows) {
                        val obj = el as? JsonObject ?: continue
                        if (obj.text("status").equals("removed", ignoreCase = true)) continue
                        val nestedUser = (obj["interactions"] as? JsonObject)?.get("user") as? JsonObject
                        val nestedRating = nestedUser?.get("rating")
                        val score = (obj["rating"] as? JsonPrimitive)?.doubleOrNull
                            ?: (nestedRating as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                            ?: ((nestedRating as? JsonObject)?.get("rating") as? JsonPrimitive)?.doubleOrNull
                            ?: (obj["user_rating"] as? JsonPrimitive)?.doubleOrNull
                            ?: continue
                        val mediaObj = (obj["show"] as? JsonObject) ?: (obj["movie"] as? JsonObject) ?: obj
                        val idsObj = (mediaObj["ids"] as? JsonObject) ?: (obj["ids"] as? JsonObject) ?: continue
                        val wetrakrIds = WeTrakrIds(
                            wetrakr = idsObj.long("wetrakr") ?: idsObj.long("id"),
                            imdb = idsObj.text("imdb"),
                            tmdb = idsObj.long("tmdb"),
                            tvdb = idsObj.long("tvdb")
                        )
                        val epObj = obj["episode"] as? JsonObject
                        val season = epObj?.let { (it["season"] as? JsonPrimitive)?.intOrNull }
                            ?: (obj["season"] as? JsonPrimitive)?.intOrNull
                        val number = epObj?.let { (it["number"] as? JsonPrimitive)?.intOrNull }
                            ?: (obj["number"] as? JsonPrimitive)?.intOrNull
                        val suffix = if (type == "episode") ":${season ?: -1}:${number ?: -1}" else ""
                        for (alias in wetrakrIds.aliases()) {
                            next["$type|${alias.lowercase()}$suffix"] = score
                        }
                    }
                }
                if (auth.scope() == targetScope) {
                    ratingsMap.value = next
                }
            } catch (_: Throwable) {
                loadedScope = null
            }
        }
    }

    private fun buildRatingPayload(
        ids: WeTrakrIds,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        rating: Int?
    ): JsonObject = buildJsonObject {
        val idsObj = buildJsonObject {
            ids.wetrakr?.let { put("wetrakr", it) }
            ids.imdb?.let { put("imdb", it) }
            ids.tmdb?.let { put("tmdb", it) }
            ids.tvdb?.let { put("tvdb", it) }
        }
        val entry = buildJsonObject {
            put("ids", idsObj)
            if (episode != null && season != null) {
                put("seasons", buildJsonArray {
                    add(buildJsonObject {
                        put("number", season)
                        put("episodes", buildJsonArray {
                            add(buildJsonObject {
                                put("number", episode)
                                rating?.let { put("rating", it) }
                            })
                        })
                    })
                })
            } else {
                rating?.let { put("rating", it) }
            }
        }
        put(if (isMovie) "movies" else "shows", buildJsonArray { add(entry) })
    }

    private fun hasNotFound(body: String): Boolean = runCatching {
        val notFound = (weTrakrJson(body) as? JsonObject)?.get("not_found") as? JsonObject ?: return false
        listOf("movies", "shows", "seasons", "episodes").any { key ->
            ((notFound[key] as? JsonArray)?.size ?: 0) > 0
        }
    }.getOrDefault(false)
}
