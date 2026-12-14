package eu.kanade.tachiyomi.extension.ru.exmanga

import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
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
    private val paidView get() = PaidView.values().firstOrNull {
        it.label == prefs.getString("paid_view", null)
    } ?: PaidView.BOTH
    private val external by lazy {
        client.newBuilder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false).cache(null)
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
        throw IOException("Для входа в ExManga нажмите ExManga под названием → ⋯ → Настройки → Почта и пароль")
    }

    override fun headersBuilder() = super.headersBuilder().set("Referer", "$SITE/")
    override fun getMangaUrl(manga: SManga) = baseUrl + manga.url
    override fun getChapterUrl(chapter: SChapter) = baseUrl + chapter.url.substringBefore('#')

    private val remanga by lazy {
        ReMangaClient(client, headers) { prefs.getBoolean(RE_WEB, true) }
    }
    private fun re(url: String) = remanga.get(url)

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
    override fun getFilterList() = FilterList(
        Filter.Header("⚙ Вход и главы → закройте фильтры → ⋯ → Настройки"),
        Shelf(),
    )
    override suspend fun getPopularManga(page: Int) = listing(page,"","-score")
    override suspend fun getLatestUpdates(page: Int) = listing(page,"","-chapter_date")
    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        if (filters.filterIsInstance<Shelf>().any { it.state }) return withContext(Dispatchers.IO) {
            if (session == null) throw IOException("Откройте ⋯ → Настройки в каталоге ExManga. Введите почту и пароль.")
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
        var loginError: LoginRequired? = null
        val data = try {
            re(url.toString())
        } catch (e: LoginRequired) {
            if (!enabled) throw e
            loginError = e
            null
        }
        val info = if (fetchDetails && data != null) manga(data).apply { initialized = true } else manga
        val all = prefs.getBoolean("all", false)
        val view = paidView
        val showExDate = prefs.getBoolean("ex_date", true)
        val entries = if (!fetchChapters) emptyList() else {
            try {
                reader.entries(data ?: JSONObject().put("dir", dir), all, enabled)
            } catch (e: LoginRequired) {
                if (!enabled) throw e
                loginError = e
                reader.entries(JSONObject().put("dir", dir), false, true)
            }
        }
        if (fetchDetails) {
            val help = prefs.getBoolean("card_help", true)
            val buy = prefs.getBoolean("buy_links", true)
            if (data == null) {
                info.description = cardDescription("Откройте WebView, войдите на ReManga и нажмите ⋯ → Обновить.",
                    dir, emptyList(), help, all)
            } else if (help || buy) {
                val purchases = when {
                    !buy -> emptyList()
                    fetchChapters -> entries
                    else -> try {
                        reader.entries(data, all, useEx = false, preview = true)
                    } catch (_: IOException) {
                        emptyList()
                    } catch (_: org.json.JSONException) {
                        emptyList()
                    }
                }
                info.description = cardDescription(info.description, dir, purchases, help, all)
            }
        }
        val list = if (!fetchChapters) chapters else {
            if (entries.isEmpty()) loginError?.let { throw it }
            val now = System.currentTimeMillis()
            entries.filter { view != PaidView.HIDE || it.paywall == null || it.external }.map { e ->
                SChapter.create().apply {
                    this.url = "${manga.url}/${e.id}${e.suffix}"
                    name = e.label(view, showExDate, now)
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
        val route = chapter.url.substringAfter('#', "")
        val exId = when {
            route == "exmanga" -> id
            route.startsWith("exmanga:") -> route.substringAfter(':').toLong()
            else -> null
        }
        val checkRe = prefs.getBoolean("check_purchase", true) && chapter.scanlator != "ExManga"
        reader.pages(id, enabled, exId, checkRe, prefs.getBoolean("buy_links", true)).mapIndexed { i,url -> Page(i,"",url) }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val ctx = screen.context
        var refreshLogin: (() -> Unit)? = null
        fun toggle(k: String, label: String, hint: String, default: Boolean = true) {
            screen.addPreference(SwitchPreferenceCompat(ctx).apply {
                key = k
                title = label
                summary = hint
                setDefaultValue(default)
                setOnPreferenceChangeListener { _, v ->
                    prefs.edit().putBoolean(k,v as Boolean).apply()
                    if (k == "ex" && !v) signOut()
                    if (k == RE_WEB) remanga.resetCheck()
                    if (k == "ex" || k == RE_WEB) refreshLogin?.invoke()
                    true
                }
            })
        }
        screen.addPreference(ListPreference(ctx).apply {
            key = "paid_view"
            title = "📖 Платные главы ReManga"
            val choices = PaidView.values().map { it.label }.toTypedArray<CharSequence>()
            entries = choices
            entryValues = choices
            setDefaultValue(PaidView.BOTH.label)
            setOnPreferenceChangeListener { _, value ->
                prefs.edit().putString("paid_view", value.toString()).apply()
                true
            }
        })
        toggle("buy_links", "«Купить» в описании", "Ссылка ведёт на главу в ReManga. Оплата только на сайте.")
        toggle("ex_date", "Сроки у глав [ExManga]", "Когда они станут бесплатными на ReManga.")
        toggle("check_purchase", "Сначала проверить ReManga", "Если главу уже купили или открыли, читать её с ReManga. Иначе — с ExManga.")
        toggle("all", "Все переводы", "Выключено — только ваша или первая ветка.", false)
        toggle("ex", "📚 Подключить ExManga", "Искать дополнительные главы по ID. Выключите для выхода.")
        // Kuchie supplies an Application, with no Activity to host Android dialogs.
        if (ctx is Application) {
            val refreshEx = setupKuchieLogin(screen)
            toggle(RE_WEB, "🌐 Сеанс ReManga", "Откройте WebView в карточке и войдите на сайте. Выключите для чтения как гость.")
            // Kuchie implements a subset of AndroidX. Returning false turns the
            // checkbox into an action and leaves it ready for the next check.
            val check = CheckBoxPreference(ctx)
            fun refreshRe() {
                val message = remanga.status()
                check.title = if (message.startsWith("Вход подтверждён")) "✓ Вы вошли в ReManga" else "Проверить вход ReManga"
                check.summary = message
            }
            check.key = RE_CHECK
            check.setDefaultValue(false)
            check.setOnPreferenceChangeListener { _, _ ->
                remanga.checkLogin()
                refreshRe()
                false
            }
            screen.addPreference(check)
            refreshRe()
            refreshLogin = { refreshEx(); refreshRe() }
            toggle("card_help", "⚙ Подсказка в карточке", "Как найти это меню. После изменений нажмите ⋯ → Обновить в карточке.")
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
    private fun setupKuchieLogin(screen: PreferenceScreen): () -> Unit {
        val ctx = screen.context
        val emailField = EditTextPreference(ctx)
        val passwordField = EditTextPreference(ctx)
        fun refresh() {
            emailField.summary = loginEmail.ifBlank { "Только для текущего сеанса" }
            passwordField.title = if (session != null) "✓ Вы вошли в ExManga" else "2. Пароль ExManga и вход"
            passwordField.summary = loginStatus
        }
        screen.addPreference(emailField.apply {
            key = "ex_email"
            title = "1. Почта ExManga"
            setDefaultValue("")
            setOnPreferenceChangeListener { _, value ->
                signOut()
                loginEmail = value.toString().trim()
                if (loginEmail.isNotEmpty()) loginStatus = "Введите пароль для входа"
                refresh()
                false
            }
        })
        screen.addPreference(passwordField.apply {
            key = "ex_password"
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
                refresh()
                false
            }
        })
        refresh()
        return ::refresh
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
