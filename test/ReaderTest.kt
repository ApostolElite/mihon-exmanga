package eu.kanade.tachiyomi.extension.ru.exmanga

import org.json.*
import java.io.File

fun main(args: Array<String>) {
    check(titlePath("<13.10.2026>naruto_") == "/manga/%3C13.10.2026%3Enaruto_")
    check(cover("/media/a.jpg") == "$SITE/media/a.jpg")
    val title = JSONObject("""{"dir":"a","branches":[{"id":2},{"id":3,"subscribed":true}]}""")
    var count = 0
    val re: (String) -> JSONObject = { url ->
        when {
            "branch_id=2" in url -> JSONObject("""{"results":[{"id":1,"chapter":"1"}]}""")
            "page=1" in url -> JSONObject("""{"next":2,"results":[{"id":3,"chapter":"3","is_paid":true}]}""")
            "page=2" in url -> JSONObject("""{"next":null,"results":[{"id":2,"chapter":"2.5","is_paid":true,"is_bought":true}]}""")
            else -> JSONObject("""{"is_paid":true}""")
        }
    }
    val reader = Reader(re) { url ->
        count++
        when (url) {
            "$EX/manga/history?dir=a" -> JSONArray("""[{"id":3}]""")
            "$EX/chapter?id=3" -> JSONArray("""[[{"link":"https://exmanga.org/a?x=1"},{"link":"https://exmanga.org/b"}]]""")
            else -> error("Unexpected URL")
        }
    }
    check(reader.entries(title,false,false).map { it.number } == listOf("3","2.5"))
    check(runCatching { reader.pages(3,false) }.isFailure && count==0)
    check(reader.entries(title,true,true).map { it.id }==listOf(3L,2L,1L))
    check(reader.pages(3,true,3,true)==listOf("https://exmanga.org/a?x=1","https://exmanga.org/b"))
    check(count==2)
    val combined = Reader(re) { url ->
        check(url == "$EX/manga/history?dir=a")
        JSONArray("""[{"id":2},{"id":3},{"id":4,"chapter":"4"},{"id":4},{"id":5,"chapter":"2,50"},
            {"id":6},{"id":7,"branch_id":2},{"id":"bad"}]""")
    }
    val merged = combined.entries(title, false, true)
    check(merged.map { it.id } == listOf(4L, 3L, 2L, 6L))
    check(merged.filter { it.external }.map { it.id } == listOf(4L, 3L, 6L))
    val onlyEx = Reader({ error("No ReManga request expected") }) { url ->
        when (url) {
            "$EX/manga/history?dir=a" -> JSONArray("""[{"id":4}]""")
            "$EX/chapter?id=4" -> JSONObject("""{"pages":[{"link":"https://exmanga.org/page"}]}""")
            else -> error(url)
        }
    }
    check(onlyEx.entries(JSONObject("""{"dir":"a","branches":[]}"""),false,true).single().id == 4L)
    check(onlyEx.pages(4,true,4).single() == "https://exmanga.org/page")
    check(runCatching { onlyEx.pages(4,false,4) }.exceptionOrNull() is java.io.IOException)
    val offline = Reader(re) { throw java.io.IOException("offline") }
    check(offline.entries(title, true, true).map { it.id } == listOf(3L, 2L, 1L))
    val malformed = Reader(re) { JSONObject() }
    check(malformed.entries(title, false, true).map { it.id } == listOf(3L,2L))
    val paidOnly = Reader({ JSONObject("""{"results":[{"id":3,"is_paid":true}]}""") }) {
        throw java.io.IOException("offline")
    }
    check(paidOnly.entries(title, false, true).single().paywall != null)
    check(runCatching { Reader({JSONObject("""{"pages":[[{"link":"https://evil.example.com/a"}]]}""")},{error("ex")}).pages(1,false) }.isFailure)
    check(runCatching { Reader({JSONObject("""{"results":[{"id":1}],"next":1}""")},{error("ex")}).entries(title,false,false) }.isFailure)
    val now = timestamp("2026-12-14T22:00:00")!!
    check(now == timestamp("2026-12-14T19:00:00.000000Z"))
    check(now == timestamp("2026-12-14T20:00:00+01:00"))
    check(timestamp("2026-02-29") == null && timestamp("unknown") == null)
    val wall = Paywall(timestamp("2026-12-16"), true)
    check(wall.badge(PaidView.BOTH, now) == "[платно до 16.12]\n[ост. 1 дн 2 ч]")
    check(wall.badge(PaidView.BOTH, now + 86_400_000) == "[платно до 16.12]\n[ост. 2 ч]")
    check(Paywall(now + 4_500_000, true).badge(PaidView.LEFT, now) == "[платно] [ост. 1 ч 15 мин]")
    check(Paywall(now + 125_000, true).badge(PaidView.BOTH, now).endsWith("[ост. 2 мин]"))
    check(Paywall(now + 500, true).badge(PaidView.BOTH, now).endsWith("[ост. <1 мин]"))
    check(Paywall(now, true).badge(PaidView.BOTH, now) == "[платно · срок уточняется]")
    check(Paywall(null, false).badge(PaidView.BOTH, now) == "[платно · дата неизвестна]")
    check(Paywall(timestamp("2027-01-02T13:15:00Z"), true).badge(PaidView.DATE, now) ==
        "[платно до 02.01.2027 16:15]")
    val same = Reader({ JSONObject("""{"results":[
        {"id":41,"tome":1,"chapter":"41","pub_date":"2026-12-16","is_paid":true,"price":"20"},
        {"id":40,"tome":1,"chapter":"40","is_paid":true,"is_bought":true}
    ]}""") }) { JSONArray("""[{"id":85,"tome":1,"chapter":"41.0"},{"id":86,"tome":1,"chapter":"40"}]""") }
    val rows = same.entries(title, false, true)
    check(rows.size == 2 && rows.first().suffix == "#exmanga:85" && rows.last().suffix == "")
    check(rows.first().label(PaidView.BOTH, true, now).contains("[ост. 1 дн 2 ч]"))
    check(rows.first().label(PaidView.BOTH, false, now) == "Глава 41 [ExManga]")
    val card = cardDescription("Сюжет", "a(b)", rows, true, false)!!
    check(card.contains("Купить главу 41](https://remanga.org/manga/a%28b%29/41)") && !card.contains("/85"))
    check(!card.contains("Купить главу 40") && card.endsWith("Сюжет"))
    val purchased = Reader({ JSONObject("""{"is_paid":true,"is_bought":true,
        "pages":[{"link":"https://img.reimg.org/member.jpg"}]}""") }) { url ->
        check(url == "$EX/chapter?id=85")
        JSONArray("""[{"link":"https://exmanga.org/extra.jpg"}]""")
    }
    check(purchased.pages(41,true,85,true).single().endsWith("/member.jpg"))
    check(purchased.pages(41,true,85,false).single().endsWith("/extra.jpg"))
    check(purchased.pages(41,false,85,true).single().endsWith("/member.jpg"))
    val noExtra = Reader(re) { error("Unlisted chapter should not trigger ExManga") }
    check(runCatching { noExtra.pages(3,true) }.exceptionOrNull() is java.io.IOException)
    if (args.isNotEmpty()) {
        val live = Reader({ JSONObject(File(args[0],"chapter.json").readText()) }, { error("ex") })
        check(live.pages(21625,false).size==45)
    }
    println("Reader tests passed")
}
