package com.nuvio.tv.core.tracking

import android.content.Context
import android.content.SharedPreferences
import com.nuvio.tv.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * User-editable tracking app Client IDs and the read-only public Trakt comments toggle.
 *
 * When a user pastes their own Trakt Client ID here, every device configured with that
 * same Client ID counts as a single connected app slot on Trakt.
 */
object CustomTrackingKeys {
    private const val PREFS_NAME = "nuvio_custom_tracking_keys"
    private const val KEY_PUBLIC_TRAKT_COMMENTS = "public_trakt_comments_enabled"
    private const val KEY_CUSTOM_TRAKT_CLIENT_ID = "custom_trakt_client_id"
    private const val KEY_CUSTOM_SIMKL_CLIENT_ID = "custom_simkl_client_id"
    private const val KEY_INCLUDE_NUVIO_LIBRARY = "include_nuvio_library_with_tracker"
    private const val KEY_TMDB_REVIEWS = "tmdb_reviews_enabled"
    private const val KEY_WETRAKR_COMMENTS = "wetrakr_comments_enabled"
    private const val KEY_COMMENT_TRANSLATION_LANG = "comment_translation_lang"

    val COMMENT_TRANSLATION_LANGUAGES: List<Pair<String, String>> = listOf(
        "" to "None (original language)",
        "en" to "English",
        "hi" to "Hindi",
        "es" to "Spanish",
        "fr" to "French",
        "de" to "German",
        "it" to "Italian",
        "pt" to "Portuguese",
        "ja" to "Japanese",
        "ko" to "Korean",
        "zh" to "Chinese",
        "ar" to "Arabic",
        "ru" to "Russian",
        "tr" to "Turkish"
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    private val _publicTraktCommentsEnabled = MutableStateFlow(true)
    val publicTraktCommentsEnabled: StateFlow<Boolean> = _publicTraktCommentsEnabled.asStateFlow()

    private val _customTraktClientId = MutableStateFlow("")
    val customTraktClientId: StateFlow<String> = _customTraktClientId.asStateFlow()

    private val _customSimklClientId = MutableStateFlow("")
    val customSimklClientId: StateFlow<String> = _customSimklClientId.asStateFlow()

    private val _includeNuvioLibraryWithTracker = MutableStateFlow(false)
    val includeNuvioLibraryWithTracker: StateFlow<Boolean> = _includeNuvioLibraryWithTracker.asStateFlow()

    private val _tmdbReviewsEnabled = MutableStateFlow(true)
    val tmdbReviewsEnabled: StateFlow<Boolean> = _tmdbReviewsEnabled.asStateFlow()

    private val _wetrakrCommentsEnabled = MutableStateFlow(true)
    val wetrakrCommentsEnabled: StateFlow<Boolean> = _wetrakrCommentsEnabled.asStateFlow()

    private val _commentTranslationLang = MutableStateFlow("")
    val commentTranslationLang: StateFlow<String> = _commentTranslationLang.asStateFlow()

    fun init(context: Context? = null) {
        if (context != null && appContext == null) {
            appContext = context.applicationContext
        }
        val ctx = appContext ?: return
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = prefs(ctx)
            _publicTraktCommentsEnabled.value = prefs.getBoolean(KEY_PUBLIC_TRAKT_COMMENTS, true)
            _customTraktClientId.value = prefs.getString(KEY_CUSTOM_TRAKT_CLIENT_ID, "").orEmpty().trim()
            _customSimklClientId.value = prefs.getString(KEY_CUSTOM_SIMKL_CLIENT_ID, "").orEmpty().trim()
            _includeNuvioLibraryWithTracker.value = false
            _tmdbReviewsEnabled.value = prefs.getBoolean(KEY_TMDB_REVIEWS, true)
            _wetrakrCommentsEnabled.value = prefs.getBoolean(KEY_WETRAKR_COMMENTS, true)
            _commentTranslationLang.value = prefs.getString(KEY_COMMENT_TRANSLATION_LANG, "").orEmpty().trim()
            initialized = true
        }
    }

    fun effectiveTraktClientId(context: Context? = null): String {
        init(context)
        return _customTraktClientId.value.ifBlank { BuildConfig.TRAKT_CLIENT_ID.trim() }
    }

    fun effectiveSimklClientId(context: Context? = null): String {
        init(context)
        return _customSimklClientId.value.ifBlank { BuildConfig.SIMKL_CLIENT_ID.trim() }
    }

    fun setPublicTraktCommentsEnabled(context: Context, enabled: Boolean) {
        init(context)
        prefs(context).edit().putBoolean(KEY_PUBLIC_TRAKT_COMMENTS, enabled).apply()
        _publicTraktCommentsEnabled.value = enabled
    }

    fun setCustomTraktClientId(context: Context, clientId: String) {
        init(context)
        val trimmed = clientId.trim()
        prefs(context).edit().putString(KEY_CUSTOM_TRAKT_CLIENT_ID, trimmed).apply()
        _customTraktClientId.value = trimmed
    }

    fun setCustomSimklClientId(context: Context, clientId: String) {
        init(context)
        val trimmed = clientId.trim()
        prefs(context).edit().putString(KEY_CUSTOM_SIMKL_CLIENT_ID, trimmed).apply()
        _customSimklClientId.value = trimmed
    }

    fun setIncludeNuvioLibraryWithTracker(context: Context, enabled: Boolean) {
        init(context)
        prefs(context).edit().putBoolean(KEY_INCLUDE_NUVIO_LIBRARY, enabled).apply()
        _includeNuvioLibraryWithTracker.value = enabled
    }

    fun setTmdbReviewsEnabled(context: Context, enabled: Boolean) {
        init(context)
        prefs(context).edit().putBoolean(KEY_TMDB_REVIEWS, enabled).apply()
        _tmdbReviewsEnabled.value = enabled
    }

    fun setWetrakrCommentsEnabled(context: Context, enabled: Boolean) {
        init(context)
        prefs(context).edit().putBoolean(KEY_WETRAKR_COMMENTS, enabled).apply()
        _wetrakrCommentsEnabled.value = enabled
    }

    fun setCommentTranslationLang(context: Context, langCode: String) {
        init(context)
        val trimmed = langCode.trim().lowercase()
        prefs(context).edit().putString(KEY_COMMENT_TRANSLATION_LANG, trimmed).apply()
        _commentTranslationLang.value = trimmed
    }

    fun commentTranslationLabel(code: String): String =
        COMMENT_TRANSLATION_LANGUAGES.firstOrNull { it.first == code }?.second ?: "None (original language)"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
