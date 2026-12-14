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
    check(reader.entries(title,false,false).single().number=="2.5")
    check(runCatching { reader.pages(3,false) }.isFailure && count==0)
    check(reader.entries(title,true,true).map { it.id }==listOf(3L,2L,1L))
    check(reader.pages(3,true)==listOf("https://exmanga.org/a?x=1","https://exmanga.org/b"))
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
    check(onlyEx.pages(4,true,true).single() == "https://exmanga.org/page")
    check(runCatching { onlyEx.pages(4,false,true) }.exceptionOrNull() is java.io.IOException)
    val offline = Reader(re) { throw java.io.IOException("offline") }
    check(offline.entries(title, true, true).map { it.id } == listOf(2L, 1L))
    val malformed = Reader(re) { JSONObject() }
    check(malformed.entries(title, false, true).single().id == 2L)
    val paidOnly = Reader({ JSONObject("""{"results":[{"id":3,"is_paid":true}]}""") }) {
        throw java.io.IOException("offline")
    }
    check(runCatching { paidOnly.entries(title, false, true) }.exceptionOrNull()?.message == "offline")
    check(runCatching { Reader({JSONObject("""{"pages":[[{"link":"https://evil.example.com/a"}]]}""")},{error("ex")}).pages(1,false) }.isFailure)
    check(runCatching { Reader({JSONObject("""{"results":[{"id":1}],"next":1}""")},{error("ex")}).entries(title,false,false) }.isFailure)
    if (args.isNotEmpty()) {
        val live = Reader({ JSONObject(File(args[0],"chapter.json").readText()) }, { error("ex") })
        check(live.pages(21625,false).size==45)
    }
    println("Reader tests passed")
}
