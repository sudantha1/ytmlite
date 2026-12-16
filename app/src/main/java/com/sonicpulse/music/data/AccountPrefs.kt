package com.sonicpulse.music.data

import android.content.Context
import android.content.SharedPreferences
import com.metrolist.innertubex.utils.parseCookieString

object AccountPrefs {

    private const val PREF_NAME = "sonicpulse_auth"
    private const val KEY_COOKIE = "ytm_cookie"
    private const val KEY_VISITOR_DATA = "ytm_visitor_data"
    private const val KEY_DATA_SYNC_ID = "ytm_data_sync_id"
    private const val KEY_DELEGATED_SESSION_ID = "ytm_delegated_session_id"
    private const val KEY_DELEGATED_DATA_SYNC_ID = "ytm_delegated_data_sync_id"
    private const val KEY_AUTH_USER = "ytm_auth_user"
    private const val KEY_ACCOUNT_NAME = "ytm_account_name"
    private const val KEY_ACCOUNT_EMAIL = "ytm_account_email"
    private const val KEY_ACCOUNT_HANDLE = "ytm_account_handle"
    private const val KEY_ACCOUNT_AVATAR = "ytm_account_avatar"

    private const val KEY_PLAYER_CONFIG_JSON = "faraday_player_config_json"
    private const val KEY_PLAYER_CONFIG_AT = "faraday_player_config_at"
    private const val KEY_PLAYER_CONFIG_URL = "faraday_player_config_url"
    private const val KEY_PLAYER_CONFIG_ETAG = "faraday_player_config_etag"
    private const val KEY_CLIENT_HEALTH_JSON = "playback_client_health_json"

    private val SUPPORTED_AUTH_COOKIES = listOf("SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID")

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    prefs = context.applicationContext.getSharedPreferences(
                        PREF_NAME,
                        Context.MODE_PRIVATE
                    )
                }
            }
        }
    }

    var cookie: String
        get() = prefs?.getString(KEY_COOKIE, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_COOKIE, value)?.apply() }

    var visitorData: String
        get() = prefs?.getString(KEY_VISITOR_DATA, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_VISITOR_DATA, value)?.apply() }

    var dataSyncId: String
        get() = prefs?.getString(KEY_DATA_SYNC_ID, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_DATA_SYNC_ID, value)?.apply() }

    var delegatedSessionId: String
        get() = prefs?.getString(KEY_DELEGATED_SESSION_ID, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_DELEGATED_SESSION_ID, value)?.apply() }

    var delegatedSessionDataSyncId: String
        get() = prefs?.getString(KEY_DELEGATED_DATA_SYNC_ID, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_DELEGATED_DATA_SYNC_ID, value)?.apply() }

    var authUser: String
        get() = prefs?.getString(KEY_AUTH_USER, "0").orEmpty().ifBlank { "0" }
        set(value) { prefs?.edit()?.putString(KEY_AUTH_USER, sanitizeAuthUser(value))?.apply() }

    var accountName: String
        get() = prefs?.getString(KEY_ACCOUNT_NAME, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_ACCOUNT_NAME, value)?.apply() }

    var accountEmail: String
        get() = prefs?.getString(KEY_ACCOUNT_EMAIL, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_ACCOUNT_EMAIL, value)?.apply() }

    var accountHandle: String
        get() = prefs?.getString(KEY_ACCOUNT_HANDLE, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_ACCOUNT_HANDLE, value)?.apply() }

    var accountAvatarUrl: String
        get() = prefs?.getString(KEY_ACCOUNT_AVATAR, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_ACCOUNT_AVATAR, value)?.apply() }

    var playerConfigRemoteJson: String
        get() = prefs?.getString(KEY_PLAYER_CONFIG_JSON, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_PLAYER_CONFIG_JSON, value)?.apply() }

    var playerConfigRemoteFetchedAt: Long
        get() = prefs?.getLong(KEY_PLAYER_CONFIG_AT, 0L) ?: 0L
        set(value) { prefs?.edit()?.putLong(KEY_PLAYER_CONFIG_AT, value)?.apply() }

    var playerConfigRemoteSourceUrl: String
        get() = prefs?.getString(KEY_PLAYER_CONFIG_URL, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_PLAYER_CONFIG_URL, value)?.apply() }

    var playerConfigRemoteEtag: String
        get() = prefs?.getString(KEY_PLAYER_CONFIG_ETAG, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_PLAYER_CONFIG_ETAG, value)?.apply() }

    var playbackClientHealthJson: String
        get() = prefs?.getString(KEY_CLIENT_HEALTH_JSON, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_CLIENT_HEALTH_JSON, value)?.apply() }

    fun isLoggedIn(): Boolean = hasSupportedYouTubeAuthCookie(cookie)

    fun saveSession(
        cookie: String,
        visitorData: String,
        dataSyncId: String,
        authUser: String,
        delegatedSessionId: String?,
        accountName: String,
        accountEmail: String,
        accountHandle: String,
        accountAvatarUrl: String
    ) {
        prefs?.edit()?.apply {
            putString(KEY_COOKIE, cookie)
            putString(KEY_VISITOR_DATA, visitorData)
            putString(KEY_DATA_SYNC_ID, dataSyncId)
            putString(KEY_AUTH_USER, sanitizeAuthUser(authUser))
            if (delegatedSessionId != null && sanitizeDataSyncId(dataSyncId).isNotBlank()) {
                putString(KEY_DELEGATED_SESSION_ID, delegatedSessionId)
                putString(KEY_DELEGATED_DATA_SYNC_ID, dataSyncId)
            } else {
                remove(KEY_DELEGATED_SESSION_ID)
                remove(KEY_DELEGATED_DATA_SYNC_ID)
            }
            putString(KEY_ACCOUNT_NAME, accountName)
            putString(KEY_ACCOUNT_EMAIL, accountEmail)
            putString(KEY_ACCOUNT_HANDLE, accountHandle)
            putString(KEY_ACCOUNT_AVATAR, accountAvatarUrl)
        }?.apply()
    }

    fun clearAccount() {
        prefs?.edit()
            ?.remove(KEY_COOKIE)
            ?.remove(KEY_DATA_SYNC_ID)
            ?.remove(KEY_DELEGATED_SESSION_ID)
            ?.remove(KEY_DELEGATED_DATA_SYNC_ID)
            ?.remove(KEY_AUTH_USER)
            ?.remove(KEY_ACCOUNT_NAME)
            ?.remove(KEY_ACCOUNT_EMAIL)
            ?.remove(KEY_ACCOUNT_HANDLE)
            ?.remove(KEY_ACCOUNT_AVATAR)
            ?.apply()
    }

    fun hasSupportedYouTubeAuthCookie(cookieHeader: String): Boolean {
        if (cookieHeader.isBlank()) return false
        val parsed = parseCookieString(cookieHeader)
        return SUPPORTED_AUTH_COOKIES.any { name -> !parsed[name].isNullOrEmpty() }
    }

    fun sanitizeDataSyncId(raw: String): String =
        raw.trim().substringBefore("||").ifBlank {
            raw.trim().substringAfter("||", "").trim()
        }

    fun sanitizeVisitorData(raw: String): String =
        raw.filterNot(Char::isWhitespace).removePrefix("=")

    fun sanitizeAuthUser(raw: String): String =
        raw.filter { it.isDigit() }.ifBlank { "0" }

    fun delegatedSessionIdFromDataSyncId(rawDataSyncId: String): String? {
        val raw = rawDataSyncId.trim()
        if ("||" !in raw) return null
        val page = raw.substringBefore("||").trim()
        return page.takeIf { it.isNotEmpty() && raw.substringAfter("||").isNotBlank() }
    }
}
