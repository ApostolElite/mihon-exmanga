package eu.kanade.tachiyomi.extension.ru.exmanga

import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import java.io.IOException
import java.util.UUID

internal data class Shelf(val id: Long, val name: String)
internal sealed class SiteChange {
    class Bookmark(val title: Long, val shelf: Shelf) : SiteChange()
    class Read(val ids: List<Long>) : SiteChange()
}

private data class Target(val id: Long, val title: String, val chapters: List<Entry>, val dir: String)
private data class Pending(val change: SiteChange, val preview: String, val code: String = UUID.randomUUID().toString())

// The source receives no event for adding a favorite or finishing a chapter.
// Use explicit settings actions. Page prefetch and downloads must never write.
internal class ReMangaActions(private val client: ReMangaClient, private val invalidate: () -> Unit) {
    private var owner: List<Byte>? = null
    private val recent = linkedMapOf<Long, Target>()
    private var selected: Target? = null
    private var shelves = emptyList<Shelf>()
    private var pending: Pending? = null
    private var message = ""

    @Synchronized fun resetSession() = session()

    private fun session() {
        val current = client.cacheIdentity()
        if (owner == current) return
        owner = current
        recent.clear()
        selected = null
        pending = null
        shelves = emptyList()
        message = ""
    }

    @Synchronized fun remember(id: Long, title: String, rows: List<Entry>, identity: List<Byte>?, dir: String) {
        session()
        if (owner == null || owner != identity || id <= 0) return
        recent.remove(id)
        recent[id] = Target(id, title, rows.filter { it.branchId > 0 && it.id > 0 }, dir)
        if (recent.size > 6) recent.remove(recent.keys.first())
    }

    // Resolve only exact numbers on ReManga. Never send ExManga-only IDs.
    private fun read(target: Target, input: String): Pending {
        val numbers = linkedSetOf<String>()
        val invalid = "Введите номера через запятую, например 2, 4-6, 8.5. До 100 глав за раз."
        if (input.length > 500) throw IOException(invalid)
        for (part in input.split(',')) {
            val value = part.trim().replace('–', '-')
            if (value.matches(Regex("[0-9]{1,6}([.][0-9]{1,4})?"))) numbers.add(value)
            else {
                val range = Regex("([0-9]{1,6}) *- *([0-9]{1,6})").matchEntire(value) ?: throw IOException(invalid)
                val from = range.groupValues[1].toInt()
                val to = range.groupValues[2].toInt()
                if (to - from !in 0..99) throw IOException(invalid)
                for (n in from..to) numbers.add(n.toString())
            }
            if (numbers.size > 100) throw IOException(invalid)
        }
        val grouped = target.chapters.groupBy { it.number.replace(',', '.').toDoubleOrNull() }
        val rows = numbers.map { number ->
            val matches = grouped[number.toDouble()].orEmpty()
            if (matches.isEmpty()) throw IOException("Глава $number не найдена на ReManga. Проверьте номер.")
            matches.singleOrNull() ?: throw IOException("У главы $number несколько версий. Отключите «Все переводы» и обновите тайтл.")
        }.distinctBy { it.id }.filterNot { it.viewed }
        if (rows.isEmpty()) throw IOException("Эти главы уже прочитаны на ReManga.")
        val preview = rows.joinToString(", ") { it.number }
        return Pending(SiteChange.Read(rows.map { it.id }), "Прочитано (${rows.size}) · $preview")
    }

    @Synchronized fun selectedBook(): Triple<Long,String,String>? { session(); return selected?.takeIf { it.dir.isNotBlank() }?.let { Triple(it.id,it.dir,it.title) } }

    @Synchronized fun settings(screen: PreferenceScreen) {
        session()
        val target = ListPreference(screen.context)
        val shelf = ListPreference(screen.context)
        val chapters = EditTextPreference(screen.context)
        val send = ListPreference(screen.context)
        fun choices(field: ListPreference, label: String, options: List<Pair<String, String>>) {
            field.entries = (listOf(label) + options.map { it.second }).toTypedArray<CharSequence>()
            field.entryValues = (listOf("") + options.map { it.first }).toTypedArray<CharSequence>()
            field.setDefaultValue("")
        }
        fun refresh() {
            val hint = when {
                owner == null -> "Войдите на ReManga через WebView"
                recent.isEmpty() -> "Сначала обновите тайтл через ⋯ → Обновить"
                else -> "Выберите тайтл из недавно открытых"
            }
            target.title = "ReManga · " + (selected?.title ?: hint)
            choices(target, "Отменить выбор", recent.values.reversed().map { it.id.toString() to it.title })
            shelf.title = "Закладки ReManga · выбрать раздел"
            choices(shelf, "Выберите раздел", shelves.map { it.id.toString() to it.name })
            chapters.title = "Отметить главы прочитанными на ReManga"
            chapters.dialogTitle = "Номера глав · " + (selected?.title ?: "Сначала выберите тайтл")
            chapters.dialogMessage = "Например 1-5, 7, 8.5. Диапазон включает только целые номера. Затем подтвердите отправку."
            chapters.summary = "Введите номера, затем подтвердите отправку ниже."
            send.title = pending?.let { "Подтвердить · ${it.preview}" } ?: message.ifBlank { "Отправка на ReManga" }
            choices(send, "Отмена", listOfNotNull(pending?.let { it.code to "Отправить · ${selected?.title} · ${it.preview}" }))
        }
        fun handle(block: () -> Unit): Boolean = synchronized(this) {
            session()
            try {
                if (owner == null) throw IOException("Войдите на ReManga через WebView.")
                block()
            } catch (e: IOException) {
                pending = null
                message = if (e.javaClass == IOException::class.java || e is LoginRequired)
                    e.message.orEmpty().take(180) else "Ошибка сети. Проверьте результат на ReManga."
            } catch (_: org.json.JSONException) {
                pending = null
                message = "Ответ не распознан. Проверьте результат на ReManga."
            }
            refresh()
            false
        }
        fun selection() = selected ?: throw IOException("Сначала выберите тайтл в настройках ReManga.")
        target.key = "re_title"
        target.setOnPreferenceChangeListener { _, value -> handle {
            pending = null
            message = ""
            selected = recent[value.toString().toLongOrNull()]
            shelves = emptyList()
            if (selected != null) shelves = client.shelves(owner)
        } }
        shelf.key = "re_shelf"
        shelf.setOnPreferenceChangeListener { _, value -> handle {
            val book = selection()
            val item = shelves.singleOrNull { it.id.toString() == value }
            pending = item?.let { Pending(SiteChange.Bookmark(book.id, it), "В закладки · ${it.name}") }
        } }
        chapters.key = "re_read"
        chapters.setDefaultValue("")
        chapters.setOnPreferenceChangeListener { _, value -> handle {
            pending = read(selection(), value.toString())
        } }
        send.key = "re_send"
        send.setOnPreferenceChangeListener { _, value -> handle {
            val action = pending
            pending = null
            if (action == null || action.code != value.toString()) {
                message = "Отправка отменена"
            } else {
                client.save(owner!!, action.change)
                val change = action.change
                if (change is SiteChange.Read) {
                    val book = selection()
                    val updated = book.copy(chapters = book.chapters.map {
                        if (it.id in change.ids) it.copy(viewed = true) else it
                    })
                    selected = updated
                    recent[book.id] = updated
                }
                invalidate()
                message = "ReManga приняла изменение · обновите тайтл"
            }
        } }
        refresh()
        screen.addPreference(target)
        screen.addPreference(shelf)
        screen.addPreference(chapters)
        screen.addPreference(send)
    }
}
