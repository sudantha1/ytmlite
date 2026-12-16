package com.sonicpulse.music.data

import android.util.Log
import android.webkit.CookieManager
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.bodyAsTextLimited
import com.metrolist.innertubex.models.AccountInfo
import com.metrolist.innertubex.models.YouTubeClient
import com.metrolist.innertubex.models.response.AccountsListResponse
import com.metrolist.innertubex.utils.sanitizeCookieString
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

object AuthManager {

    private const val TAG = "AuthManager"
    private const val SMALL_RESPONSE_LIMIT = 2 * 1024 * 1024

    val isLoggedIn: Boolean
        get() = AccountPrefs.isLoggedIn()

    fun syncPersistedSessionToInnerTube() {
        val cookie = AccountPrefs.cookie
        val visitorData = AccountPrefs.visitorData.takeIf { it.isNotBlank() }
        val dataSyncId = AccountPrefs.dataSyncId.takeIf { it.isNotBlank() }
        val authUser = AccountPrefs.authUser
        val delegatedSessionId = AccountPrefs.delegatedSessionId.takeIf {
            it.isNotBlank() && !dataSyncId.isNullOrBlank() && AccountPrefs.delegatedSessionDataSyncId == dataSyncId
        }
        SonicPulseEngine.innerTube.replaceSession(
            cookie = cookie.takeIf { it.isNotBlank() },
            visitorData = visitorData,
            dataSyncId = dataSyncId,
            authUser = authUser,
            useLoginForBrowse = cookie.isNotBlank(),
            delegatedSessionId = delegatedSessionId
        )
    }

    suspend fun restoreSession() = withContext(Dispatchers.IO) {
        syncPersistedSessionToInnerTube()
        var visitor = AccountPrefs.visitorData
        if (visitor.isBlank()) {
            runCatching {
                SonicPulseEngine.innerTube.fetchFreshVisitorData()
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { fresh ->
                visitor = fresh
                AccountPrefs.visitorData = fresh
                syncPersistedSessionToInnerTube()
            }
        }
        if (AccountPrefs.isLoggedIn()) {
            runCatching { refreshAccountInfo() }
            if (AccountPrefs.delegatedSessionDataSyncId != AccountPrefs.dataSyncId || AccountPrefs.dataSyncId.isBlank()) {
                runCatching { resolveDelegatedSession() }
            }
        }
    }

    suspend fun fetchAccounts(
        cookie: String,
        visitorData: String,
        dataSyncId: String,
        authUser: String
    ): List<AccountsListResponse.Account> = withContext(Dispatchers.IO) {
        val candidate = createCandidateInnerTube(cookie, visitorData, dataSyncId, authUser, delegatedSessionId = null)
        try {
            fetchAccountsInternal(candidate)
        } finally {
            candidate.close()
        }
    }

    suspend fun validateAndSaveCredentials(
        cookie: String,
        visitorData: String,
        dataSyncId: String,
        authUser: String,
        knownAccounts: List<AccountsListResponse.Account>? = null
    ): AccountInfo? = withContext(Dispatchers.IO) {
        val sanitizedCookie = sanitizeCookieString(cookie)
        val sanitizedVisitor = AccountPrefs.sanitizeVisitorData(visitorData)
        val sanitizedAuthUser = AccountPrefs.sanitizeAuthUser(authUser)

        val accounts = knownAccounts ?: runCatching {
            withTimeoutOrNull(4_000L) {
                fetchAccounts(sanitizedCookie, sanitizedVisitor, dataSyncId, sanitizedAuthUser)
            }.orEmpty()
        }.getOrDefault(emptyList())

        val resolvedDataSyncId = if (AccountPrefs.sanitizeDataSyncId(dataSyncId).isBlank()) {
            activeAccountDataSyncId(dataSyncId, accounts)
        } else {
            dataSyncId
        }
        val resolvedDelegated = delegatedSessionIdFor(resolvedDataSyncId, accounts)
            ?: AccountPrefs.delegatedSessionIdFromDataSyncId(resolvedDataSyncId)

        val candidate = createCandidateInnerTube(
            cookie = sanitizedCookie,
            visitorData = sanitizedVisitor,
            dataSyncId = resolvedDataSyncId,
            authUser = sanitizedAuthUser,
            delegatedSessionId = resolvedDelegated
        )
        val info = try {
            fetchAccountInfoInternal(candidate)
        } finally {
            candidate.close()
        } ?: return@withContext null

        AccountPrefs.saveSession(
            cookie = sanitizedCookie,
            visitorData = sanitizedVisitor,
            dataSyncId = resolvedDataSyncId,
            authUser = sanitizedAuthUser,
            delegatedSessionId = resolvedDelegated,
            accountName = info.name,
            accountEmail = info.email.orEmpty(),
            accountHandle = info.channelHandle.orEmpty(),
            accountAvatarUrl = info.thumbnailUrl.orEmpty()
        )
        syncPersistedSessionToInnerTube()
        SonicPulseEngine.onSessionChanged()
        info
    }

    suspend fun refreshAccountInfo(): AccountInfo? = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext null
        val info = fetchAccountInfoInternal(SonicPulseEngine.innerTube) ?: return@withContext null
        AccountPrefs.accountName = info.name
        AccountPrefs.accountEmail = info.email.orEmpty()
        AccountPrefs.accountHandle = info.channelHandle.orEmpty()
        AccountPrefs.accountAvatarUrl = info.thumbnailUrl.orEmpty()
        info
    }

    suspend fun resolveDelegatedSession(): Boolean = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext false
        val accounts = fetchAccountsInternal(SonicPulseEngine.innerTube)
        if (accounts.isEmpty()) return@withContext false
        val currentDataSyncId = AccountPrefs.dataSyncId
        val resolvedDataSyncId = if (AccountPrefs.sanitizeDataSyncId(currentDataSyncId).isBlank()) {
            activeAccountDataSyncId(currentDataSyncId, accounts)
        } else {
            currentDataSyncId
        }
        if (resolvedDataSyncId.isBlank()) return@withContext false
        val delegated = delegatedSessionIdFor(resolvedDataSyncId, accounts) ?: ""
        AccountPrefs.dataSyncId = resolvedDataSyncId
        AccountPrefs.delegatedSessionId = delegated
        AccountPrefs.delegatedSessionDataSyncId = resolvedDataSyncId
        syncPersistedSessionToInnerTube()
        true
    }

    suspend fun signOut() {
        AccountPrefs.clearAccount()
        syncPersistedSessionToInnerTube()
        SonicPulseEngine.onSessionChanged()
        withContext(Dispatchers.Main) {
            runCatching {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            }
        }
    }

    private fun createCandidateInnerTube(
        cookie: String,
        visitorData: String,
        dataSyncId: String,
        authUser: String,
        delegatedSessionId: String?
    ): InnerTube =
        SonicPulseEngine.innerTube.createIsolatedSession(includeAccount = false).apply {
            replaceSession(
                cookie = sanitizeCookieString(cookie),
                visitorData = visitorData.takeIf { it.isNotBlank() },
                dataSyncId = dataSyncId.takeIf { it.isNotBlank() },
                authUser = AccountPrefs.sanitizeAuthUser(authUser),
                useLoginForBrowse = true,
                delegatedSessionId = delegatedSessionId?.takeIf { it.isNotBlank() }
            )
        }

    private suspend fun fetchAccountInfoInternal(tube: InnerTube): AccountInfo? =
        try {
            val response = tube.accountMenu(YouTubeClient.WEB_REMIX)
            if (!response.status.isSuccess()) {
                Log.w(TAG, "accountMenu HTTP ${response.status.value}")
                null
            } else {
                val raw = response.bodyAsTextLimited(SMALL_RESPONSE_LIMIT)
                parseAccountInfoResponse(raw)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "accountMenu failed: ${e::class.simpleName}: ${e.message}")
            null
        }

    private suspend fun fetchAccountsInternal(tube: InnerTube): List<AccountsListResponse.Account> =
        try {
            val response = tube.accountsList(YouTubeClient.WEB)
            if (!response.status.isSuccess()) {
                Log.w(TAG, "accountsList HTTP ${response.status.value}")
                emptyList()
            } else {
                val raw = response.bodyAsTextLimited(SMALL_RESPONSE_LIMIT)
                parseAccountsListResponse(raw)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "accountsList failed: ${e::class.simpleName}: ${e.message}")
            emptyList()
        }

    fun selectionDataSyncId(account: AccountsListResponse.Account, currentDataSyncId: String): String? =
        currentDataSyncId
            .takeIf { account.isSelected }
            ?.let(AccountPrefs::sanitizeDataSyncId)
            ?.takeIf(String::isNotBlank)
            ?: account.dataSyncId?.let(AccountPrefs::sanitizeDataSyncId)?.takeIf(String::isNotBlank)
            ?: account.pageId?.takeIf(String::isNotBlank)

    fun activeAccountDataSyncId(currentDataSyncId: String, accounts: List<AccountsListResponse.Account>): String =
        AccountPrefs.sanitizeDataSyncId(currentDataSyncId).takeIf(String::isNotBlank)
            ?: accounts.firstOrNull { it.isSelected }?.let { selectionDataSyncId(it, currentDataSyncId) }
            ?: accounts.singleOrNull()?.let { selectionDataSyncId(it, currentDataSyncId) }
            ?: currentDataSyncId

    fun delegatedSessionIdFor(dataSyncId: String, accounts: List<AccountsListResponse.Account>): String? {
        val identity = AccountPrefs.sanitizeDataSyncId(dataSyncId).takeIf(String::isNotBlank) ?: return null
        val account = accounts.firstOrNull { selectionDataSyncId(it, "") == identity } ?: return null
        val token = account.dataSyncId?.trim().orEmpty()
        return if ("||" in token) {
            AccountPrefs.delegatedSessionIdFromDataSyncId(token).orEmpty()
        } else {
            account.pageId?.trim().orEmpty()
        }
    }

    private fun parseAccountsListResponse(rawBody: String): List<AccountsListResponse.Account> {
        val root = NetworkClient.sharedJson.parseToJsonElement(rawBody).jsonObject
        val accounts = mutableListOf<AccountsListResponse.Account>()
        collectAccountItems(root, accounts)
        return accounts.distinctBy { account ->
            account.pageId?.takeIf(String::isNotBlank)
                ?: account.dataSyncId?.let(AccountPrefs::sanitizeDataSyncId)?.takeIf(String::isNotBlank)
                ?: account.signinUrl?.takeIf(String::isNotBlank)
                ?: account.channelHandle?.takeIf(String::isNotBlank)
                ?: account.name
        }
    }

    private fun parseAccountInfoResponse(rawBody: String): AccountInfo? {
        val root = NetworkClient.sharedJson.parseToJsonElement(rawBody).jsonObject
        val header = root.findObject("activeAccountHeaderRenderer") ?: return null
        val name = header.textFromRuns("accountName")?.takeIf(String::isNotBlank) ?: return null
        return AccountInfo(
            name = name,
            email = header.textFromRuns("email"),
            channelHandle = header.textFromRuns("channelHandle"),
            thumbnailUrl = header.thumbnailUrl()
        )
    }

    private fun JsonElement.findObject(key: String): JsonObject? =
        when (this) {
            is JsonObject -> (this[key] as? JsonObject) ?: values.firstNotNullOfOrNull { it.findObject(key) }
            is JsonArray -> firstNotNullOfOrNull { it.findObject(key) }
            else -> null
        }

    private fun collectAccountItems(element: JsonElement, accounts: MutableList<AccountsListResponse.Account>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["accountItem"] as? JsonObject ?: element["accountItemRenderer"] as? JsonObject
                renderer?.toAccount()?.let(accounts::add)
                element.values.forEach { collectAccountItems(it, accounts) }
            }
            is JsonArray -> element.forEach { collectAccountItems(it, accounts) }
            else -> Unit
        }
    }

    private fun JsonObject.toAccount(): AccountsListResponse.Account? {
        val name = textFromRuns("accountName") ?: textFromRuns("channelHandle") ?: textFromRuns("accountByline") ?: return null
        val endpoint = findSelectActiveIdentityEndpoint(this)
        return AccountsListResponse.Account(
            name = name,
            byline = textFromRuns("accountByline"),
            channelHandle = textFromRuns("channelHandle"),
            thumbnailUrl = thumbnailUrl(),
            isSelected = (this["isSelected"] as? JsonPrimitive)?.contentOrNull?.toBoolean() ?: false,
            signinUrl = endpoint?.tokenValue("accountSigninToken", "signinUrl"),
            pageId = endpoint?.tokenValue("pageIdToken", "pageId"),
            dataSyncId = endpoint?.tokenValue("datasyncIdToken", "datasyncIdToken")
        )
    }

    private fun JsonObject.textFromRuns(key: String): String? {
        val text = this[key] as? JsonObject ?: return null
        return (text["runs"] as? JsonArray)
            ?.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
            ?.joinToString("")
            ?.takeIf(String::isNotBlank)
            ?: (text["simpleText"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    }

    private fun JsonObject.thumbnailUrl(): String? =
        ((this["accountPhoto"] as? JsonObject)?.get("thumbnails") as? JsonArray)
            ?.lastOrNull()
            ?.let { ((it as? JsonObject)?.get("url") as? JsonPrimitive)?.contentOrNull }

    private fun JsonObject.tokenValue(tokenKey: String, valueKey: String): String? =
        (this["supportedTokens"] as? JsonArray)
            ?.firstNotNullOfOrNull { token ->
                (((token as? JsonObject)?.get(tokenKey) as? JsonObject)?.get(valueKey) as? JsonPrimitive)?.contentOrNull
            }

    private fun findSelectActiveIdentityEndpoint(element: JsonElement): JsonObject? =
        when (element) {
            is JsonObject -> element["selectActiveIdentityEndpoint"] as? JsonObject
                ?: element.values.firstNotNullOfOrNull(::findSelectActiveIdentityEndpoint)
            is JsonArray -> element.firstNotNullOfOrNull(::findSelectActiveIdentityEndpoint)
            else -> null
        }
}
