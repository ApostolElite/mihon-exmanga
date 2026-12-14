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

internal data class Paywall(val until: Long?, val canBuy: Boolean, val price: String? = null) {
    fun cost(): String? {
        val n = price ?: return null
        val i = n.toIntOrNull()
        val word = when {
            i == null -> "монеты"
            i % 100 in 11..14 -> "монет"
            i % 10 == 1 -> "монета"
            i % 10 in 2..4 -> "монеты"
            else -> "монет"
        }
        return n.replace('.', ',') + " " + word
    }

    fun badge(view: PaidView, now: Long): String {
        if (view == PaidView.MARK || view == PaidView.HIDE) return "[платно]"
        if (until == null) return "[платно · дата неизвестна]"
        if (until <= now) return "[платно · срок уточняется]"
        val end = Instant.ofEpochMilli(until).atZone(moscow)
        val current = Instant.ofEpochMilli(now).atZone(moscow)
        val pattern = (if (end.year == current.year) "dd.MM" else "dd.MM.yyyy") +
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
) {
    val external get() = exId != null
    fun label(view: PaidView, showExternalDate: Boolean, now: Long): String {
        val heading = if (number.isBlank()) "Глава (ID $id)" else "Глава $number"
        val badge = if (external && (!showExternalDate || view == PaidView.HIDE)) null else paywall?.badge(view, now)
        return buildString {
            append(heading)
            if (external) append(" [ExManga]")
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

private val numericChapter = Regex("[0-9]+([.,][0-9]+)?")
private val russian = Locale.forLanguageTag("ru")

/** All four PNGs together take less than 2.5 kB of Kuchie's 16,000 character limit. */
private fun icon(data: String) = "![](data:image/png;base64,$data#20x20)  "

internal fun cardDescription(
    original: String?, dir: String, entries: List<Entry>, showHelp: Boolean, all: Boolean,
    showSummary: Boolean = true, showBuy: Boolean = true, useEx: Boolean = true,
    exFailed: Boolean = false, reFailed: Boolean = false, now: Long = System.currentTimeMillis(),
): String? {
    val base = SITE + titlePath(dir).replace("(", "%28").replace(")", "%29")
    val text = StringBuilder()
    fun line(image: String, content: String) {
        text.append(icon(image)).append(content).append("\n\n")
    }
    val closed = entries.filter { it.paywall != null }
    val next = closed.filter { !it.external && (it.paywall?.until ?: 0) > now }
        .minByOrNull { it.paywall!!.until!! }
    if (showSummary && !reFailed && entries.isNotEmpty()) {
        val total = entries.count { !it.external || it.paywall != null }
        val count = if (total == 0) "ReManga — нет глав" else "**ReManga** ${total - closed.size} из $total"
        val ex = when {
            !useEx -> ""
            exFailed -> " · ExManga недоступен"
            else -> " · **ExManga** +${entries.count { it.external }}"
        }
        line(ICON_BOOK, count + ex)
        if (next != null && next.number.matches(numericChapter)) {
            val end = Instant.ofEpochMilli(next.paywall!!.until!!).atZone(moscow)
            val date = if (end.year == Instant.ofEpochMilli(now).atZone(moscow).year) "d MMMM" else "dd.MM.yyyy"
            val time = if (end.hour == 0 && end.minute == 0) "" else " HH:mm"
            val formatted = end.format(DateTimeFormatter.ofPattern(date + time, russian))
            line(ICON_CALENDAR, "Глава ${next.number} бесплатно **$formatted**")
        }
    }
    if (showBuy && closed.isNotEmpty()) {
        val sale = closed.filter { it.paywall?.canBuy == true }
        val duplicates = sale.groupingBy { it.number }.eachCount()
        fun Entry.link(long: Boolean): String {
            val num = number.takeIf { it.matches(numericChapter) } ?: "№ $id"
            val team = if (all || duplicates[number] != 1) " · " + group.filter {
                it.isLetterOrDigit() || it in " .,-"
            }.take(40).ifBlank { "ID $id" } else ""
            val prefix = if (long) "Купить главу " else ""
            return "[$prefix$num$team]($base/$id)"
        }
        val first = next?.takeIf { it in sale } ?: sale.lastOrNull { !it.external } ?: sale.lastOrNull()
        if (first != null) {
            val price = first.paywall?.cost()?.let { " · $it" }.orEmpty()
            line(ICON_TAG, "**${first.link(true)}**$price")
            val more = sale.asReversed().filter { it.id != first.id }
            var truncated = false
            for ((i, row) in more.withIndex()) {
                val link = row.link(false)
                if (text.length + link.length > 10_000 || i >= 16) {
                    truncated = true
                    break
                }
                text.append(if (i == 0) "Ещё на ReManga  " else if (i % 4 == 0) "\n\n" else "  ·  ").append(link)
            }
            if (more.isNotEmpty()) text.append("\n\n")
            if (truncated || sale.size != closed.size) text.append("[Все главы на ReManga]($base/main)\n\n")
        } else {
            line(ICON_TAG, "[Условия доступа на ReManga]($base/main)")
        }
    }
    if (showHelp) line(ICON_SETTINGS, "**ExManga** → **⋯** → **Настройки**")
    return text.append(original.orEmpty()).toString().trimEnd().ifBlank { null }
}
