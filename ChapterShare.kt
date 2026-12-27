package eu.kanade.tachiyomi.extension.ru.exmanga

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

// Never serialize the raw account response or forward signed URLs.
internal fun exportChapter(data: JSONObject, chapter: Long, title: Long): JSONObject? {
    if (chapter <= 0 || title <= 0 || data.opt("is_paid") != true || data.opt("is_bought") != true ||
        data.text("id").toLongOrNull() != chapter) return null
    val owner = data.optJSONObject("title")?.text("id") ?: data.text("title").ifEmpty { data.text("title_id") }
    if (owner.toLongOrNull() != title) return null
    val pages = data.optJSONArray("pages") ?: return null
    if (pages.length() !in 1..1000) return null
    fun part(obj: JSONObject): JSONObject {
        val link = obj.getString("link")
        val u = link.toHttpUrl()
        require(link.length <= 2048 && u.isHttps && u.port == 443 && u.username.isEmpty() &&
            u.password.isEmpty() && u.query == null && u.fragment == null &&
            listOf("remanga.org", "reimg.org", "reimg2.org").any { u.host == it || u.host.endsWith(".$it") })
        val result = JSONObject().put("link", u.toString())
        for (k in listOf("id", "height", "width", "page", "index"))
            (obj.opt(k) as? Number)?.let { result.put(k, it) }
        return result
    }
    val clean = JSONArray()
    for (i in 0 until pages.length()) {
        val group = pages.optJSONArray(i)
        if (group == null) clean.put(part(pages.getJSONObject(i))) else {
            if (group.length() !in 1..100) return null
            val row = JSONArray()
            for (j in 0 until group.length()) row.put(part(group.getJSONObject(j)))
            clean.put(row)
        }
    }
    val out = JSONObject().put("id", chapter).put("title", title).put("pages", clean)
        .put("is_paid", true).put("is_bought", true)
    for (k in listOf("chapter", "tome", "branch", "branch_id", "ordering", "upload_date", "pub_date")) {
        val v = data.opt(k)
        if (v is Number || (v is String && v.length <= 64 && v.matches(Regex("[0-9T:Z +./-]+")))) out.put(k,v)
    }
    return out.takeIf { it.toString().length <= 1000000 }
}

internal fun missingChapter(history: JSONArray, id: Long): Boolean {
    for (i in 0 until history.length()) {
        val known = history.optJSONObject(i)?.text("id")?.toLongOrNull() ?: return false
        if (known <= 0 || known == id) return false
    }
    return true
}
