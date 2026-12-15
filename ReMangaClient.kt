package eu.kanade.tachiyomi.extension.ru.exmanga

import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal class LoginRequired(message: String) : IOException(message)

internal const val RE_WEB = "re_web"
internal const val RE_CHECK = "re_check"
private const val SIGN_IN = "Нажмите на значок глобуса в источнике, войдите на remanga.org и вернитесь в приложение."
private const val REJECTED = "ReManga отклонила сеанс. Войдите заново через встроенный браузер."
private const val GUEST = "Режим гостя. Включите «Сеанс ReManga» в настройках источника."

/** The browser owns sign-in. Kuchie supplies the site's cookies on each source invocation. */
internal class ReMangaClient(
    client: OkHttpClient,
    private val headers: Headers,
    private val useBrowser: () -> Boolean,
) {
    private val browser = client.cookieJar
    // Keep browser state in the host. Send only the API authorization, never the
    // browser's entire cookie jar, and never cache account-specific responses.
    private val api = client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).cache(null).build()
    private val checkClient = api.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    private val optionalClient = api.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()

    private enum class State { CONFIRMED, REJECTED, UNAVAILABLE }
    private class Check(val fingerprint: ByteArray, val state: State, val balance: String? = null)
    @Volatile private var last: Check? = null

    private fun browserToken(): String? {
        if (!useBrowser()) return null
        val cookie = browser.loadForRequest("$SITE/".toHttpUrl()).lastOrNull {
            it.name.equals("auth:token", true) || it.name.equals("auth%3Atoken", true)
        } ?: return null
        val raw = try {
            URLDecoder.decode(cookie.value.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            return null
        }
        val value = raw.trim().removeSurrounding("\"").removePrefix("Bearer ").trim()
        return value.takeIf {
            it.isNotEmpty() && it != "null" && it != "undefined" &&
                it.all { c -> c in '!'..'~' && c != '"' && c != ';' }
        }
    }

    private fun fingerprint(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())

    private fun currentCheck(token: String): Check? {
        val check = last ?: return null
        return check.takeIf { check.fingerprint.contentEquals(fingerprint(token)) }
    }
    private fun state(token: String) = currentCheck(token)?.state

    // A snapshot must never cross WebView login, rejection or logout.
    fun cacheIdentity() = browserToken()?.takeUnless { state(it) == State.REJECTED }
        ?.let { fingerprint(it).toList() }

    fun resetCheck() { last = null }

    fun status(): String {
        if (!useBrowser()) return GUEST
        val token = browserToken() ?: return SIGN_IN
        val check = currentCheck(token)
        return when (check?.state) {
            State.CONFIRMED -> if (check.balance == null) "Вход подтверждён. Сайт не сообщил баланс."
                else "Вход подтверждён. Нажмите, чтобы обновить баланс."
            State.REJECTED -> REJECTED
            State.UNAVAILABLE -> "Не удалось проверить вход. Повторите проверку позже."
            null -> "Сеанс браузера найден. Нажмите для проверки на ReManga."
        }
    }

    fun balance(): String? = browserToken()?.let(::currentCheck)?.balance

    fun titleBalance(): TitleBalance {
        if (!useBrowser()) return TitleBalance(hint = "Сеанс ReManga выключен")
        val token = browserToken() ?: return TitleBalance(hint = "Войдите через WebView")
        val amount = checkLogin(forCard = true)
        if (token != browserToken()) return TitleBalance(hint = "Обновите карточку")
        if (amount != null) return TitleBalance(amount)
        return when (state(token)) {
            State.REJECTED -> TitleBalance(hint = "Повторите вход в WebView")
            State.CONFIRMED -> TitleBalance(hint = "Нет данных от ReManga")
            else -> TitleBalance(hint = "Повторите обновление")
        }
    }

    fun checkLogin(forCard: Boolean = false): String? {
        val token = browserToken() ?: run { resetCheck(); return null }
        if (forCard && state(token) == State.REJECTED) return null
        val identity = fingerprint(token)
        val outcome = try {
            val response = request("$API/users/current/".toHttpUrl(), token, if (forCard) optionalClient else checkClient)
            val user = response.optJSONObject("content") ?: response.optJSONObject("user") ?: response
            if (user.optLong("id", 0) > 0 || user.text("username").isNotBlank()) {
                // ReManga uses balance for chapter purchases. Other counters
                // (promo points, lightning) are separate currencies.
                Check(identity, State.CONFIRMED, user.text("balance").coinAmount(allowZero = true))
            } else Check(identity, State.UNAVAILABLE)
        } catch (_: LoginRequired) {
            Check(identity, State.REJECTED)
        } catch (_: IOException) {
            Check(identity, State.UNAVAILABLE)
        } catch (_: JSONException) {
            Check(identity, State.UNAVAILABLE)
        }
        if (token != browserToken()) return null
        last = outcome
        return outcome.balance
    }

    fun catalogTaxonomy(): CatalogTaxonomy {
        // Public site controls; never forward browser cookies, authorisation or
        // personalised request headers to the weekly metadata request.
        val req = Request.Builder().url("$SITE/catalog?_rsc")
            .header("RSC", "1").header("Accept", "text/x-component").build()
        return optionalClient.newBuilder().followRedirects(false).build().newCall(req).execute().use {
            if (!it.isSuccessful || it.header("Content-Type")?.startsWith("text/x-component") != true)
                throw IOException("ReManga: справочник недоступен.")
            CatalogTaxonomy.fromCatalogFlight(it.peekBody(2L * 1024 * 1024).string())
        }
    }

    fun get(url: String): JSONObject {
        val target = url.toHttpUrl()
        val token = browserToken()?.takeUnless { state(it) == State.REJECTED }
        val transport = when {
            url.startsWith("$VOLUMES/") -> optionalClient
            target.encodedPath.matches(Regex("/api/v2/titles/chapters/[0-9]+/")) -> checkClient
            else -> api
        }
        return try {
            request(target, token, transport)
        } catch (e: LoginRequired) {
            if (token == null) throw e
            // A stale login should not break the public catalog. Retry once as
            // guest, rebuilding the URL without user_data. Never retry a write.
            if (token == browserToken()) last = Check(fingerprint(token), State.REJECTED)
            request(target, null, transport)
        }
    }

    private fun signedIn(identity: List<Byte>?): String {
        val token = browserToken() ?: throw LoginRequired(SIGN_IN)
        if (state(token) == State.REJECTED) throw LoginRequired(REJECTED)
        if (identity != fingerprint(token).toList()) throw LoginRequired("Сеанс изменился. Откройте тайтл заново.")
        return token
    }

    // Private requests must never fall back to the public catalog.
    fun personalCatalog(url: HttpUrl, identity: List<Byte>?) =
        request(url, signedIn(identity), api)

    private val shelfLock = Any()
    private data class ShelfSnapshot(val identity: List<Byte>, val created: Long, val rows: List<Shelf>)
    @Volatile private var shelfSnapshot: ShelfSnapshot? = null

    // In-memory only and scoped to the current WebView session. No account data
    // shares the public catalog's metadata cache.
    fun visibleShelves(): List<Shelf> {
        val identity = cacheIdentity() ?: return emptyList()
        return try {
            shelves(identity).filter { it.id > 0 }
        } catch (_: IOException) {
            shelfSnapshot?.takeIf { it.identity == identity }?.rows.orEmpty().filter { it.id > 0 }
        } catch (_: JSONException) {
            shelfSnapshot?.takeIf { it.identity == identity }?.rows.orEmpty().filter { it.id > 0 }
        }
    }

    fun shelves(identity: List<Byte>? = cacheIdentity()): List<Shelf> = synchronized(shelfLock) {
        val token = signedIn(identity)
        val now = System.nanoTime()
        shelfSnapshot?.takeIf { it.identity == identity && now - it.created in 0..60_000_000_000L }
            ?.let { return@synchronized it.rows }
        val data = request("$API/users/current/".toHttpUrl(), token, optionalClient)
        val id = (data.optJSONObject("content") ?: data.optJSONObject("user") ?: data).optLong("id")
        if (id <= 0) throw IOException("Не удалось определить профиль ReManga.")
        val response = request("$API/users/$id/user_bookmarks/".toHttpUrl(), signedIn(identity), optionalClient)
        val items = response.optJSONArray("results") ?: response.optJSONArray("content")
            ?: throw IOException("Не удалось загрузить разделы закладок ReManga.")
        val rows = items.objects().mapNotNull { item ->
            val name = item.text("name").trim()
            val key = item.optLong("id", -1)
            if (name.isBlank() || key < 0) null else Shelf(key, name)
        }.distinctBy { it.id }
        signedIn(identity)
        shelfSnapshot = ShelfSnapshot(checkNotNull(identity), System.nanoTime(), rows)
        rows
    }

    fun shelfPreview(shelf: Shelf, identity: List<Byte>): List<JSONObject> {
        val target = "$API/search/catalog/".toHttpUrl().newBuilder()
            .addQueryParameter("bookmarks", shelf.id.toString())
            .addQueryParameter("ordering", "-chapter_date")
            .addQueryParameter("count", "3").addQueryParameter("page", "1").build()
        return request(target, signedIn(identity), optionalClient).getJSONArray("results")
            .objects().filter { it.text("dir").isNotBlank() }.take(3)
    }

    fun save(identity: List<Byte>, action: SiteChange) {
        val token = signedIn(identity)
        val (path, body) = when (action) {
            is SiteChange.Bookmark -> "users/bookmarks" to JSONObject()
                .put("title", action.title).put("type", action.shelf.id)
            is SiteChange.Read -> "activity/views" to JSONObject()
                .put("chapter_ids", org.json.JSONArray(action.ids))
        }
        val payload = body.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("https://api.remanga.org/api/$path/").headers(headers)
            .removeHeader("Cookie").header("Authorization", "Bearer $token")
            .header("Accept", "application/json").header("x-client-name", "web")
            .header("Cache-Control", "no-store").post(payload).build()
        checkClient.newBuilder().retryOnConnectionFailure(false).build().newCall(req).execute().use {
            if (it.code == 401) throw LoginRequired(REJECTED)
            if (!it.isSuccessful) throw IOException("ReManga отклонила изменение (HTTP ${it.code}).")
            val raw = it.body?.string().orEmpty().trim()
            if (raw.isNotEmpty()) {
                val result = JSONObject(raw)
                if (!result.optBoolean("success", true) || !result.isNull("error") || !result.isNull("errors"))
                    throw IOException("Сайт не подтвердил изменение.")
            }
        }
    }

    private fun request(url: HttpUrl, token: String?, transport: OkHttpClient): JSONObject {
        require(url.isHttps && url.host == "api.remanga.org" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() &&
            (url.encodedPath.startsWith("/api/v2/") || url.encodedPath.matches(Regex("/api/titles/volumes/[0-9]+/"))))
        val target = if (token != null && url.encodedPath == "/api/v2/titles/chapters/") {
            url.newBuilder().setQueryParameter("user_data", "1").build()
        } else url
        val req = Request.Builder().url(target).headers(headers)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header("Accept", "application/json").header("x-client-name", "web")
            .header("Cache-Control", "no-store")
        if (token != null) req.header("Authorization", "Bearer $token")
        return transport.newCall(req.build()).execute().use {
            if (it.code == 401) {
                val message = when {
                    !useBrowser() -> GUEST
                    token != null || browserToken()?.let(::state) == State.REJECTED -> REJECTED
                    else -> SIGN_IN
                }
                throw LoginRequired(message)
            }
            if (!it.isSuccessful) throw IOException("ReManga: HTTP ${it.code}")
            JSONObject(it.body!!.string())
        }
    }
}
