package eu.kanade.tachiyomi.extension.ru.exmanga

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import okhttp3.HttpUrl
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

internal class ExShelf : Filter.CheckBox("Мои закладки ExManga (нужен вход)")
private class Library : Filter.Select<String>("Закладки ReManga", arrayOf("Весь каталог", "Только мои", "Исключить мои"))
private class ShelfName : Filter.Text("Полка ReManga по названию")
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
internal fun catalogFilters() = FilterList(
    Library(), ShelfName(), ExShelf(),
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
    Choice("genres", "Жанры", mapOf(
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
    )),
    Choice("categories", "Категории", mapOf(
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
    )),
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
    var shelf = ""
    var order = 0
    var asc = false
    for (f in this) when (f) {
        is Library -> library = f.state
        is ShelfName -> shelf = f.state.trim()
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
    val personal = library != 0 || shelf.isNotEmpty()
    val filtered = personal || params.isNotEmpty() || order != 0 || asc
    if (any { it is ExShelf && it.state } && filtered)
        throw IOException("Фильтры ReManga не применяются к закладкам ExManga. Выберите один источник.")
    if (personal) {
        val shelves = client.shelves(identity).filter { shelf.isEmpty() || it.name.equals(shelf, true) }
        if (shelves.isEmpty()) throw IOException("Полка не найдена. Проверьте название в закладках ReManga.")
        for (row in shelves) params += (if (library == 2) "exclude_bookmarks" else "bookmarks") to row.id.toString()
    }
    params += "ordering" to (if (asc) "" else "-") + (orders.getOrNull(order) ?: orders.first())
    for ((key, value) in params) url.addQueryParameter(key, value)
    return filtered
}
