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
    val branchId: Long = 0, val soldByVolume: Boolean = false,
) {
    val external get() = exId != null
    val volumeKey get() = if (soldByVolume && branchId > 0 && volume.matches(volumeNumber))
        VolumeKey(branchId, volume) else null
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

private data class VolumeLink(val key: VolumeKey, val price: String, val chapter: Entry)

private fun StringBuilder.volumeLinks(base: String, entries: List<Entry>, offers: Map<VolumeKey, VolumeOffer>) {
    val groups = entries.filter { it.volumeKey != null }.groupBy { it.volumeKey!! }
    val volumes = groups.mapNotNull { (key, rows) ->
        val offer = offers[key]
        val closed = rows.filter { it.paywall != null }
        if (closed.isEmpty() && offer?.bought != true) return@mapNotNull null
        val first = closed.ifEmpty { rows }.minByOrNull { it.number.replace(',', '.').toDoubleOrNull() ?: Double.MAX_VALUE }!!
        val price = when {
            offer?.bought == true -> "Куплено"
            offer?.price != null -> coins(offer.price) + " за том"
            else -> "Цена на сайте"
        }
        VolumeLink(key, price, first)
    }
    if (volumes.isEmpty() && entries.none { it.paywall != null }) return
    line(ICON_COIN, "**[Тома на ReManga]($base/chapters)**")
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
            append("**$price**\n\n")
            val columns = if (items.any { it.key.number.length > 2 }) 3 else 4
            for (row in items.chunked(columns)) {
                val links = row.joinToString(" · ") { (key, _, chapter) ->
                    "**[Том ${key.number}]($base/${chapter.id})**"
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

private fun StringBuilder.purchaseLinks(base: String, closed: List<Entry>, all: Boolean) {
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
            shown++
        }
        compact && samePrice != null -> {
            line(ICON_COIN, "**Купить на ReManga** по $samePrice")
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
                val link = entry.link(true) + price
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
    allHidden: Boolean = false,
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
        if (allHidden) text.append("Все главы скрыты фильтром. В настройках «Платные главы ReManga» выберите «Дата и остаток времени».\n\n")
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
        if (next != null && !reFailed) {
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
    if (showBuy) {
        val volumes = entries.filter { it.soldByVolume && (buyExternal || !it.external) }
        if (volumes.isNotEmpty()) text.volumeLinks(base, volumes, offers)
        val eligible = closed.filter { !it.soldByVolume && (buyExternal || !it.external) }
        if (eligible.isNotEmpty()) text.purchaseLinks(base, eligible, all)
    }
    if (showHelp) text.line(ICON_SETTINGS, "**ExManga** → **⋯** → **Настройки**")
    return text.append(original.orEmpty()).toString().trimEnd().ifBlank { null }
}
