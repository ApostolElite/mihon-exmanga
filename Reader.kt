package eu.kanade.tachiyomi.extension.ru.exmanga

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal const val SITE = "https://remanga.org"
internal const val API = "https://api.remanga.org/api/v2"
internal const val EX = "https://exmanga.org/api"
internal fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()
internal fun JSONArray?.objects() = (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }
internal fun titlePath(dir: String): String {
    require(dir.isNotBlank() && dir != "." && dir != ".." && '/' !in dir && '\\' !in dir)
    return SITE.toHttpUrl().newBuilder().addPathSegment("manga").addPathSegment(dir).build().encodedPath
}
internal fun cover(raw: String): String? = when {
    raw.isBlank() -> null
    raw.startsWith("https://") -> raw
    raw.startsWith("/") -> SITE + raw
    raw.startsWith("media/") -> "$SITE/$raw"
    else -> "$SITE/media/$raw"
}
internal data class Entry(val id: Long, val number: String, val label: String, val group: String, val date: Long, val external: Boolean = false)
internal class Reader(val re: (String) -> JSONObject, val ex: (String) -> Any) {
    fun entries(title: JSONObject, all: Boolean, useEx: Boolean): List<Entry> {
        val branches = title.optJSONArray("branches").objects()
        val primary = branches.find { it.optBoolean("subscribed") } ?: branches.firstOrNull()
        if (primary == null && !useEx) throw IOException("Нет доступных веток перевода")
        val dir = title.getString("dir")
        val result = linkedMapOf<Long, Entry>()
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("Europe/Moscow")
        }
        val selected = if (all) branches else listOfNotNull(primary)
        val locked = linkedMapOf<Long, Entry>()
        for (branch in selected) {
            val branchId = branch.getLong("id")
            val team = branch.optJSONArray("publishers").objects().joinToString(", ") { it.text("name") }
            var page = 1
            val visited = hashSetOf<Int>()
            while (true) {
                if (page !in 1..1000 || !visited.add(page)) throw IOException("Ошибка пагинации ReManga")
                val data = re("$API/titles/chapters/?branch_id=$branchId&count=50&ordering=-index&page=$page")
                val rows = data.getJSONArray("results").objects()
                for (row in rows) {
                    val id = row.getLong("id")
                    val extra = row.optBoolean("is_paid") && !row.optBoolean("is_bought")
                    if (extra && !useEx) continue
                    val num = row.text("chapter").ifBlank { row.text("index") }
                    val label = listOf("Глава $num", row.text("name"), if (extra) "[ExManga]" else "")
                        .filter { it.isNotBlank() }.joinToString(" ")
                    val date = runCatching { fmt.parse(row.text("upload_date"))?.time }.getOrNull() ?: 0L
                    val target = if (extra) locked else result
                    target[id] = Entry(id, num, label, team.ifBlank { "Ветка $branchId" }, date, extra)
                }
                if (rows.isEmpty() || data.isNull("next")) break
                val next = data.text("next")
                page = next.toIntOrNull() ?: SITE.toHttpUrl().resolve(next)?.queryParameter("page")?.toIntOrNull()
                    ?: throw IOException("Неизвестный формат следующей страницы ReManga")
            }
        }
        if (useEx) {
            val url = "$EX/manga/history".toHttpUrl().newBuilder().addQueryParameter("dir", dir).build()
            val history = try {
                ex(url.toString()) as? JSONArray ?: throw IOException("ExManga: неверный формат списка глав")
            } catch (e: IOException) {
                if (result.isEmpty()) throw e
                null
            } catch (e: JSONException) {
                if (result.isEmpty()) throw IOException("ExManga: не удалось прочитать список глав", e)
                null
            }
            // ReManga wins on ID. Only use the number for matching different IDs
            // when the translation is unambiguous. Never collapse other branches.
            fun key(number: String) = number.replace(',', '.').toDoubleOrNull()
            val numbers = result.values.mapNotNull { key(it.number) }.toMutableSet()
            val branchIds = selected.map { it.getLong("id") }.toSet()
            for (row in history.objects()) {
                val id = row.text("id").toLongOrNull() ?: continue
                if (id <= 0 || id in result) continue
                val known = locked[id]
                val branch = row.optLong("branch_id", 0)
                if (known == null && branch > 0 && branchIds.isNotEmpty() && branch !in branchIds) continue
                val num = known?.number ?: row.text("chapter").ifBlank { row.text("index") }
                val number = key(num)
                if (!all && number != null && !numbers.add(number)) continue
                val heading = if (num.isBlank()) "Глава (ID $id)" else "Глава $num"
                val label = listOf(heading, row.text("name"), "[ExManga]").filter { it.isNotBlank() }.joinToString(" ")
                val date = runCatching { fmt.parse(row.text("upload_date"))?.time }.getOrNull() ?: 0L
                result[id] = known ?: Entry(id, num, label, "ExManga", date, true)
            }
        }
        if (!all && result.values.none { it.external }) return result.values.toList()
        return result.values.sortedByDescending { it.number.replace(',', '.').toDoubleOrNull() ?: -1.0 }
    }

    fun pages(id: Long, useEx: Boolean, external: Boolean = false): List<String> {
        require(id > 0)
        // ExManga-only chapters need not have a corresponding ReManga detail URL.
        val data = if (external) null else re("$API/titles/chapters/$id/")
        val pages = if (data == null || (data.optBoolean("is_paid") && !data.optBoolean("is_bought"))) {
            if (!useEx) throw IOException("Глава недоступна на ReManga")
            when (val response = ex("$EX/chapter?id=$id")) {
                is JSONArray -> response
                is JSONObject -> response.optJSONArray("pages")
                else -> null
            }
        } else data.optJSONArray("pages")
        if (pages == null || pages.length() == 0) throw IOException("Нет доступных страниц главы")
        return buildList {
            fun addPart(part: JSONObject) {
                val u = part.getString("link").toHttpUrl()
                if (!u.isHttps || u.username.isNotEmpty() || u.password.isNotEmpty() ||
                    u.port != 443 || !listOf("remanga.org","reimg.org","reimg2.org","exmanga.org").any {
                        u.host == it || u.host.endsWith(".$it")
                    }) throw IOException("Неизвестный сервер изображений: ${u.host}")
                add(u.toString())
            }
            for (i in 0 until pages.length()) {
                val group = pages.optJSONArray(i)
                if (group == null) addPart(pages.getJSONObject(i))
                else {
                    if (group.length() == 0) throw IOException("Пустая страница ${i+1}")
                    for (j in 0 until group.length()) addPart(group.getJSONObject(j))
                }
            }
        }
    }
}
