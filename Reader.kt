package eu.kanade.tachiyomi.extension.ru.exmanga

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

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

private fun JSONObject.paywall(): Paywall? {
    if (!optBoolean("is_paid") || optBoolean("is_bought")) return null
    return Paywall(timestamp(text("pub_date")), optDouble("price", 0.0) > 0.0 || optInt("purchase_type") == 1)
}

internal class Reader(val re: (String) -> JSONObject, val ex: (String) -> Any) {
    fun entries(title: JSONObject, all: Boolean, useEx: Boolean, preview: Boolean = false): List<Entry> {
        val branches = title.optJSONArray("branches").objects()
        val primary = branches.find { it.optBoolean("subscribed") } ?: branches.firstOrNull()
        if (primary == null && !useEx) throw IOException("Нет доступных веток перевода")
        val dir = title.getString("dir")
        val result = linkedMapOf<Long, Entry>()
        val selected = if (all) branches else listOfNotNull(primary)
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
                    val num = row.text("chapter").ifBlank { row.text("index") }
                    result[id] = Entry(id, num, row.text("name"), team.ifBlank { "Ветка $branchId" },
                        timestamp(row.text("upload_date")) ?: 0L, row.text("tome"), row.paywall())
                }
                // Kuchie requests the description separately. Avoid reloading an entire
                // back catalogue for the purchase shortcuts in a series description.
                if (rows.isEmpty() || data.isNull("next")) break
                if (preview && (rows.none { result[it.getLong("id")]?.paywall?.canBuy == true } ||
                    result.values.count { it.paywall?.canBuy == true } >= 120)) break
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
            // Preserve the ReManga ID, order, date and title on a match. Only use
            // volume + number as a fallback within one unambiguous translation.
            fun key(number: String) = number.replace(',', '.').toDoubleOrNull()
            val branchIds = selected.map { it.getLong("id") }.toSet()
            val byNumber = result.values.groupBy { key(it.number) }
            val seen = hashSetOf<Long>()
            val extras = hashSetOf<Pair<String, Double>>()
            val records = history.objects()
            val knownIds = records.map { it.optLong("id") }.toSet()
            for (row in records) {
                val id = row.text("id").toLongOrNull() ?: continue
                if (id <= 0 || !seen.add(id)) continue
                val known = result[id]
                if (known != null) {
                    if (known.paywall != null) result[id] = known.copy(exId = id)
                    continue
                }
                val branch = row.optLong("branch_id", 0)
                if (branch > 0 && branchIds.isNotEmpty() && branch !in branchIds) continue
                val num = row.text("chapter").ifBlank { row.text("index") }
                val volume = row.text("tome")
                val number = key(num)
                if (!all && number != null) {
                    val matches = byNumber[number].orEmpty().filter {
                        volume.isBlank() || it.volume.isBlank() || it.volume == volume
                    }
                    val match = matches.singleOrNull()
                    if (match != null) {
                        if (match.paywall != null && match.id !in knownIds && result[match.id]?.external == false)
                            result[match.id] = match.copy(exId = id)
                        continue
                    }
                    if (!extras.add(volume to number)) continue
                }
                result[id] = Entry(id, num, row.text("name"), "ExManga",
                    timestamp(row.text("upload_date")) ?: 0L, volume, exId = id)
            }
        }
        if (!all && result.values.none { it.external && it.paywall == null }) return result.values.toList()
        return result.values.sortedByDescending { it.number.replace(',', '.').toDoubleOrNull() ?: -1.0 }
    }

    fun pages(id: Long, useEx: Boolean, exId: Long? = null, checkRe: Boolean = false,
        buyLinks: Boolean = true): List<String> {
        require(id > 0 && (exId == null || exId > 0))
        if (exId != null && !useEx && !checkRe) throw IOException("ExManga выключен. Обновите список глав.")
        val data = when {
            exId == null -> re("$API/titles/chapters/$id/")
            checkRe || !useEx -> try {
                re("$API/titles/chapters/$id/")
            } catch (e: IOException) {
                if (!useEx) throw e
                null
            }
            else -> null
        }
        val locked = data?.paywall()
        val pages = if (data == null || locked != null) {
            if (exId == null || !useEx) {
                val badge = locked?.badge(PaidView.DATE, System.currentTimeMillis()) ?: "[платно]"
                val where = if (buyLinks && locked?.canBuy == true) "Описание → «Купить на ReManga»"
                    else "Откройте WebView в карточке и проверьте доступ на сайте"
                throw IOException("ReManga $badge. $where. После покупки нажмите ⋯ → Обновить.")
            }
            when (val response = ex("$EX/chapter?id=$exId")) {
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
