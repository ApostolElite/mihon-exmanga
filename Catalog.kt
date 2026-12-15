package eu.kanade.tachiyomi.extension.ru.exmanga

import android.content.SharedPreferences
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import okhttp3.HttpUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

private class Library : Filter.Select<String>("Закладки ReManga", arrayOf("Весь каталог", "Только мои", "Исключить мои"))
private class BookmarkSection(val sections: List<Shelf>) : Filter.Select<String>("Раздел закладок ReManga",
    (listOf("Все разделы") + sections.map { it.name }).toTypedArray())
// Smaller independent Flutter tiles avoid mounting every category at once.
private fun categoryGroups(rows: Map<String, Int>): Array<Filter<*>> {
    val groups = List(4) { linkedMapOf<String, Int>() }
    for ((name, id) in rows) {
        val index = when (name.first().uppercaseChar()) {
            in 'А'..'В' -> 0
            in 'Г'..'К', 'Ё' -> 1
            in 'Л'..'П' -> 2
            else -> 3
        }
        groups[index][name] = id
    }
    return groups.mapIndexed { i, group ->
        Choice("categories", "Категории · " + listOf("А–В", "Г–К", "Л–П", "Р–Я / другие")[i], group)
    }.toTypedArray()
}

private val orders = listOf("score", "chapter_date", "id", "rating", "count_chapters", "count_rating", "votes", "views")
private class Order : Filter.Select<String>("Сортировка", arrayOf("По популярности", "По дате обновления",
    "По новизне", "По оценке", "По числу глав", "По числу оценок", "По лайкам", "По просмотрам"))
private class Asc : Filter.CheckBox("По возрастанию")
private class Updated : Filter.Select<String>("Новая глава", arrayOf("За всё время", "За сутки", "За неделю", "За 30 дней", "За 90 дней"))
private class Bound(val field: String, name: String, val max: Int) : Filter.Text(name)
private class Loose(val field: String, name: String) : Filter.CheckBox(name, true)
private class Option(name: String, val id: Int) : Filter.TriState(name)
private class Check(name: String, val id: Int) : Filter.CheckBox(name)
private class Choice(val field: String, name: String, rows: Map<String, Int>) :
    Filter.Group<Option>(name, rows.map { Option(it.key, it.value) })
private class Multiple(val field: String, name: String, rows: Map<String, Int>) :
    Filter.Group<Check>(name, rows.map { Check(it.key, it.value) })

// ReManga /catalog options, including the site's subset of active tags.
// Ignore-state tristates must be inside a group to render in Kuchie.
internal fun catalogFilters(sections: List<Shelf> = emptyList(),
    taxonomy: CatalogTaxonomy = CatalogTaxonomy.SEED) = FilterList(
    Library(), BookmarkSection(sections),
    Order(), Asc(), Updated(),
    Choice("types", "Тип", mapOf(
        "Манга" to 1, "Манхва" to 2, "Маньхуа" to 3,
        "Западный комикс" to 4, "Рукомикс" to 5, "Индонезийский комикс" to 6,
        "Другое" to 7, "Оригиналы" to 22,
    )),
    Multiple("status", "Статус тайтла", mapOf(
        "Анонс" to 5, "Закончен" to 1, "Заморожен" to 3,
        "Лицензировано" to 6, "Продолжается" to 2,
    )),
    Multiple("translate_status", "Статус перевода", mapOf(
        "Закончен" to 1, "Заморожен" to 3, "Не переводится (лицензировано)" to 5,
        "Нет переводчика" to 4, "Продолжается" to 2,
    )),
    Multiple("age_limit", "Возраст", mapOf(
        "Для всех" to 0, "16+" to 1, "18+" to 2,
    )),
    Choice("genres", "Жанры", taxonomy.genres),
    *categoryGroups(taxonomy.categories),
    Loose("genres", "Достаточно одного жанра"), Loose("categories", "Достаточно одной категории"),
    Bound("count_chapters_gte", "Глав от", 100000), Bound("count_chapters_lte", "Глав до", 100000),
    Bound("rating_gte", "Рейтинг от", 10), Bound("rating_lte", "Рейтинг до", 10),
    Bound("issue_year_gte", "Год от", 9999), Bound("issue_year_lte", "Год до", 9999),
)

internal fun FilterList.catalogQuery(url: HttpUrl.Builder, client: ReMangaClient, identity: List<Byte>?): Boolean {
    val params = mutableListOf<Pair<String, String>>()
    val bounds = mutableMapOf<String, Double>()
    val loose = mutableListOf<String>()
    var library = 0
    var section: Shelf? = null
    var order = 0
    var asc = false
    for (f in this) when (f) {
        is Library -> library = f.state
        is BookmarkSection -> if (f.state > 0) {
            section = f.sections.getOrNull(f.state - 1)
                ?: throw IOException("Раздел изменился. Откройте фильтры заново.")
        }
        is Order -> order = f.state
        is Asc -> asc = f.state
        is Updated -> if (f.state in 1..4) {
            val days = listOf(0L, 1L, 7L, 30L, 90L)[f.state]
            params += "last_chapter_uploaded_gte" to LocalDate.now(ZoneId.of("Europe/Moscow")).minusDays(days).toString()
        }
        is Choice -> for (item in f.state) when (item.state) {
            1 -> params += f.field to item.id.toString()
            2 -> params += "exclude_${f.field}" to item.id.toString()
        }
        is Multiple -> f.state.filter { it.state }.forEach { params += f.field to it.id.toString() }
        is Loose -> if (f.state) loose += f.field
        is Bound -> if (f.state.isNotBlank()) {
            val raw = f.state.trim().replace(',', '.')
            if (!raw.matches(if (f.max == 10) Regex("[0-9]{1,2}([.][0-9])?") else Regex("[0-9]{1,6}")) ||
                raw.toDouble() > f.max) throw IOException("Проверьте поле «${f.name}». Максимум ${f.max}.")
            bounds[f.field] = raw.toDouble()
            params += f.field to raw
        }
        else -> Unit
    }
    for ((field, min) in bounds) if (field.endsWith("_gte") &&
        min > (bounds[field.removeSuffix("_gte") + "_lte"] ?: Double.MAX_VALUE))
        throw IOException("Нижняя граница фильтра больше верхней.")
    for (field in loose) if (params.count { it.first == field } > 1) params += "unstrict_search_fields" to field
    for (key in listOf("genres", "categories", "exclude_genres", "exclude_categories"))
        if (params.count { it.first == key } > (if (key.endsWith("genres")) 5 else 3))
            throw IOException("В каждой группе можно выбрать до пяти жанров и до трёх категорий.")
    val personal = library != 0 || section != null
    val filtered = personal || params.isNotEmpty() || order != 0 || asc
    if (personal) {
        val sections = client.shelves(identity).filter { it.id > 0 }
        val selected = section
        val shelves = if (selected == null) sections else sections.filter { it.id == selected.id }
        if (shelves.isEmpty()) throw IOException("Нет доступных разделов закладок ReManga.")
        for (row in shelves) params += (if (library == 2) "exclude_bookmarks" else "bookmarks") to row.id.toString()
    }
    params += "ordering" to (if (asc) "" else "-") + (orders.getOrNull(order) ?: orders.first())
    for ((key, value) in params) url.addQueryParameter(key, value)
    return filtered
}

internal data class CatalogTaxonomy(val genres: Map<String, Int>, val categories: Map<String, Int>) {
    fun json() = JSONObject().put("genres", genres.jsonRows()).put("categories", categories.jsonRows())

    companion object {
        val SEED = CatalogTaxonomy(
            mapOf(
                "Боевые искусства" to 3, "Гарем" to 5, "Гендерная интрига" to 6,
                "Героическое фэнтези" to 7, "Детектив" to 8, "Дзёсэй" to 9,
                "Додзинси" to 10, "Драма" to 11, "История" to 13,
                "Киберпанк" to 14, "Кодомо" to 15, "Комедия" to 50,
                "Махо-сёдзё" to 17, "Меха" to 18, "Мистика" to 19,
                "Мурим" to 51, "Научная фантастика" to 20, "Повседневность" to 21,
                "Постапокалиптика" to 22, "Приключения" to 23, "Психология" to 24,
                "Романтика" to 25, "Сверхъестественное" to 27, "Сёдзё" to 28,
                "Сёдзё-ай" to 29, "Сёнэн" to 30, "Сёнэн-ай" to 31,
                "Спорт" to 32, "Студенты" to 242, "Сэйнэн" to 33,
                "Трагедия" to 34, "Триллер" to 35, "Ужасы" to 36,
                "Фантастика" to 37, "Фэнтези" to 38, "Школьники" to 39,
                "Экшен" to 2, "Элементы юмора" to 16, "Этти" to 40,
                "Юри" to 41, "Яой" to 43,
            ),
            mapOf(
                "Алхимия" to 47, "Амнезия" to 121, "Ангелы" to 48,
                "Аниме" to 127, "Антигерой" to 26, "Антиутопия" to 49,
                "Апокалипсис" to 50, "Аристократия" to 117, "Армия" to 51,
                "Артефакты" to 52, "Боги" to 45, "Бои на мечах" to 122,
                "Борьба за власть" to 54, "Будущее" to 55, "В цвете" to 6,
                "Веб" to 5, "Вестерн" to 56, "Видеоигры" to 35,
                "Владыка демонов" to 57, "Волшебные существа" to 59, "Воспоминания из другого мира" to 60,
                "Выживание" to 41, "ГГ женщина" to 63, "ГГ имба" to 110,
                "ГГ мужчина" to 64, "ГГ не человек" to 123, "Геймеры" to 61,
                "Гильдии" to 62, "Горничные" to 23, "Грузовик-сан" to 125,
                "Гяру" to 28, "Демоны" to 15, "Дружба" to 67,
                "Ёнкома" to 8, "Жестокий мир" to 69, "Животные компаньоны" to 70,
                "Зверолюди" to 19, "Зомби" to 14, "Игровые элементы" to 73,
                "Исекай" to 115, "Космос" to 76, "Криминал" to 36,
                "Кулинария" to 16, "Культивация" to 18, "Лоли" to 108,
                "Магическая академия" to 78, "Магия" to 22, "Медицина" to 17,
                "Месть" to 79, "Монстры" to 38, "Музыка" to 39,
                "Навыки" to 80, "Наёмники" to 81, "Насилие / жестокость" to 82,
                "Научпоп" to 824, "Нежить" to 83, "Ниндзя" to 30,
                "Обратный Гарем" to 40, "Офисные работники" to 31, "Пародия" to 85,
                "Подземелья" to 86, "Политика" to 87, "Полиция" to 32,
                "Путешествия во времени" to 43, "Разумные расы" to 88, "Ранги силы" to 68,
                "Реинкарнация" to 13, "Роботы" to 89, "Рыцари" to 90,
                "Самураи" to 33, "Сборник" to 10, "Сингл" to 11,
                "Система" to 91, "Скрытие личности" to 93, "Спасение мира" to 94,
                "Средневековье" to 25, "Стимпанк" to 92, "Супер герои" to 95,
                "Традиционные игры" to 34, "Тупой ГГ" to 109, "Умный ГГ" to 111,
                "Упоротость" to 124, "Управление территорией" to 114, "Учебное заведение" to 126,
                "Учитель / ученик" to 96, "Хикикомори" to 21, "Шантаж" to 99,
            ),
        )

        fun parse(source: JSONObject) = CatalogTaxonomy(
            source.getJSONArray("genres").taxonomyRows(5, 200),
            source.getJSONArray("categories").taxonomyRows(10, 300),
        )

        // This is the exact public metadata handed to the site's catalogue
        // controls, not the separate API list containing hundreds of hidden tags.
        fun fromCatalogFlight(flight: String): CatalogTaxonomy {
            val marker = "\"filtersOptions\":"
            val start = flight.indexOf(marker)
            if (start < 0) throw IOException("ReManga: справочник каталога не найден.")
            val value = JSONTokener(flight.substring(start + marker.length)).nextValue()
            return parse(value as? JSONObject ?: throw IOException("ReManga: неверный формат справочника."))
        }
    }
}

private fun Map<String, Int>.jsonRows() = JSONArray().also { out ->
    for ((name, id) in this) out.put(JSONObject().put("id", id).put("name", name))
}

private fun JSONArray.taxonomyRows(min: Int, max: Int): Map<String, Int> {
    if (length() !in min..max) throw IOException("ReManga: неверный размер справочника.")
    val result = linkedMapOf<String, Int>()
    val ids = mutableSetOf<Int>()
    for (i in 0 until length()) {
        val row = getJSONObject(i)
        val name = row.getString("name").trim()
        val id = row.getInt("id")
        if (name.length !in 1..160 || id <= 0 || !ids.add(id) ||
            result.put(name, id) != null)
            throw IOException("ReManga: неверная запись справочника.")
    }
    return result
}

private const val TAXONOMY_TTL = 7L * 24 * 60 * 60 * 1000
private const val TAXONOMY_RETRY = 6L * 60 * 60 * 1000

// Separate private public-data preferences, not part of the settings screen or
// the account session. Reads never wait for the network or for an in-flight fetch.
internal class CatalogTaxonomyCache(
    private val storage: SharedPreferences,
    private val fetch: () -> CatalogTaxonomy,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun current(): CatalogTaxonomy {
        val snapshot = runCatching {
            storage.getString("snapshot", null)?.let(::JSONObject)?.let(CatalogTaxonomy::parse)
        }.getOrNull()
        val time = now()
        val fetched = storage.getLong("fetched", 0)
        val lastAttempt = storage.getLong("last_attempt", 0)
        if ((snapshot == null || time - fetched !in 0 until TAXONOMY_TTL) &&
            (lastAttempt == 0L || time - lastAttempt !in 0 until TAXONOMY_RETRY)) {
            synchronized(refreshLock) {
                val last = storage.getLong("last_attempt", 0)
                if (!refreshing && (last == 0L || time - last !in 0 until TAXONOMY_RETRY)) {
                    refreshing = true
                    // Persist the failure backoff across app restarts.
                    storage.edit().putLong("last_attempt", time).apply()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            val fresh = fetch()
                            storage.edit().putString("snapshot", fresh.json().toString())
                                .putLong("fetched", now()).commit()
                        } catch (_: Exception) {
                            // Offline and broken responses leave the old data intact.
                        } finally {
                            synchronized(refreshLock) { refreshing = false }
                        }
                    }
                }
            }
        }
        return snapshot ?: CatalogTaxonomy.SEED
    }

    private companion object {
        val refreshLock = Any()
        var refreshing = false
    }
}
