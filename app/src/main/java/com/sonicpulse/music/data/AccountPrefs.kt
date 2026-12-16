package com.sonicpulse.music.data

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest

object AccountPrefs {

    private const val PREF_NAME = "sonicpulse_auth"
    private const val KEY_COOKIE = "ytm_cookie"
    private const val KEY_VISITOR_DATA = "ytm_visitor_data"
    private const val KEY_DATA_SYNC_ID = "ytm_data_sync_id"
    private const val KEY_ACCOUNT_NAME = "ytm_account_name"
    private const val KEY_PO_TOKEN = "ytm_po_token"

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

    var accountName: String
        get() = prefs?.getString(KEY_ACCOUNT_NAME, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_ACCOUNT_NAME, value)?.apply() }

    var poToken: String
        get() = prefs?.getString(KEY_PO_TOKEN, "").orEmpty()
        set(value) { prefs?.edit()?.putString(KEY_PO_TOKEN, value)?.apply() }

    fun isLoggedIn(): Boolean = extractSapisid(cookie) != null

    fun clearAccount() {
        prefs?.edit()
            ?.remove(KEY_COOKIE)
            ?.remove(KEY_DATA_SYNC_ID)
            ?.remove(KEY_ACCOUNT_NAME)
            ?.apply()
    }

    fun buildSapisidHashHeader(origin: String = "https://music.youtube.com"): String? {
        val sapisid = extractSapisid(cookie) ?: return null
        val timestamp = System.currentTimeMillis() / 1000L
        val raw = "$timestamp $sapisid $origin"
        val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${timestamp}_$hex"
    }

    fun extractSapisid(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        val pairs = cookieHeader.split(";").map { it.trim() }
        for (key in listOf("SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID")) {
            val match = pairs.firstOrNull { it.startsWith("$key=") }
            if (match != null) {
                val value = match.substringAfter("=").trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }
}
