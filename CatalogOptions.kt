package eu.kanade.tachiyomi.extension.ru.exmanga

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
internal typealias Options = Map<String, Map<String, Int>>

// The packaged values work on first use offline. The public form has a much
// smaller, curated subset than the general genres and categories endpoints.
private val defaults: Options = mapOf(
    "types" to mapOf(
        "Манга" to 1, "Манхва" to 2, "Маньхуа" to 3,
        "Западный комикс" to 4, "Рукомикс" to 5, "Индонезийский комикс" to 6,
        "Другое" to 7, "Оригиналы" to 22,
    ),
    "status" to mapOf(
        "Анонс" to 5, "Закончен" to 1, "Заморожен" to 3,
        "Лицензировано" to 6, "Продолжается" to 2,
    ),
    "translate_status" to mapOf(
        "Закончен" to 1, "Заморожен" to 3, "Не переводится (лицензировано)" to 5,
        "Нет переводчика" to 4, "Продолжается" to 2,
    ),
    "age_limit" to mapOf(
        "Для всех" to 0, "16+" to 1, "18+" to 2,
    ),
    "genres" to mapOf(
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
    "categories" to mapOf(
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

internal class CatalogOptions(
    private val restore: () -> String?,
    private val store: (String) -> Unit,
    private val download: () -> JSONObject,
) {
    private var options: Options = defaults
    private var updated = 0L
    private var attempted = 0L

    init {
        try {
            val saved = restore()?.let { JSONObject(it) }
            if (saved != null) {
                options = parse(saved)
                updated = saved.getLong("updated")
            }
        } catch (_: Exception) {
            // Recover a malformed or outdated snapshot on the next request.
        }
    }

    private fun parse(data: JSONObject): Options = defaults.keys.associateWith { key ->
        val array = data.getJSONArray(key)
        require(array.length() in 1..500)
        val rows = linkedMapOf<String, Int>()
        val ids = mutableSetOf<Int>()
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val name = item.text("name")
            val id = item.getInt("id")
            require(name.length in 1..120 && id >= 0 && ids.add(id) && name !in rows)
            rows[name] = id
        }
        rows
    }

    @Synchronized fun current(now: Long = System.currentTimeMillis()): Options {
        if (updated > 0 && now - updated in 0 until WEEK_MS) return options
        if (attempted > 0 && now - attempted in 0 until 3600000L) return options
        attempted = now
        try {
            val values = parse(download().getJSONObject("content"))
            val compact = JSONObject().put("updated", now)
            for ((key, group) in values) {
                val rows = JSONArray()
                for ((name, id) in group) rows.put(JSONObject().put("id", id).put("name", name))
                compact.put(key, rows)
            }
            store(compact.toString())
            options = values
            updated = now
        } catch (_: IOException) {
            // An offline refresh must not replace the last complete dictionary.
        } catch (_: org.json.JSONException) {
        } catch (_: IllegalArgumentException) {
        }
        return options
    }
}
