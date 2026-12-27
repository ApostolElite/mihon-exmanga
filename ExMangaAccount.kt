package eu.kanade.tachiyomi.extension.ru.exmanga

import android.content.SharedPreferences
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.ZonedDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

internal const val REMEMBER_EX = "ex_remember"
private const val SIGN_IN_EX = "В каталоге ExManga нажмите ⋯ → Настройки. Введите почту и пароль."
private const val EXPIRED = "Сеанс ExManga истёк. Войдите снова."
private class Unauthorized : IOException()
private val checkTimeFormat = DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.ROOT)

/** Keep account state separate from ReManga and from Kuchie's public preference values. */
internal class ExMangaAccount(
    client: OkHttpClient,
    private val prefs: SharedPreferences,
    private val store: ExSessionStore,
) {
    private val http = client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).cache(null).callTimeout(15, TimeUnit.SECONDS).build()
    private val profileHttp = http.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    private val enabled get() = prefs.getBoolean("ex", true)
    private val remember get() = prefs.getBoolean(REMEMBER_EX, true)
    private class Session(val token: String) { val identity = Any() }
    @Volatile private var session: Session? = null
    private var revision = 0L
    private var checkOnUse = false
    private var saved = false
    private var email = ""
    private var message = "Вход не выполнен"
    private var checkedAt: String? = null
    private var confirmed = false

    init {
        if (enabled && remember) {
            try {
                store.load()?.let {
                    session = Session(it)
                    saved = true
                    checkOnUse = true
                    message = "Сеанс восстановлен. Нажмите для проверки."
                }
            } catch (_: Exception) {
                store.clear()
                message = "Не удалось восстановить вход. Войдите снова."
            }
        } else store.clear()
    }

    val cacheIdentity get() = session?.identity
    val hasSession get() = session != null
    val verified get() = synchronized(this) { session != null && confirmed }

    @Synchronized fun status(): String {
        if (!enabled) return "Включите «Подключить ExManga»"
        return message + when {
            session == null -> ""
            !remember -> " Только до закрытия приложения."
            !saved -> " Сохранить вход не удалось. Сеанс только в памяти."
            else -> ""
        }
    }

    @Synchronized fun checkHint(): String = when {
        !enabled -> "Проверка доступна после подключения"
        session == null -> "Сначала войдите в ExManga"
        checkedAt != null -> "Последняя проверка · $checkedAt МСК"
        else -> "Нажмите, чтобы запросить профиль"
    }

    @Synchronized fun loginTitle() = when {
        confirmed -> "Вы вошли в ExManga"
        session != null -> "Сеанс ExManga · нужна проверка"
        else -> "2. Пароль ExManga и вход"
    }

    @Synchronized fun emailHint() = when {
        email.isNotBlank() -> email.take(1) + "***@" + email.substringAfter('@', "***")
        session != null -> "Чтобы сменить аккаунт, сначала выйдите"
        else -> "Укажите адрес аккаунта ExManga"
    }

    @Synchronized fun setEmail(value: String) {
        if (session != null) {
            message = "Для смены аккаунта нажмите «Выйти из ExManga»."
            return
        }
        revision++
        email = value.trim()
        message = if (email.isBlank()) "Сначала укажите почту ExManga" else "Теперь введите пароль"
    }

    @Synchronized fun signOut() {
        revision++
        session = null
        checkOnUse = false
        confirmed = false
        checkedAt = null
        email = ""
        saved = false
        store.clear()
        message = "Вы вышли из ExManga"
    }

    @Synchronized fun updatePersistence() {
        saved = false
        val active = session
        if (!remember || active == null) {
            store.clear()
            return
        }
        try {
            store.save(active.token)
            saved = true
        } catch (_: Exception) {
            store.clear()
        }
    }

    // Only the explicit login form sends credentials. Never write those inputs to settings.
    fun login(password: String, address: String? = null, persist: Boolean = true): Boolean {
        val ticket: Long
        val login: String
        synchronized(this) {
            login = address ?: email
            val error = when {
                !enabled -> "Включите «Подключить ExManga»"
                address == null && session != null -> "Чтобы сменить аккаунт, сначала выйдите."
                login.isBlank() -> "Сначала укажите почту ExManga"
                password.isEmpty() -> "Введите пароль"
                else -> null
            }
            if (error != null) {
                message = error
                return false
            }
            ticket = ++revision
        }
        val token = try {
            val form = JSONObject().put("email", login).put("password", password)
            val data = request("$EX/auth/login", null, form)
            val value = when (data) {
                is String -> data.trim()
                is JSONObject -> data.text("token").ifEmpty { data.text("accessToken") }.ifEmpty { data.text("access_token") }
                else -> ""
            }
            value.removePrefix("Bearer ").trim().takeIf { it.isNotEmpty() && it.all { c -> c in '!'..'~' } }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
        synchronized(this) {
            if (ticket != revision || !enabled) return false
            if (token == null) {
                message = "Ошибка входа. Проверьте почту, пароль и сеть."
                return false
            }
            email = ""
            session = Session(token)
            checkedAt = null
            confirmed = true
            checkOnUse = false
            if (persist) updatePersistence()
            message = "Вход выполнен."
            return true
        }
    }

    fun checkLogin() {
        val active = synchronized(this) {
            val current = session
            if (current == null) {
                if (message != EXPIRED) message = "Нет активного сеанса. Введите почту и пароль."
                return
            }
            checkOnUse = false
            current
        }
        checkProfile(active)
    }

    // A public history result does not prove that the account is signed in.
    // Only a rejection of the profile invalidates a stored login.
    private fun checkProfile(active: Session) {
        val valid = try {
            val data = request("$EX/auth", active) as? JSONObject
            val user = data?.optJSONObject("user") ?: data?.optJSONObject("profile") ?: data
            user != null && listOf("id", "_id", "email", "username", "nickname", "login").any {
                user.text(it).let { value -> value.isNotBlank() && value != "0" && value != "null" }
            }
        } catch (_: Unauthorized) {
            synchronized(this) {
                if (active === session) {
                    signOut()
                    message = EXPIRED
                }
            }
            return
        } catch (_: IOException) {
            false
        } catch (_: JSONException) {
            false
        }
        synchronized(this) {
            if (active !== session) return
            confirmed = valid
            checkedAt = ZonedDateTime.now(ZoneId.of("Europe/Moscow")).format(checkTimeFormat)
            message = if (valid) "Вход подтверждён сервером ExManga."
                else "Не удалось проверить вход. Повторите позже."
        }
    }

    fun get(url: String): Any {
        val restored = synchronized(this) {
            if (checkOnUse) session.also { checkOnUse = false } else null
        }
        if (restored != null) checkProfile(restored)
        val current = session
        return try {
            request(url, current)
        } catch (_: Unauthorized) {
            if (current == null) throw IOException(SIGN_IN_EX)
            if (current !== restored && current === session) checkProfile(current)
            if (current !== session) throw IOException("Сеанс ExManga изменился. Проверьте вход.")
            val hint = synchronized(this) {
                if (confirmed) "Вход в ExManga подтверждён, но доступа к этим данным нет."
                else "ExManga не дал доступ. Проверьте вход в настройках источника."
            }
            throw IOException(hint)
        }
    }

    private val shareHttp = http.newBuilder().retryOnConnectionFailure(false)
        .authenticator(okhttp3.Authenticator.NONE).callTimeout(12, TimeUnit.SECONDS).build()

    fun shareKey(): String? {
        val token = session?.token ?: return null
        return java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun upload(identity: Any, content: JSONObject) {
        val active = session ?: throw IOException()
        if (!enabled || !verified || active.identity !== identity) throw IOException()
        val body = JSONObject().put("content", content).toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$EX/chapter").put(body)
            .header("version", "4.3.0").header("Accept", "application/json")
            .header("Authorization", "Bearer ${active.token}").build()
        shareHttp.newCall(req).execute().use {
            if (!it.isSuccessful || JSONObject(it.body!!.string()).opt("success") != true) throw IOException()
        }
    }

    private fun request(url: String, active: Session?, form: JSONObject? = null): Any {
        if (!enabled) throw IOException("Включите ExManga в настройках источника")
        val builder = Request.Builder().url(url).header("version", "4.3.0")
            .header("Accept", "application/json").header("Cache-Control", "no-store")
        if (form != null) {
            require(active == null && url == "$EX/auth/login")
            builder.post(form.toString().toRequestBody("application/json".toMediaType()))
        } else if (active != null) {
            builder.header("Authorization", "Bearer ${active.token}")
        }
        val req = builder.build()
        val target = req.url
        require(target.isHttps && target.host == "exmanga.org" && target.port == 443 &&
            target.username.isEmpty() && target.password.isEmpty() && target.encodedPath.startsWith("/api/"))
        val transport = if (url == "$EX/auth") profileHttp else http
        return transport.newCall(req).execute().use {
            if (it.code == 401) throw Unauthorized()
            if (!it.isSuccessful) throw IOException("ExManga: HTTP ${it.code}")
            val body = JSONObject(it.body!!.string())
            if (body.optInt("statusCode") == 401) throw Unauthorized()
            if (!body.optBoolean("success")) throw IOException("ExManga: запрос отклонён. Проверьте вход")
            body.get("data")
        }
    }
}
