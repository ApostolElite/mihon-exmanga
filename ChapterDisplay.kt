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

internal data class Paywall(val until: Long?, val canBuy: Boolean) {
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
    val suffix get() = when (exId) {
        null -> ""
        id -> "#exmanga"
        else -> "#exmanga:$exId"
    }

    fun label(view: PaidView, showExternalDate: Boolean, now: Long): String {
        val heading = if (number.isBlank()) "Глава (ID $id)" else "Глава $number"
        val badge = if (external && (!showExternalDate || view == PaidView.HIDE)) null else paywall?.badge(view, now)
        return buildString {
            append(heading)
            if (external) append(" [ExManga]")
            if (badge != null) {
                append(if (external || heading.length + badge.substringBefore('\n').length > 32) "\n" else " ")
                append(badge)
            }
            if (name.isNotBlank()) append(" ").append(name)
        }
    }
}

private val numericChapter = Regex("[0-9]+([.,][0-9]+)?")
private const val SETTINGS_PATH = "Нажмите **ExManga** под названием тайтла. В каталоге нажмите **⋯ → Настройки**."

/** Kuchie renders Markdown in the description, while chapter names are plain text. */
internal fun cardDescription(
    original: String?, dir: String, purchases: List<Entry>, showHelp: Boolean, all: Boolean,
): String? {
    val base = SITE + titlePath(dir).replace("(", "%28").replace(")", "%29")
    val text = StringBuilder()
    if (showHelp) text.append("## ⚙ Настройки ExManga\n\n$SETTINGS_PATH\n\n")
    val paid = purchases.filter { it.paywall?.canBuy == true }
    if (paid.isNotEmpty()) {
        text.append("## Купить на ReManga\n\n")
        val duplicates = paid.groupingBy { it.number }.eachCount()
        for (row in paid) {
            val num = row.number.takeIf { it.matches(numericChapter) } ?: "№ ${row.id}"
            val team = if (all || duplicates[row.number] != 1) " · " + row.group.filter {
                it.isLetterOrDigit() || it in " .,-"
            }.take(40) else ""
            val link = "## [Купить главу $num$team]($base/${row.id})\n\n"
            // Kuchie truncates descriptions at 16,000 characters. Never split a link.
            if (text.length + link.length > 10_000) break
            text.append(link)
        }
        text.append("[Все главы на сайте]($base/main) · Оплата на сайте. После покупки нажмите ⋯ → Обновить.\n\n")
    } else if (purchases.any { it.paywall != null }) {
        text.append("## [Условия доступа на ReManga]($base/main)\n\n")
    }
    if (text.isNotEmpty() && !original.isNullOrBlank()) text.append("---\n\n")
    return text.append(original.orEmpty()).toString().ifBlank { null }
}
