package eu.kanade.tachiyomi.extension.ru.exmanga

import org.json.*
import java.io.File

private fun testCatalogCache() {
    var saved: String? = null
    var requests = 0
    var broken = false
    val time = 1700000000000L
    fun cache() = CatalogOptions({ saved }, { saved = it }) {
        requests++
        if (broken) return@CatalogOptions JSONObject("""{"content":{"categories":[]}}""")
        val response = JSONObject()
        for (key in listOf("types","categories","genres","status","translate_status","age_limit"))
            response.put(key, JSONArray().put(JSONObject().put("name","Test $requests").put("id",42)))
        JSONObject().put("content",response)
    }
    val original = cache().current(time)
    check(original["categories"]?.get("Test 1") == 42)
    val restored = cache()
    check(restored.current(time + WEEK_MS - 1) == original && requests == 1)
    check(restored.current(time + WEEK_MS)["categories"]?.get("Test 2") == 42 && requests == 2)
    broken = true
    val stale = restored.current(time + 2 * WEEK_MS)
    check(stale["categories"]?.get("Test 2") == 42 && requests == 3)
    check(restored.current(time + 2 * WEEK_MS + 100) == stale && requests == 3)
    check(CatalogOptions({ "bad" }, {}, { throw java.io.IOException() }).current(time)["categories"]?.size == 87)
}

fun main(args: Array<String>) {
    testCatalogCache()
    val paidFixture = JSONObject("""{"id":85,"title":91,"is_paid":true,"is_bought":true,"user":"secret","pages":[{"link":"https://img.reimg.org/1.jpg","token":"secret"}]}""")
    fun allowed(c: JSONObject) = runCatching { exportChapter(c, 85, 91) }.getOrNull()
    check(!checkNotNull(allowed(paidFixture)).toString().contains("secret"))
    for ((k,v) in listOf("id" to 15,"title" to 88,"is_paid" to false,"is_bought" to false,
        "is_bought" to "true","pages" to JSONArray())) {
        check(allowed(JSONObject(paidFixture.toString()).put(k,v)) == null)
    }
    for (url in listOf("https://img.reimg.org/a?token=x","https://exmanga.org/a","https://evil.invalid/a",
        "https://reimg.org.evil.invalid/a","https://a:b@reimg.org/a","http://reimg.org/a")) {
        paidFixture.getJSONArray("pages").getJSONObject(0).put("link",url)
        check(allowed(paidFixture) == null)
    }
    check(!missingChapter(JSONArray("""[{"id":"85"}]"""),85))
    check(!missingChapter(JSONArray("""[{}]"""),85))
    check(missingChapter(JSONArray("""[{"id":86}]"""),85))
    println("Chapter sharing checks passed")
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
    check(rows.size == 2 && rows.first().exId == 85L && rows.last().exId == null)
    check(rows.first().label(PaidView.BOTH, true, now).contains("ReManga с 16.12 · 1 д 2 ч"))
    check(rows.first().label(PaidView.BOTH, false, now) == "Том 1 · Гл. 41 [ExManga]")
    val card = cardDescription("Сюжет", "a(b)", rows, true, false, now = now)!!
    check(card.contains("Купить главу 41](https://remanga.org/manga/a%28b%29/41)") && !card.contains("a%28b%29/85"))
    check(!card.contains("Купить главу 40") && card.endsWith("Сюжет"))
    check(card.contains("1 из 2") && card.contains("**ExManga**") && card.contains("глава 41"))
    check(card.contains("20 монет") && card.contains("бесплатно с **16 декабря**"))
    fun iconFor(label: String) = card.lineSequence().single { label in it }
        .substringAfter("data:image/png;base64,").substringBefore("#20x20)")
    check(iconFor("**ReManga**") == ICON_REMANGA)
    check(iconFor("глава 41") == ICON_EXMANGA)
    check(iconFor("Купить главу 41") == ICON_COIN)
    check(setOf(ICON_REMANGA, ICON_EXMANGA, ICON_COIN).size == 3)
    val public = rows.map { it.copy(exId = null) }
    val summary = cardDescription(null, "a", public, false, false, now = now)!!
    check(summary.contains("Гл. 41 бесплатно с **16 декабря**") && summary.contains("без дополнений"))
    check(public.first().label(PaidView.BOTH, true, now).endsWith(" · 20 монет"))
    val future = public.first().copy(paywall = Paywall(timestamp("2027-01-26"), true, "22"))
    check(future.label(PaidView.BOTH, true, now).startsWith("Том 1 · Глава 41\n[платно до 26.01.2027]\n"))
    check(future.label(PaidView.BOTH, true, now, false).startsWith("Глава 41\n[платно до 26.01.2027]\n"))
    check(future.paywall?.cost() == "22 монеты")
    check(Paywall(null, true, "11").cost() == "11 монет")
    check(Paywall(null, true, "21").cost() == "21 монета")
    check(Paywall(null, true, "1.5").cost() == "1,5 монеты")
    check("0.00".coinAmount(true) == "0" && "0".coinAmount() == null)
    check("2.50".coinAmount(true)?.let(::coins) == "2,5 монеты")
    check(listOf("NaN", "-1", "", "2x", "1.001").all { it.coinAmount(true) == null })
    val volumes = Reader({ url ->
        when {
            "branch_id=3" in url -> JSONObject("""{"results":[
                {"id":15,"tome":3,"chapter":"6","purchase_type":3,"is_paid":true,"is_bought":true},
                {"id":14,"tome":2,"chapter":"4","purchase_type":3,"is_paid":true},
                {"id":13,"tome":2,"chapter":"3.2","purchase_type":3,"is_paid":true},
                {"id":12,"tome":1,"chapter":"3.1","purchase_type":3,"is_paid":true},
                {"id":11,"tome":1,"chapter":"0","purchase_type":3,"is_paid":true}
            ]}""")
            url == "$VOLUMES/3/" -> JSONObject("""{"content":[
                {"name":"Том 2","price":"549.00"},{"name":"Том 1","price":"579.00"},
                {"name":"Том 3","price":555,"is_bought":true},{"name":"Набор","price":123}
            ]}""")
            else -> error(url)
        }
    }) { JSONArray("""[{"id":13,"tome":2,"chapter":"3.2"}]""") }
    val books = volumes.entries(title, false, true)
    val offers = volumes.offers(books)
    check(offers.size == 3 && books.size == 5 && books[2].external)
    check(books[2].label(PaidView.BOTH, true, now).startsWith("Том 2 · Гл. 3.2 [ExManga]"))
    check(books[3].label(PaidView.BOTH, true, now).startsWith("Том 1 · Глава 3.1"))
    check(books[0].paywall == null && "платный том" in books[1].label(PaidView.BOTH, true, now))
    val sale = cardDescription(null, "a", books, false, false, offers = offers, balance = TitleBalance("0"))!!
    check("Баланс ReManga" in sale.lineSequence().first() && "0 монет" in sale.lineSequence().first())
    val onlyBalance = cardDescription("Сюжет", "a", emptyList(), false, false, showSummary = false,
        showBuy = false, balance = TitleBalance("579"))!!
    check("579 монет" in onlyBalance.lineSequence().first() && onlyBalance.endsWith("Сюжет"))
    check("579 монет за том" in sale && "549 монет за том" in sale && "555 монет" !in sale)
    check("[Том 1]($SITE/manga/a/11)" in sale && "[Том 2]($SITE/manga/a/13)" in sale)
    check("0–3.1" in sale && "3.2–4" in sale && "Не хватает 579 монет" in sale)
    val partial = cardDescription(null, "a", books, false, false, offers = offers, balance = TitleBalance("550"))!!
    check("Не хватает 29 монет" in partial && partial.split("Не хватает").size == 2)
    val compactBooks = cardDescription(null, "a", books, false, false, offers = offers, volumeGuide = false)!!
    check("0–3.1" !in compactBooks && "[Том 1]" in compactBooks && "Не хватает" !in compactBooks)
    val openBooks = books.map { it.copy(soldByVolume = false, paywall = null, exId = null) }
    val guide = cardDescription(null, "a", openBooks, false, false, showBuy = false)!!
    check("0–3.1" in guide && "[Том 2]($SITE/manga/a/13)" in guide && "монет" !in guide)
    check("Тома на ReManga" !in cardDescription(null,"a",openBooks,false,false,volumeGuide=false)!!)
    check("Куплено" in sale && "Купить главу" !in sale && "0 монет" in sale)
    check("Тома на ReManga" !in cardDescription(null, "a", books, false, false, showBuy = false)!!)
    val noPrices = Reader({ throw java.io.IOException() }) { error("no history") }.offers(books)
    check(noPrices.isEmpty())
    val fallback = cardDescription(null, "a", books, false, false, offers = noPrices)!!
    check("Цена на сайте" in fallback && "/a/chapters)" in fallback && "0 монет" !in fallback)
    val failed = cardDescription(null, "a", public, false, false, exFailed = true, now = now)!!
    check("нет ответа" in failed && "без дополнений" !in failed)
    check("ExManga" !in cardDescription(null, "a", public, false, false, useEx = false, now = now)!!)
    val many = (1L..500L).map { future.copy(id = it, number = it.toString()) }
    val limited = cardDescription("Сюжет", "a", many, true, false, now = now)!!
    check(limited.length < 16000 && limited.contains("/a/main)") && limited.endsWith("Сюжет"))
    var errors = 0
    offline.entries(title, false, true) { errors++ }
    malformed.entries(title, false, true) { errors++ }
    reader.entries(title, false, true) { errors++ }
    check(errors == 2)
    val extras = (256L downTo 252L).map {
        Entry(it, it.toString(), "", "Team", 0L, "4", Paywall(timestamp("2026-12-15")!! + (it - 252) * 86400000L, true, "20"), it)
    }
    fun display(list: List<Entry>, guest: Boolean = false, buys: Boolean = true) =
        cardDescription("Сюжет", "hero", list, false, false, now = now, guest = guest, buyExternal = buys)!!
    val hero = display(extras)
    fun withBalance(amount: String) = cardDescription(null, "a", extras, false, false,
        now = now, balance = TitleBalance(amount))!!
    check("Не хватает 0,1 монеты" in withBalance("19.9") && "Не хватает" !in withBalance("20"))
    check("Не хватает 1 монеты" in withBalance("19"))
    check("главы 252–256" in hero && "Гл. 252 бесплатно с **15 декабря**" in hero && "по 20 монет" in hero)
    check(extras.all { "[${it.number}](https://remanga.org/manga/hero/${it.id})" in hero })
    check("нужен вход" in display(extras, guest = true))
    check("Купить" !in display(extras, buys = false) && "бесплатно с" in display(extras, buys = false))
    check("252–256" !in display(extras.filter { it.id != 254L }))
    check("252–256" !in display(extras.map { if (it.id == 252L) it.copy(volume = "3") else it }))
    val futureExtra = future.copy(exId = future.id)
    check(futureExtra.label(PaidView.BOTH, true, now).contains("ReManga с 26.01 · 42 д 2 ч"))
    check(futureExtra.label(PaidView.DATE, true, now).endsWith("ReManga с 26.01"))
    check(futureExtra.label(PaidView.LEFT, true, now).endsWith("ReManga · ост. 42 дн 2 ч"))
    check(futureExtra.label(PaidView.MARK, true, now).endsWith("ReManga · платно"))
    val mixed = display(extras.drop(1) + extras.first().copy(paywall = Paywall(now + 10000, true, "10")))
    check("по 20 монет" !in mixed && "10 монет" in mixed && "20 монет" in mixed)
    check(cleanSynopsis("""<p dir="ltr"><span style="white-space: pre-wrap;">Дейви &amp; Ко</span></p><p>Текст</p>""") == "Дейви & Ко\n\nТекст")
    check(cleanSynopsis("<p><br/></p>") == null)
    val purchased = Reader({ JSONObject("""{"is_paid":true,"is_bought":true,
        "pages":[{"link":"https://img.reimg.org/member.jpg"}]}""") }) { url ->
        check(url == "$EX/chapter?id=85")
        JSONArray("""[{"link":"https://exmanga.org/extra.jpg"}]""")
    }
    val marked = mutableListOf<Long>()
    check(purchased.pages(41,true,85,true) { marked += it }.single().endsWith("/member.jpg"))
    check(purchased.pages(41,true,85,false) { marked += it }.single().endsWith("/extra.jpg"))
    check(purchased.pages(41,false,85,true).single().endsWith("/member.jpg"))
    for (response in listOf("{}", """{"pages":[]}""", """{"pages":[[]]}""",
        """{"pages":[{"link":"https://img.reimg.org/one.jpg"},{}]}""")) {
        val attempts = mutableListOf<String>()
        val fallbackReader = Reader({ attempts += it; JSONObject(response) }) {
            attempts += it
            JSONArray("""[{"link":"https://exmanga.org/extra.jpg"}]""")
        }
        check(fallbackReader.pages(41,true,85,true) { marked += it } == listOf("https://exmanga.org/extra.jpg"))
        check(attempts == listOf("$API/titles/chapters/41/", "$EX/chapter?id=85"))
    }
    val exMissing = Reader({ JSONObject("""{"pages":[{"link":"https://img.reimg.org/open.jpg"}]}""") }) {
        throw java.io.IOException("ExManga недоступна")
    }
    check(exMissing.pages(41,true,85,false,matched=true) { marked += it }.single().endsWith("/open.jpg"))
    check(runCatching { exMissing.pages(85,true,85,false,matched=false) }.isFailure)
    val ambiguous = Reader({ JSONObject("""{"pages":[{"link":"https://exmanga.org/a"}]}""") }) { error("ex") }
    ambiguous.pages(99,false) { marked += it }
    val mirrored = Reader({ error("re") }) { JSONArray("""[{"link":"https://img.reimg.org/b"}]""") }
    mirrored.pages(12,true,12) { marked += it }
    check(marked == listOf(41L,41L))
    val bothEmpty = Reader({ JSONObject() }) { JSONArray() }
    val problem = runCatching { bothEmpty.pages(41,true,85,true) }.exceptionOrNull()?.message.orEmpty()
    check("ExManga" in problem && "ReManga" in problem)
    val calls = mutableListOf<String>()
    val stale = Reader({ JSONObject("""{"is_paid":true,"price":"20"}""") }) { url ->
        calls += url
        when (url) {
            "$EX/manga/history?dir=a" -> JSONArray("""[{"id":42,"chapter":"41"}]""")
            "$EX/chapter?id=42" -> JSONArray("""[{"link":"https://exmanga.org/42.jpg"}]""")
            else -> error("Never guess ExManga IDs")
        }
    }
    check(runCatching { stale.pages(42, false, dir = "a") }.isFailure && calls.isEmpty())
    check(runCatching { stale.pages(41, true, dir = "a") }.isFailure && calls.size == 1)
    check(stale.pages(42, true, dir = "a").single().endsWith("/42.jpg") && calls.size == 3)
    val noExtra = Reader(re) { error("Unlisted chapter should not trigger ExManga") }
    check(runCatching { noExtra.pages(3,true) }.exceptionOrNull() is java.io.IOException)
    if (args.isNotEmpty()) {
        val live = Reader({ JSONObject(File(args[0],"chapter.json").readText()) }, { error("ex") })
        check(live.pages(21625,false).size==45)
    }
    println("Reader tests passed")
}
