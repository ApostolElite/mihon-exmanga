package eu.kanade.tachiyomi.extension.ru.exmanga

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalQueries
import java.util.Locale

private val moscow = ZoneId.of("Europe/Moscow")

/** ReManga normally sends local ISO timestamps with no offset. Respect explicit offsets. */
internal fun timestamp(value: String): Long? {
    if (value.isBlank()) return null
    return try {
        if (value.length == 10) {
            LocalDate.parse(value).atStartOfDay(moscow).toInstant().toEpochMilli()
        } else {
            val parsed = DateTimeFormatter.ISO_DATE_TIME.parse(value.replace(' ', 'T'))
            val zone = parsed.query(TemporalQueries.offset()) ?: moscow
            LocalDateTime.from(parsed).atZone(zone).toInstant().toEpochMilli()
        }
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }
}

internal enum class PaidView(val label: String) {
    BOTH("Дата и остаток времени"),
    DATE("Только дата"),
    LEFT("Только остаток времени"),
    MARK("Только метка «платно»"),
    HIDE("Скрыть недоступные главы"),
}

internal fun coins(amount: String): String {
    val i = amount.toLongOrNull()
    val word = when {
        i == null -> "монеты"
        i % 100 in 11L..14L -> "монет"
        i % 10 == 1L -> "монета"
        i % 10 in 2L..4L -> "монеты"
        else -> "монет"
    }
    return amount.replace('.', ',') + " " + word
}

internal data class Paywall(val until: Long?, val canBuy: Boolean, val price: String? = null) {
    fun cost(): String? = price?.let(::coins)

    fun badge(view: PaidView, now: Long, external: Boolean = false): String {
        if (external && view == PaidView.MARK) return "ReManga · платно"
        if (external && until == null) return "ReManga · дата неизвестна"
        if (external && until != null && until <= now) return "ReManga · срок уточняется"
        if (view == PaidView.MARK || view == PaidView.HIDE) return "[платно]"
        if (until == null) return "[платно · дата неизвестна]"
        if (until <= now) return "[платно · срок уточняется]"
        val end = Instant.ofEpochMilli(until).atZone(moscow)
        val current = Instant.ofEpochMilli(now).atZone(moscow)
        val nearby = external && end.isBefore(current.plusDays(90))
        val pattern = (if (end.year == current.year || nearby) "dd.MM" else "dd.MM.yyyy") +
            (if (end.hour == 0 && end.minute == 0) "" else " HH:mm")
        val date = end.format(DateTimeFormatter.ofPattern(pattern, Locale.ROOT))
        val minutes = (until - now) / 60_000
        val hours = minutes / 60
        val left = when {
            hours >= 24 -> "${hours / 24} дн" + if (hours % 24 == 0L) "" else " ${hours % 24} ч"
            hours > 0 -> "$hours ч" + if (minutes % 60 == 0L) "" else " ${minutes % 60} мин"
            minutes > 0 -> "$minutes мин"
            else -> "<1 мин"
        }
        // The lock belongs to ReManga. Do not mark the ExManga copy as paid.
        if (external) {
            if (view == PaidView.LEFT) return "ReManga · ост. $left"
            val short = "ReManga с $date"
            if (view == PaidView.DATE) return short
            val rest = left.replace(" дн", " д")
            return if (short.length + rest.length <= 24) "$short · $rest" else "$short\n[ост. $left]"
        }
        return when (view) {
            PaidView.DATE -> "[платно до $date]"
            PaidView.LEFT -> "[платно] [ост. $left]"
            else -> "[платно до $date]\n[ост. $left]"
        }
    }
}

internal data class Entry(
    val id: Long, val number: String, val name: String, val group: String, val date: Long,
    val volume: String = "", val paywall: Paywall? = null, val exId: Long? = null,
    val branchId: Long = 0, val soldByVolume: Boolean = false, val viewed: Boolean = false,
) {
    val external get() = exId != null
    val guideKey get() = if (branchId > 0 && volume.matches(volumeNumber))
        VolumeKey(branchId, volume) else null
    val volumeKey get() = guideKey.takeIf { soldByVolume }
    fun label(view: PaidView, showExternalDate: Boolean, now: Long, showVolume: Boolean = true): String {
        val hasVolume = showVolume && volume.matches(volumeNumber)
        val chapter = when {
            number.isBlank() -> "Глава (ID $id)"
            hasVolume && external -> "Гл. $number"
            else -> "Глава $number"
        }
        val heading = if (hasVolume) "Том $volume · $chapter" else chapter
        val badge = when {
            paywall == null || external && (!showExternalDate || view == PaidView.HIDE) -> null
            soldByVolume && paywall.until == null -> if (external) "ReManga · платный том" else "[платный том]"
            else -> paywall.badge(view, now, external)
        }
        return buildString {
            append(heading)
            if (external) append(if (heading.length > 15) "\n[ExManga]" else " [ExManga]")
            if (badge != null) {
                append(if (external || heading.length + badge.substringBefore('\n').length > 26) "\n" else " ")
                append(badge)
                if (!external && view == PaidView.BOTH && '\n' in badge) {
                    paywall?.cost()?.let { append(" · ").append(it) }
                }
            }
            if (viewed) append("\n[Прочитано на ReManga]")
            if (name.isNotBlank()) append(if (badge != null) "\n" else " ").append(name)
        }
    }
}

private val volumeNumber = Regex("[0-9]{1,6}")
private val numericChapter = Regex("[0-9]+([.,][0-9]+)?")
private val russian = Locale.forLanguageTag("ru")

private val htmlBreak = Regex("(?i)<(?:br\\s*/?|/p|/div|/li|/h[1-6])\\s*>")
private val htmlElement = Regex("</?[A-Za-z][^<>]*>")
private val blankLines = Regex("\\n[\\t ]*\\n+")

/** ReManga sends HTML paragraphs. Kuchie's description widget accepts Markdown. */
internal fun cleanSynopsis(raw: String): String? = raw.replace("\r", "")
    .replace(htmlBreak, "\n\n").replace(htmlElement, "")
    .replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    .replace(blankLines, "\n\n").trim().ifEmpty { null }

private fun extraSummary(extras: List<Entry>, all: Boolean): String {
    if (extras.isEmpty()) return "без дополнений"
    val numbers = extras.mapNotNull { it.number.toIntOrNull() }.sorted()
    val unambiguous = !all && numbers.size == extras.size && extras.map { it.volume }.distinct().size == 1
    val contiguous = unambiguous && numbers.zipWithNext().all { (a, b) -> b.toLong() == a.toLong() + 1 }
    return when {
        extras.size == 1 && extras.first().number.matches(numericChapter) -> "глава ${extras.first().number}"
        contiguous -> "главы ${numbers.first()}–${numbers.last()}"
        unambiguous && numbers.size <= 3 && numbers.distinct().size == numbers.size ->
            "главы " + numbers.joinToString(", ")
        else -> "добавлено ${extras.size}"
    }
}

private fun StringBuilder.line(image: String, content: String) {
    // All icons are local and use the same rendered size on both themes.
    append("![](data:image/png;base64,").append(image).append("#20x20)  ")
        .append(content).append("\n\n")
}

private fun shortfall(price: String?, balance: TitleBalance?): String {
    val available = balance?.amount?.toBigDecimalOrNull() ?: return ""
    val missing = price?.toBigDecimalOrNull()?.subtract(available) ?: return ""
    if (missing.signum() <= 0) return ""
    val value = missing.stripTrailingZeros().toPlainString()
    val n = value.toLongOrNull()
    val unit = if (n == null || (n % 10 == 1L && n % 100 != 11L)) "монеты" else "монет"
    return "Не хватает " + value.replace('.', ',') + " " + unit
}

private data class VolumeLink(val key: VolumeKey, val price: String, val chapter: Entry, val range: String)

private fun StringBuilder.volumeLinks(base: String, entries: List<Entry>, offers: Map<VolumeKey, VolumeOffer>,
    balance: TitleBalance?, guide: Boolean, buy: Boolean, buyExternal: Boolean) {
    val groups = entries.filter { it.guideKey != null }.groupBy { it.guideKey!! }
    val multiple = groups.keys.groupBy { it.branch }.filterValues { it.size > 1 }.keys
    val volumes = groups.mapNotNull { (key, rows) ->
        val offer = offers[key]
        val closed = rows.filter { it.soldByVolume && it.paywall != null && (buyExternal || !it.external) }
        val selling = buy && closed.isNotEmpty() && offer?.bought != true
        val opened = rows.filter { it.paywall == null }
        if (!selling && offer?.bought != true && (!guide || key.branch !in multiple || opened.isEmpty()))
            return@mapNotNull null
        fun order(entry: Entry) = entry.number.replace(',', '.').toDoubleOrNull() ?: Double.MAX_VALUE
        val target = (if (selling) closed else opened.ifEmpty { rows }).minByOrNull(::order)!!
        val range = if (guide && rows.all { it.number.matches(numericChapter) && it.number.length <= 8 }) {
            val start = rows.minByOrNull(::order)!!.number
            val end = rows.maxByOrNull(::order)!!.number
            if (start == end) start else "$start–$end"
        } else ""
        val price = when {
            offer?.bought == true -> "Куплено"
            !selling -> ""
            offer?.price != null -> coins(offer.price) + " за том"
            else -> "Цена на сайте"
        }
        VolumeLink(key, price, target, range)
    }
    val hasSale = buy && entries.any { it.soldByVolume && it.paywall != null && (buyExternal || !it.external) }
    if (!hasSale && volumes.size < 2 && volumes.none { it.price.isNotEmpty() }) return
    val heading = "**[Тома на ReManga]($base/chapters)**"
    if (volumes.any { it.price.isNotEmpty() && it.price != "Куплено" }) line(ICON_COIN, heading)
    else append(heading).append("\n\n")
    val branches = volumes.groupBy { it.key.branch }
    var left = 24
    for ((id, branch) in branches) {
        if (branches.size > 1) {
            val team = branch.first().chapter.group.filter { it.isLetterOrDigit() || it in " .,-" }.take(40)
            append(team.ifBlank { "Ветка $id" }).append("\n\n")
        }
        for ((price, items) in branch.sortedBy { it.key.number.toInt() }.groupBy { it.price }) {
            if (left <= 0 || length > 10_700) {
                append("[Все тома]($base/chapters)\n\n")
                return
            }
            if (price.isNotEmpty()) append("**$price**\n\n")
            val offer = offers[items.first().key]
            if (price.isNotEmpty() && offer?.bought == false) {
                val gap = shortfall(offer.price, balance)
                if (gap.isNotEmpty()) append(gap).append("\n\n")
            }
            val columns = when {
                guide && items.any { it.range.length + it.key.number.length > 10 } -> 1
                guide -> 2
                items.any { it.key.number.length > 2 } -> 3
                else -> 4
            }
            for (row in items.chunked(columns)) {
                val links = row.joinToString(if (guide) "    " else " · ") { (key, _, chapter, range) ->
                    "**[Том ${key.number}]($base/${chapter.id})**" + if (range.isEmpty()) "" else " ($range)"
                }
                if (left < row.size || length + links.length > 11_000) {
                    append("[Все тома]($base/chapters)\n\n")
                    return
                }
                append(links).append("\n\n")
                left -= row.size
            }
        }
    }
}

private fun StringBuilder.purchaseLinks(base: String, closed: List<Entry>, all: Boolean, balance: TitleBalance?) {
    val sale = closed.asReversed().filter { it.paywall?.canBuy == true }
    if (sale.isEmpty()) {
        line(ICON_COIN, "[Условия доступа на ReManga]($base/main)")
        return
    }
    val duplicates = sale.groupingBy { it.number }.eachCount()
    fun Entry.link(long: Boolean): String {
        val num = number.takeIf { it.matches(numericChapter) } ?: "№ $id"
        val team = if (all || duplicates[number] != 1) " · " + group.filter {
            it.isLetterOrDigit() || it in " .,-"
        }.take(40).ifBlank { "ID $id" } else ""
        val prefix = if (long) "Купить главу " else ""
        return "[$prefix$num$team]($base/$id)"
    }
    val samePrice = sale.map { it.paywall?.cost() }.distinct().singleOrNull()
    val compact = !all && duplicates.values.all { it == 1 } && sale.all {
        it.number.matches(numericChapter) && it.number.length <= 5
    }
    var shown = 0
    when {
        sale.size == 1 -> {
            val entry = sale.first()
            val price = entry.paywall?.cost()?.let { " · $it" }.orEmpty()
            line(ICON_COIN, "**${entry.link(true)}**$price")
            shortfall(entry.paywall?.price, balance).takeIf { it.isNotEmpty() }?.let { append("$it\n\n") }
            shown++
        }
        compact && samePrice != null -> {
            line(ICON_COIN, "**Купить на ReManga** по $samePrice")
            shortfall(sale.first().paywall?.price, balance).takeIf { it.isNotEmpty() }?.let { append("$it\n\n") }
            val perLine = if (sale.any { it.number.length > 3 }) 4 else 5
            for (row in sale.take(15).chunked(perLine)) {
                val links = row.joinToString("  ·  ") { "**${it.link(false)}**" }
                if (length + links.length > 11_000) break
                append("      ").append(links).append("\n\n")
                shown += row.size
            }
        }
        else -> {
            // Different prices or translators must not share a price label.
            line(ICON_COIN, "**Купить на ReManga**")
            for (entry in sale.take(8)) {
                val price = entry.paywall?.cost()?.let { " · $it" }.orEmpty()
                val gap = shortfall(entry.paywall?.price, balance)
                val link = entry.link(true) + price + if (gap.isEmpty()) "" else "  \n$gap"
                if (length + link.length > 11_000) break
                append(link).append("\n\n")
                shown++
            }
        }
    }
    if (shown < closed.size) append("[Все главы на ReManga]($base/main)\n\n")
}

internal data class TitleBalance(val amount: String? = null, val hint: String = "Нет данных")

internal fun cardDescription(
    original: String?, dir: String, entries: List<Entry>, showHelp: Boolean, all: Boolean,
    showSummary: Boolean = true, showBuy: Boolean = true, useEx: Boolean = true,
    exFailed: Boolean = false, reFailed: Boolean = false, now: Long = System.currentTimeMillis(),
    guest: Boolean = false, buyExternal: Boolean = true,
    offers: Map<VolumeKey, VolumeOffer> = emptyMap(), balance: TitleBalance? = null,
    allHidden: Boolean = false, volumeGuide: Boolean = true, hideLocked: Boolean = false,
    shelf: String? = null,
): String? {
    val base = SITE + titlePath(dir).replace("(", "%28").replace(")", "%29")
    val text = StringBuilder()
    val closed = entries.filter { it.paywall != null }
    // The collapsed iOS card fades the last visible description line.
    // Put the balance first, independently of summary and purchase settings.
    if (balance != null) {
        val amount = balance.amount
        text.line(ICON_COIN, if (amount != null) "**Баланс ReManga**   ${coins(amount)}"
            else "**Баланс**   ${balance.hint}")
    }
    if (showSummary && entries.isNotEmpty()) {
        val extras = entries.filter { it.external }
        val total = entries.count { !it.external || it.paywall != null }
        if (!reFailed) {
            val count = if (total == 0) "нет глав" else "открыто ${total - closed.size} из $total"
            text.line(ICON_REMANGA, "**ReManga**   $count")
        }
        if (allHidden) text.append("Все главы скрыты фильтром. Если виден старый список, нажмите ⋯ → Обновить.\n\n")
        val readCount = entries.count { it.viewed }
        val account = listOfNotNull(shelf, if (readCount > 0) "Прочитано на сайте · $readCount" else null)
        if (account.isNotEmpty()) text.append(account.joinToString("  ·  ")).append("\n\n")
        if (useEx) {
            val ex = when {
                exFailed -> "нет ответа"
                guest && extras.isNotEmpty() -> extraSummary(extras, all).removePrefix("главы ").removePrefix("глава ") + " · нужен вход"
                else -> extraSummary(extras, all)
            }
            text.line(ICON_EXMANGA, "**ExManga**   $ex")
        }
        // Every paid ReManga chapter has its own schedule even if ExManga lists it.
        val next = closed.filter { (it.paywall?.until ?: 0) > now && it.number.matches(numericChapter) }
            .minByOrNull { it.paywall!!.until!! }
        if (next != null && !reFailed && !hideLocked) {
            val end = Instant.ofEpochMilli(next.paywall!!.until!!).atZone(moscow)
            val date = when {
                end.year != Instant.ofEpochMilli(now).atZone(moscow).year -> "dd.MM.yyyy"
                end.hour != 0 || end.minute != 0 || next.number.length > 3 -> "dd.MM"
                else -> "d MMMM"
            }
            val time = if (end.hour == 0 && end.minute == 0) "" else " HH:mm"
            val formatted = end.format(DateTimeFormatter.ofPattern(date + time, russian))
            text.line(ICON_CALENDAR, "Гл. ${next.number} бесплатно с **$formatted**")
        }
    }
    if (showBuy && !hideLocked) {
        val eligible = closed.filter { !it.soldByVolume && (buyExternal || !it.external) }
        if (eligible.isNotEmpty()) text.purchaseLinks(base, eligible, all, balance)
    }
    if (volumeGuide || (showBuy && !hideLocked)) {
        val guide = if (hideLocked) entries.filter { it.paywall == null && !it.external } else entries
        text.volumeLinks(base, guide, offers, balance, volumeGuide, showBuy && !hideLocked, buyExternal)
    }
    if (showHelp) text.line(ICON_SETTINGS, "**ExManga** → **⋯** → **Настройки**")
    return text.append(original.orEmpty()).toString().trimEnd().ifBlank { null }
}
