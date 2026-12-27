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
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException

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
    private val account by lazy {
        ExMangaAccount(client, prefs, ExSessionStore(Injekt.get<Application>(), id))
    }

    override fun headersBuilder() = super.headersBuilder().set("Referer", "$SITE/")
    override fun getMangaUrl(manga: SManga) = baseUrl + manga.url
    override fun getChapterUrl(chapter: SChapter) = baseUrl + chapter.url.substringBefore('#')

    private val remanga by lazy {
        ReMangaClient(client, headers) { prefs.getBoolean(RE_WEB, true) }
    }
    private fun re(url: String) = remanga.get(url)

    private val sharePrefs by lazy {
        Injekt.get<Application>().getSharedPreferences("chapter_consent_$id", Context.MODE_PRIVATE)
    }
    private val shareWorker by lazy {
        java.util.concurrent.ThreadPoolExecutor(1, 1, 10, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(12),
            java.util.concurrent.ThreadFactory { job -> Thread(job, "ExManga-share").apply { isDaemon = true } }
        ).apply { allowCoreThreadTimeOut(true) }
    }
    private val sharing = mutableSetOf<Long>()
    @Volatile private var shareStatus = "Выберите тайтл выше. Передача страниц при чтении, предзагрузке и скачивании. Только с правом распространения."
    private fun shareScope(): String? {
        val re = remanga.cacheIdentity() ?: return null
        val ex = account.shareKey() ?: return null
        return ex + "." + re.joinToString("") { "%02x".format(it) }
    }

    private fun offerChapter(dir: String, chapter: Long, data: JSONObject, scope: String) {
        val title = (data.optJSONObject("title")?.text("id") ?: data.text("title").ifEmpty { data.text("title_id") })
            .toLongOrNull() ?: return
        val permission = "$scope.$title"
        val owner = account.cacheIdentity ?: return
        fun allowed() = enabled && owner === account.cacheIdentity && scope == shareScope() &&
            sharePrefs.getString(permission, "") == dir
        if (!allowed() || data.opt("is_paid") != true || data.opt("is_bought") != true) return
        val done = "sent.$title.$chapter"
        if (sharePrefs.getBoolean(done, false) || !synchronized(sharing) { sharing.add(chapter) }) return
        try {
            shareWorker.execute {
                try {
                    if (!allowed()) return@execute
                    val content = exportChapter(data, chapter, title) ?: run {
                        shareStatus = "Пропуск · не удалось безопасно проверить страницы"
                        return@execute
                    }
                    val history = reader.history(dir)
                    if (!missingChapter(history, chapter)) {
                        shareStatus = "Пропуск · глава уже есть или список неполный"
                        return@execute
                    }
                    if (!account.verified) account.checkLogin()
                    if (!allowed() || !account.verified) return@execute
                    account.upload(owner, content)
                    sharePrefs.edit().putBoolean(done, true).commit()
                    shareStatus = "ExManga приняла главу · ID $chapter"
                } catch (_: Exception) {
                    shareStatus = "Нет подтверждения. При следующем открытии проверим список."
                } finally {
                    synchronized(sharing) { sharing.remove(chapter) }
                }
            }
        } catch (_: Exception) {
            synchronized(sharing) { sharing.remove(chapter) }
            shareStatus = "Очередь занята. Откройте главу позже."
        }
    }

    private fun shareSettings(screen: PreferenceScreen) {
        screen.addPreference(ListPreference(screen.context).apply {
            key = "ex_contribute"
            title = "Автоотправка страниц в ExManga"
            summary = shareStatus
            entries = arrayOf<CharSequence>("Отмена", "Разрешаю распространение · включить для выбранного тайтла",
                "Выключить для выбранного тайтла", "Отключить для всех тайтлов")
            entryValues = arrayOf<CharSequence>("", "allow", "stop", "clear")
            setDefaultValue("")
            setOnPreferenceChangeListener { _, value ->
                val selected = actions.selectedBook()
                val scope = shareScope()
                shareStatus = when {
                    value == "clear" -> {
                        val edit = sharePrefs.edit()
                        sharePrefs.all.keys.filterNot { it.startsWith("sent.") }.forEach { edit.remove(it) }
                        if (edit.commit()) "Автоотправка отключена" else "Ошибка сохранения"
                    }
                    value != "allow" && value != "stop" -> shareStatus
                    selected == null -> "Сначала выберите тайтл ReManga выше"
                    scope == null || !enabled -> "Войдите в ExManga и ReManga"
                    else -> {
                        val k = "$scope.${selected.first}"
                        val edit = sharePrefs.edit()
                        if (value == "allow") edit.putString(k, selected.second) else edit.remove(k)
                        if (!edit.commit()) "Ошибка сохранения"
                        else if (value == "allow") "Включено · ${selected.third}" else "Отключено · ${selected.third}"
                    }
                }
                summary = shareStatus
                false
            }
        })
    }

    private val reader = Reader(::re) { account.get(it) }

    private fun manga(o: JSONObject) = SManga.create().apply {
        url = titlePath(o.getString("dir"))
        title = listOf("main_name","rus_name","name","secondary_name","dir").map(o::text).first { it.isNotEmpty() }
        thumbnail_url = cover((o.optJSONObject("cover") ?: o.optJSONObject("img"))?.text("mid").orEmpty())
        description = cleanSynopsis(o.text("description"))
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

    private val actions by lazy { ReMangaActions(remanga) {
        for (slot in slots) synchronized(slot) { slot.value = null }
    } }
    private val catalogOptions by lazy {
        CatalogOptions({ prefs.getString("public_options_v1", null) },
            { prefs.edit().putString("public_options_v1", it).apply() }, remanga::publicOptions)
    }
    override fun getFilterList() = catalogFilters(catalogOptions.current(), remanga.optionalShelves(remanga.cacheIdentity()))

    // Kuchie supplies one flat grid. Insert one short, grouped preview only
    // in Popular and keep the original locators for the library and details.
    private class Preview(val owner: List<Byte>, val urls: Set<String>)
    @Volatile private var preview: Preview? = null

    private fun bookmarked(identity: List<Byte>): List<SManga> {
        val sections = remanga.optionalShelves(identity)
        if (sections.isEmpty()) return emptyList()
        val url = "$API/search/catalog/".toHttpUrl().newBuilder()
            .addQueryParameter("page", "1").addQueryParameter("count", "12")
            .addQueryParameter("ordering", "-chapter_date")
        for (section in sections) url.addQueryParameter("bookmarks", section.id.toString())
        val data = remanga.personalCatalog(url.build(), identity)
        val groups = data.getJSONArray("results").objects().filter { it.text("dir").isNotEmpty() }
            .groupBy { it.optLong("bookmark_type", -1) }
        return sections.flatMap { section ->
            groups[section.id].orEmpty().map { row ->
                manga(row).apply { title = "[${section.name}] $title" }
            }
        }.distinctBy { it.url }.take(12)
    }

    override suspend fun getPopularManga(page: Int) = withContext(Dispatchers.IO) {
        val regular = listing(page, "", "-score")
        val owner = remanga.cacheIdentity()
        if (owner == null || !prefs.getBoolean("re_preview", true)) {
            preview = null
            return@withContext regular
        }
        if (page == 1) {
            val first = try {
                bookmarked(owner)
            } catch (_: IOException) {
                emptyList()
            } catch (_: org.json.JSONException) {
                emptyList()
            }
            if (owner != remanga.cacheIdentity()) return@withContext regular
            preview = Preview(owner, first.map { it.url }.toSet())
            MangasPage((first + regular.mangas).distinctBy { it.url }, regular.hasNextPage)
        } else {
            val seen = preview?.takeIf { it.owner == owner }?.urls.orEmpty()
            MangasPage(regular.mangas.filterNot { it.url in seen }, regular.hasNextPage)
        }
    }

    override suspend fun getLatestUpdates(page: Int) = listing(page,"","-chapter_date")
    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$API/search/catalog/".toHttpUrl().newBuilder()
        val identity = remanga.cacheIdentity()
        val filtered = withContext(Dispatchers.IO) { filters.catalogQuery(url, remanga, identity) }
        val input = query.trim()
        if (input.startsWith("$SITE/manga/")) {
            val dir = input.toHttpUrl().pathSegments[1]
            val item = SManga.create().apply {
                this.url = titlePath(dir)
                title = dir.replace('-', ' ')
            }
            return MangasPage(if (page == 1) listOf(item) else emptyList(), false)
        }
        if (filtered) return withContext(Dispatchers.IO) {
            url.addQueryParameter("count", "30").addQueryParameter("page", page.toString())
            if (input.isNotEmpty()) url.addQueryParameter("search", input)
            val target = url.build()
            val data = if (target.queryParameter("bookmarks") != null || target.queryParameter("exclude_bookmarks") != null)
                remanga.personalCatalog(target, identity) else re(target.toString())
            val rows = data.getJSONArray("results").objects()
            MangasPage(rows.map(::manga), rows.isNotEmpty() && !data.isNull("next"))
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

    // Kuchie can request details and chapters separately, in either order. Pair only
    // complementary calls. The next request of the same kind always goes online.
    private data class Snapshot(
        val title: JSONObject?, val entries: List<Entry>, val loginError: LoginRequired?, val exFailed: Boolean,
    )
    private data class Key(
        val dir: String, val all: Boolean, val ex: Boolean, val web: List<Byte>?, val accountId: Any?,
    )
    private class Slot {
        var key: Key? = null
        var chapters = false
        var created = 0L
        var value: Snapshot? = null
    }
    private val slots = Array(8) { Slot() }

    private fun load(dir: String, all: Boolean, useEx: Boolean, details: Boolean, chapters: Boolean): Snapshot {
        val slot = slots[dir.hashCode() and (slots.size - 1)]
        return synchronized(slot) {
            fun identity() = Key(dir, all, useEx, remanga.cacheIdentity(), if (useEx) account.cacheIdentity else null)
            val key = identity()
            val old = slot.value
            slot.value = null
            if (old != null && details != chapters && chapters != slot.chapters && slot.key == key &&
                System.nanoTime() - slot.created in 0..6_000_000_000L) return@synchronized old
            val url = "$API/titles/".toHttpUrl().newBuilder().addPathSegment(dir).addPathSegment("").build()
            var login: LoginRequired? = null
            val data = try {
                re(url.toString())
            } catch (e: LoginRequired) {
                if (!useEx) throw e
                login = e
                null
            }
            var failed = false
            val fallback = JSONObject().put("dir", dir)
            val entries = try {
                reader.entries(data ?: fallback, all, useEx) { failed = true }
            } catch (e: LoginRequired) {
                if (!useEx) throw e
                login = e
                reader.entries(fallback, false, true)
            } catch (e: Exception) {
                // A failed chapter request must not blank out usable title details.
                if (chapters || (e !is IOException && e !is org.json.JSONException)) throw e
                failed = true
                emptyList()
            }
            val result = Snapshot(data, entries, login, failed)
            if (details != chapters && !failed && login == null && identity() == key) {
                slot.key = key
                slot.value = result
                slot.created = System.nanoTime()
                slot.chapters = chapters
            }
            result
        }
    }

    override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean,
        fetchChapters: Boolean): SMangaUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchChapters) return@withContext SMangaUpdate(manga, chapters)
        val dir = getMangaUrl(manga).toHttpUrl().pathSegments.last()
        val all = prefs.getBoolean("all", false)
        val view = paidView
        val hide = view == PaidView.HIDE
        // A guest cannot use the advertised ExManga copies. In hide mode
        // don't make a second network request that can stall a refresh.
        val useEx = enabled && (!hide || account.hasSession)
        val identity = remanga.cacheIdentity()
        val (data, raw, loginError, exFailed) = load(dir, all, useEx, fetchDetails, fetchChapters)
        val info = if (fetchDetails && data != null) manga(data).apply { initialized = true } else manga
        val now = System.currentTimeMillis()
        val showRead = prefs.getBoolean("re_marks", true)
        val entries = if (showRead) raw else raw.map { if (it.viewed) it.copy(viewed = false) else it }
        // ExManga can advertise chapters to guests without returning any pages.
        val signedEx = useEx && account.verified
        val visible = if (!hide) entries else entries.filter {
            if (it.external) signedEx else it.paywall == null
        }
        if (fetchDetails) {
            if (data != null && loginError == null) actions.remember(data.optLong("id"), info.title, raw, identity, data.text("dir"))
            val original = if (loginError != null) "Откройте WebView, войдите на ReManga и нажмите ⋯ → Обновить."
                else info.description
            val showBuy = !hide && prefs.getBoolean("buy_links", true)
            val buyExternal = prefs.getBoolean("buy_ex", true)
            val offers = if (showBuy) reader.offers(entries.filter { buyExternal || !it.external }) else emptyMap()
            // Never reuse a balance from a cached description or an earlier profile check.
            val balance = if (prefs.getBoolean("card_balance", true)) remanga.titleBalance() else null
            info.description = cardDescription(original, dir, entries,
                prefs.getBoolean("card_help", true), all, prefs.getBoolean("card_summary", true),
                showBuy, useEx, exFailed, loginError != null, now,
                guest = useEx && !account.hasSession, buyExternal = buyExternal, offers = offers, balance = balance,
                allHidden = entries.isNotEmpty() && visible.isEmpty(),
                volumeGuide = prefs.getBoolean("volume_guide", true), hideLocked = hide,
                shelf = if (showRead && identity != null && (data?.optLong("bookmark_type") ?: 0) > 0)
                    remanga.cachedShelf(data!!.optLong("bookmark_type"))?.let { name ->
                        "Закладки · " + name.filter { it.isLetterOrDigit() || it in " .,-" }.take(45)
                    } ?: "В закладках ReManga" else null)
        }
        val showExDate = prefs.getBoolean("ex_date", true)
        val showVolume = prefs.getBoolean("show_volume", true)
        val list = if (!fetchChapters) chapters else {
            if (entries.isEmpty()) loginError?.let { throw it }
            visible.map { e ->
                SChapter.create().apply {
                    // Kuchie hashes the URL *without* the bridge memo for reading progress.
                    this.url = "${manga.url}/${e.id}"
                    if (e.exId != null) memo = buildJsonObject {
                        put("exId", e.exId)
                        put("onlyEx", e.paywall == null)
                    }
                    name = e.label(view, showExDate, now, showVolume)
                    chapter_number = e.number.replace(',', '.').toFloatOrNull() ?: -1f
                    scanlator = e.group
                    date_upload = e.date
                }
            }
        }
        SMangaUpdate(info,list)
    }

    // A grant belongs to one successful page response, not a catalog row.
    private class Grant(val chapter: Long, val owner: List<Byte>)
    private val grants = linkedMapOf<String, Grant>()
    private val autoRead get() = prefs.getBoolean("re_auto_read", false)
    private fun grant(id: Long, owner: List<Byte>): String = synchronized(grants) {
        while (grants.size >= 64) grants.remove(grants.keys.first())
        val key = "/kuchie-read/" + java.util.UUID.randomUUID()
        grants[key] = Grant(id, owner)
        key
    }

    override suspend fun getPageList(chapter: SChapter) = withContext(Dispatchers.IO) {
        if (chapter.url.startsWith("/kuchie-read/")) {
            val item = synchronized(grants) { grants.remove(chapter.url) }
            if (item != null && autoRead && item.owner == remanga.cacheIdentity()) {
                remanga.save(item.owner, SiteChange.Read(listOf(item.chapter)))
                for (slot in slots) synchronized(slot) { slot.value = null }
            }
            return@withContext emptyList<Page>()
        }
        val path = chapter.url.substringBefore('#')
        val id = path.substringAfterLast('/').toLong()
        val dir = if (path.startsWith("/manga/")) (SITE + path).toHttpUrl().pathSegments
            .takeIf { it.size == 3 && it.first() == "manga" }?.get(1) else null
        val route = chapter.url.substringAfter('#', "")
        val exId = when {
            route == "exmanga" -> id
            route.startsWith("exmanga:") -> route.substringAfter(':').toLong()
            else -> chapter.memo["exId"]?.jsonPrimitive?.longOrNull
        }
        val onlyEx = chapter.memo["onlyEx"]?.jsonPrimitive?.booleanOrNull ?: (chapter.scanlator == "ExManga")
        val checkRe = prefs.getBoolean("check_purchase", true) && !onlyEx
        val owner = if (autoRead) remanga.cacheIdentity() else null
        var official: Long? = null
        val scope = if (enabled && dir != null && account.hasSession) shareScope() else null
        val urls = reader.pages(id, enabled, exId, checkRe, prefs.getBoolean("buy_links", true),
            matched = exId != null && !onlyEx, dir = dir, loaded = { data ->
                if (scope != null && dir != null) offerChapter(dir, id, data, scope)
            }) { official = it }
        val marker = if (owner != null && owner == remanga.cacheIdentity() && autoRead)
            official?.let { grant(it, owner) }.orEmpty() else ""
        urls.mapIndexed { i,url -> Page(i, if (i == 0) marker else "", url) }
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
                    if (k == "ex" && !v) account.signOut()
                    if (k == REMEMBER_EX) account.updatePersistence()
                    if (k == RE_WEB || k == "re_auto_read") synchronized(grants) { grants.clear() }
                    if (k == RE_WEB) { remanga.resetCheck(); actions.resetSession() }
                    if (k == "ex" || k == RE_WEB || k == REMEMBER_EX) refreshLogin?.invoke()
                    true
                }
            })
        }
        toggle("ex", "Подключить ExManga", "Добавлять главы из ExManga. Отключение удалит вход.")
        // Kuchie supplies an Application, with no Activity to host Android dialogs.
        if (ctx is Application) {
            toggle(REMEMBER_EX, "Запоминать вход ExManga", "На этом устройстве, без пароля.")
            val refreshEx = setupKuchieLogin(screen)
            toggle(RE_WEB, "Сеанс ReManga", "Войдите через WebView в карточке. Выключите для гостевого режима.")
            // Kuchie implements a subset of AndroidX. Returning false turns the
            // checkbox into an action and leaves it ready for the next check.
            val check = CheckBoxPreference(ctx)
            fun refreshRe() {
                val message = remanga.status()
                check.title = remanga.balance()?.let { "Баланс ReManga · ${coins(it)}" }
                    ?: "Проверить вход и баланс ReManga"
                check.summary = message
            }
            check.key = RE_CHECK
            check.setDefaultValue(false)
            check.setOnPreferenceChangeListener { _, _ ->
                remanga.resetShelves()
                remanga.checkLogin()
                refreshRe()
                false
            }
            screen.addPreference(check)
            refreshRe()
            toggle("card_balance", "Баланс в карточке", "Первая строка под WebView. Сумма видна до обновления тайтла.")
            toggle("re_preview", "Закладки в начале каталога", "До 12 обновлённых тайтлов по разделам ReManga. Все закладки доступны в фильтрах.")
            toggle("re_marks", "Отметки ReManga", "Прочитанные главы и закладка сайта в карточке. Обновите тайтл.")
            toggle("re_auto_read", "Автоотметка на ReManga", "Только в сборке Kuchie с поддержкой дочитывания. Только онлайн-главы с ReManga.", false)
            actions.settings(screen)
            shareSettings(screen)
            refreshLogin = { refreshEx(); refreshRe() }
        }
        screen.addPreference(ListPreference(ctx).apply {
            key = "paid_view"
            title = "Платные главы ReManga"
            val choices = PaidView.values().map { it.label }.toTypedArray<CharSequence>()
            entries = choices
            entryValues = choices
            setDefaultValue(PaidView.BOTH.label)
            setOnPreferenceChangeListener { _, value ->
                prefs.edit().putString("paid_view", value.toString()).apply()
                true
            }
        })
        toggle("show_volume", "Номера томов в списке", "Том 12 · Глава 36. После изменения обновите тайтл.")
        toggle("volume_guide", "Переходы по томам", "Диапазоны глав и ссылки на начало томов в описании.")
        toggle("card_summary", "Сводка в карточке", "Главы обоих источников и дата открытия на ReManga.")
        toggle("buy_links", "«Купить» в описании", "Нажмите главу или том для перехода на ReManga.")
        toggle("buy_ex", "Ссылки для глав [ExManga]", "Показывать покупку на ReManga и для этих глав.")
        toggle("ex_date", "Сроки у глав [ExManga]", "Показывать дату ReManga в списке глав.")
        toggle("check_purchase", "Сначала проверить ReManga", "Если первый источник не отдаёт страницы, проверим второй.")
        toggle("all", "Все переводы", "Выключено — только ваша или первая ветка.", false)
        if (ctx is Application) {
            toggle("card_help", "Подсказка в карточке", "Путь к настройкам. Для применения нажмите ⋯ → Обновить.")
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
                account.signOut()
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
        val verify = CheckBoxPreference(ctx)
        fun refresh() {
            emailField.summary = account.emailHint()
            passwordField.title = account.loginTitle()
            passwordField.summary = account.status()
            verify.summary = account.checkHint()
        }
        screen.addPreference(emailField.apply {
            key = "ex_email"
            title = "1. Почта ExManga"
            setDefaultValue("")
            setOnPreferenceChangeListener { _, value ->
                account.setEmail(value.toString())
                refresh()
                false
            }
        })
        screen.addPreference(passwordField.apply {
            key = "ex_password"
            dialogTitle = "Войти в ExManga"
            dialogMessage = "Kuchie показывает пароль при вводе. Он отправится на exmanga.org и не сохранится. " +
                "Сеанс сохраняется, если включено «Запоминать вход ExManga»."
            setDefaultValue("")
            setOnPreferenceChangeListener { _, value ->
                account.login(value as String)
                refresh()
                false
            }
        })
        verify.key = "ex_check"
        verify.title = "Проверить вход ExManga"
        verify.setDefaultValue(false)
        verify.setOnPreferenceChangeListener { _, _ ->
            account.checkLogin()
            refresh()
            false
        }
        screen.addPreference(verify)
        screen.addPreference(CheckBoxPreference(ctx).apply {
            key = "ex_logout"
            title = "Выйти из ExManga"
            summary = "Удалить сеанс на этом устройстве. Вход в ReManga останется."
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, _ ->
                account.signOut()
                refresh()
                false
            }
        })
        refresh()
        return ::refresh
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
                val app = ctx.applicationContext
                kotlin.concurrent.thread {
                    val ok = account.login(password, address, persist = false)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        Toast.makeText(app, if (ok) "Вход выполнен" else "Не удалось войти в ExManga", Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }
}
