package com.nuvio.tv.core.tracking

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

object CommentTranslator {
    private val cache = ConcurrentHashMap<String, String>()

    suspend fun translateIfNeeded(
        commentId: Long,
        originalText: String,
        targetLang: String
    ): String? = withContext(Dispatchers.IO) {
        val lang = targetLang.trim().lowercase()
        if (lang.isBlank() || originalText.isBlank()) return@withContext null
        val key = "$commentId|$lang"
        cache[key]?.let { return@withContext if (it == originalText) null else it }

        val translated = runCatching { fetchGoogleTranslate(originalText.take(2500), lang) }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        cache[key] = translated
        if (translated.equals(originalText.trim(), ignoreCase = true)) null else translated
    }

    private fun fetchGoogleTranslate(text: String, targetLang: String): String? {
        val encoded = URLEncoder.encode(text, "UTF-8")
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=$encoded")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 7000
            setRequestProperty("User-Agent", "NuvioElevated/1.0")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val outer = JSONArray(body)
            val segments = outer.optJSONArray(0) ?: return null
            buildString {
                for (i in 0 until segments.length()) {
                    val seg = segments.optJSONArray(i) ?: continue
                    val part = seg.optString(0)
                    if (!part.isNullOrEmpty() && part != "null") append(part)
                }
            }.takeIf { it.isNotBlank() }
        } finally {
            conn.disconnect()
        }
    }
}
