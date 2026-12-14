package eu.kanade.tachiyomi.extension.ru.exmanga

import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ExManga : HttpSource(), ConfigurableSource {
    override val name = "ExManga"
    override val lang = "ru"
    override val supportsLatest = true
    override val baseUrl = SITE
    // Kuchie registers Application in Injekt and uses this store for source settings.
    private val prefs by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", Context.MODE_PRIVATE)
    }
    private val enabled get() = prefs.getBoolean("ex", true)
    private val external by lazy {
        client.newBuilder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).build()
    }
    private val generation = AtomicLong()
    @Volatile private var session: String? = null

    @Volatile private var loginEmail = ""
    @Volatile private var loginStatus = "Сначала укажите почту ExManga"

    private fun signOut() {
        generation.incrementAndGet()
        session = null
        loginEmail = ""
        loginStatus = "Сначала укажите почту ExManga"
    }

    private fun needsLogin(previous: String?): Nothing {
        if (previous != null && previous == session) {
            session = null
            loginStatus = "Сессия истекла. Войдите снова"
        }
        throw IOException("Войдите в ExManga в настройках источника")
    }

    override fun headersBuilder() = super.headersBuilder().set("Referer", "$SITE/")
    override fun getMangaUrl(manga: SManga) = baseUrl + manga.url
    override fun getChapterUrl(chapter: SChapter) = baseUrl + chapter.url

    private fun token() = client.cookieJar.loadForRequest("$SITE/".toHttpUrl())
        .firstOrNull { it.name.equals("auth:token", true) || it.name.equals("auth%3Atoken", true) }
        ?.let { URLDecoder.decode(it.value, "UTF-8") }?.takeIf { it.isNotBlank() }

    private class LoginRequired : IOException("Для просмотра тайтла войдите в ReManga")

    private fun re(url: String): JSONObject {
        val u = url.toHttpUrl()
        require(u.isHttps && u.host == "api.remanga.org")
        val jwt = token()
        val target = if (jwt != null && u.encodedPath.endsWith("/titles/chapters/"))
            u.newBuilder().setQueryParameter("user_data", "1").build() else u
        val req = Request.Builder().url(target).headers(headers)
            .header("Accept", "application/json").header("x-client-name", "web")
        if (jwt != null) req.header("Authorization", "Bearer $jwt")
        return client.newCall(req.build()).execute().use {
            if (it.code == 401) throw LoginRequired()
            if (!it.isSuccessful) throw IOException("ReManga: HTTP ${it.code}")
            JSONObject(it.body!!.string())
        }
    }

    private fun ex(url: String, login: JSONObject? = null): Any {
        if (!enabled) throw IOException("Включите ExManga в настройках источника")
        require(url.startsWith("$EX/") && url.toHttpUrl().host == "exmanga.org")
        val req = Request.Builder().url(url).header("version","4.3.0")
        val current = if (login == null) session else null
        if (login != null) req.post(login.toString().toRequestBody("application/json".toMediaType()))
        else current?.let { req.header("Authorization", "Bearer $it") }
        return external.newCall(req.build()).execute().use {
            if (it.code == 401) needsLogin(current)
            if (!it.isSuccessful) throw IOException("ExManga: HTTP ${it.code}")
            val body = JSONObject(it.body!!.string())
            if (body.optInt("statusCode") == 401) needsLogin(current)
            if (!body.optBoolean("success")) throw IOException("ExManga: запрос отклонён. Проверьте вход")
            body.get("data")
        }
    }
    private val reader = Reader(::re) { ex(it) }

    private fun manga(o: JSONObject) = SManga.create().apply {
        url = titlePath(o.getString("dir"))
        title = listOf("main_name","rus_name","name","secondary_name","dir").map(o::text).first { it.isNotEmpty() }
        thumbnail_url = cover((o.optJSONObject("cover") ?: o.optJSONObject("img"))?.text("mid").orEmpty())
        description = o.text("description").ifEmpty { null }
        genre = (o.optJSONArray("genres").objects() + o.optJSONArray("categories").objects())
            .map { it.text("name") }.distinct().joinToString(", ").ifEmpty { null }
        author = o.optJSONArray("creators").objects().filter { it.optInt("type") != 3 }
            .joinToString(", ") { it.text("name") }.ifEmpty { null }
        status = when (o.optJSONObject("status")?.text("name")?.lowercase()) {
            "закончен","завершён","завершен" -> SManga.COMPLETED
            "продолжается","онгоинг" -> SManga.ONGOING
            "заморожен","приостановлен" -> SManga.ON_HIATUS
            "отменён","отменен" -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
    }

    private class Shelf : Filter.CheckBox("Мои закладки ExManga (нужен вход)")
    override fun getFilterList() = FilterList(Shelf())
    override suspend fun getPopularManga(page: Int) = listing(page,"","-score")
    override suspend fun getLatestUpdates(page: Int) = listing(page,"","-chapter_date")
    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        if (filters.filterIsInstance<Shelf>().any { it.state }) return withContext(Dispatchers.IO) {
            if (session == null) throw IOException("Войдите в ExManga в настройках источника")
            val skip = (page - 1) * 50
            val data = ex("$EX/bookmark?skip=$skip&take=50") as JSONObject
            val items = data.getJSONArray("result").objects().filter { it.optInt("type") > 0 }
                .mapNotNull { it.optJSONObject("manga") }.filter { it.text("dir").isNotBlank() }
            MangasPage(items.map(::manga), skip + 50 < data.getInt("total"))
        }
        val input = query.trim()
        if (input.startsWith("$SITE/manga/")) {
            val dir = input.toHttpUrl().pathSegments[1]
            val item = SManga.create().apply {
                url = titlePath(dir)
                title = dir.replace('-', ' ')
            }
            return MangasPage(if (page == 1) listOf(item) else emptyList(), false)
        }
        return listing(page,input,"-score")
    }

    private suspend fun listing(page: Int, query: String, order: String) = withContext(Dispatchers.IO) {
        val url = (if (query.isBlank()) "$API/search/catalog/" else "$API/search/").toHttpUrl().newBuilder()
            .addQueryParameter("count","30").addQueryParameter("page",page.toString())
        if (query.isBlank()) url.addQueryParameter("ordering",order)
        else url.addQueryParameter("query",query).addQueryParameter("field","titles")
        val data = re(url.build().toString())
        val rows = data.getJSONArray("results").objects()
        val more = if (query.isBlank()) !data.isNull("next") else page < data.getJSONObject("meta").getInt("total_pages")
        MangasPage(rows.map(::manga), rows.isNotEmpty() && more)
    }

    override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean,
        fetchChapters: Boolean): SMangaUpdate = withContext(Dispatchers.IO) {
        val dir = getMangaUrl(manga).toHttpUrl().pathSegments.last()
        val url = "$API/titles/".toHttpUrl().newBuilder().addPathSegment(dir).addPathSegment("").build()
        val data = try {
            re(url.toString())
        } catch (e: LoginRequired) {
            if (!enabled) throw e
            null
        }
        val info = if (fetchDetails && data != null) manga(data).apply { initialized = true } else manga
        val list = if (!fetchChapters) chapters else {
            val entries = try {
                reader.entries(data ?: JSONObject().put("dir", dir), prefs.getBoolean("all", false), enabled)
            } catch (e: LoginRequired) {
                if (!enabled) throw e
                reader.entries(JSONObject().put("dir", dir), false, true)
            }
            if (data == null && entries.isEmpty()) throw LoginRequired()
            entries.map { e ->
                SChapter.create().apply {
                    this.url = "${manga.url}/${e.id}" + if (e.external) "#exmanga" else ""
                    name = e.label
                    chapter_number = e.number.replace(',', '.').toFloatOrNull() ?: -1f
                    scanlator = e.group
                    date_upload = e.date
                }
            }
        }
        SMangaUpdate(info,list)
    }

    override suspend fun getPageList(chapter: SChapter) = withContext(Dispatchers.IO) {
        val id = chapter.url.substringBefore('#').substringAfterLast('/').toLong()
        reader.pages(id, enabled, chapter.url.endsWith("#exmanga")).mapIndexed { i,url -> Page(i,"",url) }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val ctx = screen.context
        fun toggle(k:String, label:String, hint:String) {
            screen.addPreference(SwitchPreferenceCompat(ctx).apply {
                key = k
                title = label
                summary = hint
                setDefaultValue(k == "ex")
                setOnPreferenceChangeListener { _, v ->
                    prefs.edit().putBoolean(k,v as Boolean).apply()
                    if (k == "ex" && !v) signOut()
                    true
                }
            })
        }
        toggle("all","Все ветки перевода","По умолчанию используется подписка или первая ветка. Обновите список глав после изменения.")
        toggle("ex","Подключить ExManga","Передаёт exmanga.org идентификаторы тайтлов и запрошенных глав. Купленные главы не выгружаются.")
        // Kuchie supplies an Application, with no Activity to host Android dialogs.
        if (ctx is Application) {
            setupKuchieLogin(screen)
            return
        }
        screen.addPreference(Preference(ctx).apply {
            title = "Войти в ExManga"
            summary = "Только для этой сессии Mihon. Используйте отдельный аккаунт ExManga."
            setOnPreferenceClickListener {
                if (enabled) login(ctx) else Toast.makeText(ctx,"Сначала включите ExManga",Toast.LENGTH_LONG).show()
                true
            }
        })
        screen.addPreference(Preference(ctx).apply {
            title = "Выйти из ExManga"
            setOnPreferenceClickListener {
                signOut()
                Toast.makeText(ctx,"Сессия очищена",Toast.LENGTH_SHORT).show()
                true
            }
        })
    }

    // Kuchie sends changes through setPreferenceManga. Returning false keeps the
    // input out of SharedPreferences and the preference snapshot sent to iOS.
    private fun setupKuchieLogin(screen: PreferenceScreen) {
        val ctx = screen.context
        screen.addPreference(EditTextPreference(ctx).apply {
            key = "ex_email"
            title = "Почта ExManga"
            summary = if (loginEmail.isEmpty()) "Только для текущего сеанса" else loginEmail
            setDefaultValue("")
            setOnPreferenceChangeListener { _, value ->
                signOut()
                loginEmail = value.toString().trim()
                if (loginEmail.isNotEmpty()) loginStatus = "Введите пароль для входа"
                summary = loginEmail.ifEmpty { "Только для текущего сеанса" }
                false
            }
        })
        screen.addPreference(EditTextPreference(ctx).apply {
            key = "ex_password"
            title = "Пароль ExManga"
            summary = loginStatus
            dialogTitle = "Войти в ExManga"
            dialogMessage = "Kuchie показывает вводимый пароль. При подтверждении он отправится на exmanga.org. Расширение его не сохраняет."
            setDefaultValue("")
            setOnPreferenceChangeListener { _, value ->
                val email = loginEmail
                val password = value as String
                when {
                    !enabled -> loginStatus = "Включите «Подключить ExManga»"
                    email.isBlank() -> loginStatus = "Сначала укажите почту ExManga"
                    password.isEmpty() -> loginStatus = "Введите пароль"
                    else -> {
                        val ticket = generation.incrementAndGet()
                        session = null
                        val token = runCatching { authenticate(email, password) }.getOrNull()
                        if (ticket == generation.get() && enabled) {
                            session = token
                            loginStatus = if (token != null) "Вход выполнен" else "Ошибка входа. Проверьте почту, пароль и сеть"
                        }
                    }
                }
                summary = loginStatus
                false
            }
        })
    }

    private fun authenticate(email: String, password: String): String? {
        val body = JSONObject().put("email", email).put("password", password)
        val data = ex("$EX/auth/login", body)
        val token = when (data) {
            is String -> data
            is JSONObject -> data.text("token").ifEmpty { data.text("accessToken") }
            else -> null
        }
        return token?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun login(ctx: Context) {
        val email = EditText(ctx).apply { hint = "Email ExManga"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
        val pass = EditText(ctx).apply { hint = "Пароль ExManga"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val form = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; addView(email); addView(pass) }
        AlertDialog.Builder(ctx).setTitle("Вход на exmanga.org").setView(form)
            .setNegativeButton("Отмена",null).setPositiveButton("Войти") { _,_ ->
                val address = email.text.toString().trim()
                val password = pass.text.toString()
                pass.setText("")
                val ticket = generation.incrementAndGet()
                val app = ctx.applicationContext
                kotlin.concurrent.thread {
                    val jwt = runCatching { authenticate(address, password) }.getOrNull()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        if (ticket == generation.get() && enabled) {
                            session = jwt
                            Toast.makeText(app, if (jwt == null) "Не удалось войти в ExManga" else "Вход выполнен", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }.show()
    }
}
