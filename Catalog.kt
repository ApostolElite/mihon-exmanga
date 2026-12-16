package eu.kanade.tachiyomi.extension.ru.exmanga

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import okhttp3.HttpUrl
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

private class Library(shelves: List<Shelf>) : Filter.Select<String>("Закладки ReManga",
    (listOf("Весь каталог", "Все мои закладки") + shelves.map { it.name }).toTypedArray()) {
    private val ids = shelves.map { it.id }
    fun chosen(): Long? = if (state < 2) null else ids.getOrNull(state - 2)
        ?: throw IOException("Обновите фильтры после смены аккаунта ReManga.")
}
private class ExcludeShelf : Filter.CheckBox("Исключить выбранные закладки")
private class Category(label: String, val exclude: Boolean, rows: Map<String, Int>) :
    Filter.Select<String>(label,
        (listOf("Не выбрана") + rows.keys).toTypedArray()) {
    private val ids = rows.values.toList()
    fun chosen(): Int = ids.getOrNull(state - 1) ?: throw IOException("Сбросьте фильтр категорий и выберите снова.")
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

// A large ExpansionTile can occupy several screens while it closes in
// Kuchie. Native select controls keep a fixed height and show the selection.
internal fun catalogFilters(options: Options, shelves: List<Shelf>): FilterList {
    val categories = options.getValue("categories")
    return FilterList(
        Library(shelves), ExcludeShelf(), Filter.Header("Фильтры каталога"),
        Order(), Asc(), Updated(),
        Choice("types", "Тип", options.getValue("types")),
        Multiple("status", "Статус тайтла", options.getValue("status")),
        Multiple("translate_status", "Статус перевода", options.getValue("translate_status")),
        Multiple("age_limit", "Возраст", options.getValue("age_limit")),
        Choice("genres", "Жанры", options.getValue("genres")),
        Filter.Header("Категории"),
        Category("Категория 1", false, categories),
        Category("Категория 2", false, categories),
        Category("Категория 3", false, categories),
        Category("Исключить категорию 1", true, categories),
        Category("Исключить категорию 2", true, categories),
        Category("Исключить категорию 3", true, categories),
        Loose("genres", "Достаточно одного жанра"), Loose("categories", "Достаточно одной категории"),
        Bound("count_chapters_gte", "Глав от", 100000), Bound("count_chapters_lte", "Глав до", 100000),
        Bound("rating_gte", "Рейтинг от", 10), Bound("rating_lte", "Рейтинг до", 10),
        Bound("issue_year_gte", "Год от", 9999), Bound("issue_year_lte", "Год до", 9999),
    )
}

internal fun FilterList.catalogQuery(url: HttpUrl.Builder, client: ReMangaClient, identity: List<Byte>?): Boolean {
    val params = mutableListOf<Pair<String, String>>()
    val bounds = mutableMapOf<String, Double>()
    val loose = mutableListOf<String>()
    var bookmarks = false
    var exclude = false
    var shelf: Long? = null
    val categories = linkedMapOf<Int, Boolean>()
    var order = 0
    var asc = false
    for (f in this) when (f) {
        is Library -> {
            bookmarks = f.state > 0
            shelf = f.chosen()
        }
        is ExcludeShelf -> exclude = f.state
        is Category -> if (f.state > 0) {
            val previous = categories.put(f.chosen(), f.exclude)
            if (previous != null && previous != f.exclude)
                throw IOException("Одна категория одновременно включена и исключена.")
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
    for ((id, excluded) in categories)
        params += (if (excluded) "exclude_categories" else "categories") to id.toString()
    for (field in loose) if (params.count { it.first == field } > 1) params += "unstrict_search_fields" to field
    for (key in listOf("genres", "categories", "exclude_genres", "exclude_categories"))
        if (params.count { it.first == key } > (if (key.endsWith("genres")) 5 else 3))
            throw IOException("В каждой группе можно выбрать до пяти жанров и до трёх категорий.")
    val personal = bookmarks || exclude
    val filtered = personal || params.isNotEmpty() || order != 0 || asc
    if (personal) {
        val shelves = client.shelves(identity).filter { shelf == null || it.id == shelf }
        if (shelves.isEmpty()) throw IOException("Нет разделов закладок. Проверьте вход на ReManga.")
        for (row in shelves) params += (if (exclude) "exclude_bookmarks" else "bookmarks") to row.id.toString()
    }
    params += "ordering" to (if (asc) "" else "-") + (orders.getOrNull(order) ?: orders.first())
    for ((key, value) in params) url.addQueryParameter(key, value)
    return filtered
}
