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

private val pricePattern = Regex("[0-9]{1,12}([.][0-9]{1,2})?")
internal fun String.coinAmount(allowZero: Boolean = false): String? =
    takeIf { it.matches(pricePattern) }?.toBigDecimalOrNull()
        ?.takeIf { allowZero || it.signum() > 0 }?.stripTrailingZeros()?.toPlainString()

private fun JSONObject.paywall(): Paywall? {
    if (!optBoolean("is_paid") || optBoolean("is_bought")) return null
    val price = if (optInt("purchase_type") == 3) null else text("price").coinAmount()
    return Paywall(timestamp(text("pub_date")), price != null || optInt("purchase_type") == 1, price)
}

internal const val VOLUMES = "https://api.remanga.org/api/titles/volumes"
internal data class VolumeOffer(val price: String?, val bought: Boolean)
internal data class VolumeKey(val branch: Long, val number: String)
private val volumeName = Regex("""Том\s+(\d+)""", RegexOption.IGNORE_CASE)

internal class Reader(val re: (String) -> JSONObject, val ex: (String) -> Any) {
    fun history(dir: String): JSONArray {
        val url = "$EX/manga/history".toHttpUrl().newBuilder().addQueryParameter("dir", dir).build()
        return ex(url.toString()) as? JSONArray ?: throw IOException("ExManga: неверный формат списка глав")
    }

    // The volume API returns bundle names rather than chapter IDs. Never join
    // by array position or mix publishers with the same volume number.
    fun offers(entries: List<Entry>): Map<VolumeKey, VolumeOffer> {
        val result = mutableMapOf<VolumeKey, VolumeOffer>()
        val needed = entries.mapNotNull { it.volumeKey }.toSet()
        for (branch in needed.map { it.branch }.distinct()) {
            val rows = try {
                re("$VOLUMES/$branch/").optJSONArray("content").objects()
            } catch (_: IOException) {
                continue
            } catch (_: JSONException) {
                continue
            }
            val seen = hashSetOf<VolumeKey>()
            for (row in rows) {
                val number = volumeName.matchEntire(row.text("name"))?.groupValues?.get(1) ?: continue
                val key = VolumeKey(branch, number)
                if (key !in needed) continue
                if (!seen.add(key)) {
                    result.remove(key)
                    continue
                }
                result[key] = VolumeOffer(row.text("price").coinAmount(), row.optBoolean("is_bought"))
            }
        }
        return result
    }

    fun entries(title: JSONObject, all: Boolean, useEx: Boolean, onExError: () -> Unit = {}): List<Entry> {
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
                        timestamp(row.text("upload_date")) ?: 0L, row.text("tome"), row.paywall(),
                        branchId = branchId, soldByVolume = row.optInt("purchase_type") == 3,
                        viewed = row.optBoolean("viewed"))
                }
                if (rows.isEmpty() || data.isNull("next")) break
                val next = data.text("next")
                page = next.toIntOrNull() ?: SITE.toHttpUrl().resolve(next)?.queryParameter("page")?.toIntOrNull()
                    ?: throw IOException("Неизвестный формат следующей страницы ReManga")
            }
        }
        if (useEx) {
            val history = try {
                history(dir)
            } catch (e: IOException) {
                if (result.isEmpty()) throw e
                onExError()
                null
            } catch (e: JSONException) {
                if (result.isEmpty()) throw IOException("ExManga: не удалось прочитать список глав", e)
                onExError()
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
        buyLinks: Boolean = true, matched: Boolean = checkRe, dir: String? = null,
        loaded: (JSONObject) -> Unit = {},
        onRe: (Long) -> Unit = {}): List<String> {
        fun official() = fromRe(id, buyLinks, loaded).also { urls ->
            if (urls.isNotEmpty() && urls.none {
                val host = it.toHttpUrl().host
                host == "exmanga.org" || host.endsWith(".exmanga.org")
            }) onRe(id)
        }
        require(id > 0 && (exId == null || exId > 0))
        if (exId == null) {
            try {
                return official()
            } catch (original: IOException) {
                // A library entry can predate the copy in ExManga. Only a
                // fresh history match on the exact ID can enable this route.
                if (!useEx || dir.isNullOrBlank()) throw original
                val listed = try {
                    history(dir).objects().any { it.text("id").toLongOrNull() == id }
                } catch (_: IOException) {
                    false
                } catch (_: JSONException) {
                    false
                }
                if (!listed) throw original
                try {
                    return fromEx(id)
                } catch (e: IOException) {
                    throw IOException("${e.message}\n${original.message}")
                }
            }
        }
        if (!matched) {
            if (!useEx) throw IOException("ExManga выключен. Обновите список глав.")
            return fromEx(exId)
        }
        if (!useEx) return official()
        // Each service gets at most one attempt. Do not mix partial page lists
        // or guess the other service's ID from an ExManga-only record.
        val firstError = try {
            return if (checkRe) official() else fromEx(exId)
        } catch (e: IOException) { e }
        try {
            return if (checkRe) fromEx(exId) else official()
        } catch (e: IOException) {
            val reError = if (checkRe) firstError else e
            val exError = if (checkRe) e else firstError
            throw IOException("${exError.message}\n${reError.message}")
        }
    }

    private fun fromRe(id: Long, buyLinks: Boolean, loaded: (JSONObject) -> Unit): List<String> {
        var response: JSONObject? = null
        val urls = readPages("ReManga") {
            val data = re("$API/titles/chapters/$id/")
            val locked = data.paywall()
            if (locked != null) {
                if (data.optInt("purchase_type") == 3) {
                    val volume = data.text("tome").toIntOrNull()?.let { "Том $it" } ?: "Этот том"
                    val where = if (buyLinks) "Выберите том в описании тайтла." else "Откройте WebView."
                    throw IOException("ReManga · $volume продаётся целиком. $where После покупки обновите тайтл.")
                }
                val badge = locked.badge(PaidView.DATE, System.currentTimeMillis())
                val where = if (buyLinks && locked.canBuy) "Нажмите номер главы в описании тайтла."
                    else "Проверьте доступ через WebView."
                throw IOException("ReManga $badge. $where")
            }
            response = data
            data.optJSONArray("pages")
        }
        try { response?.let(loaded) } catch (_: Exception) { /* Optional, never block reading. */ }
        return urls
    }

    private fun fromEx(id: Long): List<String> = readPages("ExManga") {
        when (val response = ex("$EX/chapter?id=$id")) {
            is JSONArray -> response
            is JSONObject -> response.optJSONArray("pages")
            else -> null
        }
    }

    private inline fun readPages(source: String, load: () -> JSONArray?): List<String> {
        try {
            val pages = load()
            if (pages == null || pages.length() == 0)
                throw IOException("$source не вернул страницы. Обновите тайтл и проверьте доступ.")
            return pageUrls(pages)
        } catch (_: java.io.InterruptedIOException) {
            throw IOException("$source не ответил вовремя. Повторите попытку.")
        } catch (_: java.net.UnknownHostException) {
            throw IOException("Не удалось подключиться к $source. Проверьте сеть.")
        } catch (_: JSONException) {
            throw IOException("$source вернул неполные данные главы. Обновите тайтл.")
        } catch (_: IllegalArgumentException) {
            throw IOException("$source вернул неверную ссылку на страницу.")
        }
    }

    private fun pageUrls(pages: JSONArray): List<String> {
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
