import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kanade.tachiyomi.network.NetworkHelper;
import kotlin.LazyKt;
import mextensionserver.MainKt;
import mextensionserver.controller.JsonResponses;
import mextensionserver.impl.MExtensionServerLoader;
import mextensionserver.impl.MihonInvoker;
import mextensionserver.model.DataBody;
import okhttp3.*;
import uy.kohesive.injekt.InjektKt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

// Run the DEX through Kuchie's server with its actual Android and Injekt bindings.
class KuchieTest {
    private static final ObjectMapper json = JsonResponses.INSTANCE.getMapper();

    private static JsonNode invoke(String apk, String request) throws Exception {
        DataBody data = json.readValue(request, DataBody.class);
        var invocation = MExtensionServerLoader.INSTANCE.invokeWithExtension(
            apk, null, ext -> MihonInvoker.INSTANCE.invokeMethod(ext, data));
        return json.valueToTree(invocation.getResult());
    }

    private static JsonNode change(String apk, String key, String value) throws Exception {
        return invoke(apk, """
            {"method":"setPreferenceManga","preferences":[
                {"key":"%s","editTextPreference":{"value":"%s","text":"%s"}},
                {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"%s"}]}
            """.formatted(key, value, value, key));
    }

    private static JsonNode pref(JsonNode preferences, String key) {
        for (var item : preferences)
            if (item.path("key").asText().equals(key)) return item;
        throw new AssertionError("Missing preference " + key);
    }

    private static JsonNode toggle(String apk, String key, boolean value) throws Exception {
        return invoke(apk, """
            {"method":"setPreferenceManga","preferences":[
                {"key":"%s","switchPreferenceCompat":{"value":%s}},
                {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"%s"}]}
            """.formatted(key, value, key));
    }

    private static JsonNode action(String apk, String key) throws Exception {
        var result = invoke(apk, """
            {"method":"setPreferenceManga","preferences":[
                {"key":"%s","checkBoxPreference":{"value":true}},
                {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"%s"}]}
            """.formatted(key, key));
        if (pref(result, key).at("/checkBoxPreference/value").asBoolean(true))
            throw new AssertionError("Action remained checked");
        assertPrivate(result);
        return result;
    }

    private static void assertPrivate(JsonNode settings) {
        String data = settings.toString();
        if (data.contains("fixture-session") || data.contains("test-only") || data.contains("demo@example.invalid")
            || data.contains("profile-name") || !pref(settings,"ex_password").at("/editTextPreference/value").asText().isEmpty())
            throw new AssertionError("Sensitive data in settings");
    }

    private static final String SETTINGS = "{\"method\":\"preferencesManga\"}";
    private static int profileChecks;
    private static int profileCode = 200;
    private static boolean rejectHistory;
    private static boolean authenticated;
    private static int expiredRequests;
    private static int checks;
    private static String balance = "\"1250.50\"";
    private static final String CHECK = """
        {"method":"setPreferenceManga","preferences":[
          {"key":"re_check","checkBoxPreference":{"value":true}},
          {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"re_check"}]}
        """;
    private static final String LIST = """
        {"method":"getChapterList","mangaData":{"url":"/manga/demo","title":"Demo"}}
        """;

    private static void browserLogin(NetworkHelper network, String name, String value) {
        network.getCookieJar().addCookie(new Cookie.Builder().name(name).value(value)
            .domain("remanga.org").path("/").build());
    }

    private static void signIn(String apk) throws Exception {
        assertPrivate(change(apk, "ex_email", "demo@example.invalid"));
        var result = change(apk, "ex_password", "test-only");
        assertPrivate(result);
        if (!result.toString().contains("Вход выполнен") || result.toString().contains("не удалось"))
            throw new AssertionError("ExManga sign-in or storage failed");
    }

    // Each phase runs in a new process. No session or preference objects are shared.
    private static void testRestart(String apk, String phase) throws Exception {
        var start = invoke(apk, SETTINGS);
        assertPrivate(start);
        if (profileChecks != 0) throw new AssertionError("Rendering settings made a network request");
        switch (phase) {
            case "restore" -> {
                if (!start.toString().contains("Сеанс восстановлен") || start.toString().contains("Вы вошли в ExManga"))
                    throw new AssertionError("Restored login should need verification");
                invoke(apk, LIST);
                invoke(apk, LIST);
                if (profileChecks != 1 || !authenticated) throw new AssertionError("Automatic verification");
                var checked = action(apk, "ex_check");
                if (!checked.toString().contains("Вход подтверждён сервером ExManga") || profileChecks != 2)
                    throw new AssertionError("Manual check");
                if (!pref(checked, "ex_check").at("/checkBoxPreference/summary").asText().contains("МСК"))
                    throw new AssertionError("Missing check time");
                rejectHistory = true;
                invoke(apk, LIST);
                rejectHistory = false;
                invoke(apk, LIST);
                if (!authenticated || profileChecks != 3) throw new AssertionError("History rejection logged out a valid user");
                for (int failure : new int[]{503, -1, -2}) {
                    profileCode = failure;
                    if (!action(apk, "ex_check").toString().contains("Не удалось проверить"))
                        throw new AssertionError("Unavailable profile");
                    invoke(apk, LIST);
                    if (!authenticated) throw new AssertionError("Lost session on temporary error");
                }
            }
            case "expire" -> {
                profileCode = 401;
                if (!action(apk, "ex_check").toString().contains("истёк") || profileChecks != 1)
                    throw new AssertionError("Expired login not cleared");
                invoke(apk, LIST);
                if (authenticated) throw new AssertionError("Rejected session used");
            }
            case "forget" -> {
                invoke(apk, LIST);
                if (authenticated || profileChecks != 0) throw new AssertionError("Expired login restored");
                signIn(apk);
                profileCode = -3;
                if (!action(apk, "ex_check").toString().contains("истёк")) throw new AssertionError("JSON 401");
                signIn(apk);
                var loggedOut = action(apk, "ex_logout");
                if (!loggedOut.toString().contains("Вы вышли") || !pref(loggedOut,"ex").at("/switchPreferenceCompat/value").asBoolean())
                    throw new AssertionError("Logout disabled source");
                invoke(apk, LIST);
                if (authenticated) throw new AssertionError("Session survived explicit logout");
                signIn(apk);
                toggle(apk, "ex_remember", false);
                invoke(apk, LIST);
                if (!authenticated) throw new AssertionError("Opt-out should keep in-memory session");
            }
            case "guest" -> {
                invoke(apk, LIST);
                if (authenticated || profileChecks != 0 || pref(start, "ex_remember").at("/switchPreferenceCompat/value").asBoolean())
                    throw new AssertionError("Memory-only login persisted");
                int before = profileChecks;
                if (!action(apk, "ex_check").toString().contains("Нет активного") || before != profileChecks)
                    throw new AssertionError("Guest check");
            }
            default -> throw new AssertionError(phase);
        }
        System.out.println("Kuchie restart test passed " + phase);
    }

    private static volatile int attempts;
    private static volatile int contributions;
    private static int writes, forms, sections, previews;

    private static JsonNode choose(String apk, JsonNode settings, String key, int index) throws Exception {
        JsonNode values = pref(settings, key).at("/listPreference/entryValues");
        if (values.size() <= index) throw new AssertionError(key + " missing option " + index + " " + values);
        return invoke(apk, """
            {"method":"setPreferenceManga","preferences":[
              {"key":"%s","listPreference":{"valueIndex":%d,"entryValues":%s}},
              {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"%s"}]}
            """.formatted(key, index, values, key));
    }

    private static void testSync(String apk) throws Exception {
        var filters = invoke(apk, """
            {"method":"filtersManga"}
            """);
        var raw = filters.toString();
        if (!raw.contains("Манхва") || !raw.contains("Категории") || raw.contains("по названию")
            || raw.contains("закладки ExManga") || !filters.at("/0/values/2").asText().equals("Читаю")
            || !filters.at("/0/values/3").asText().equals("В планах"))
            throw new AssertionError("Wrong bookmark options " + filters.path(0));
        for (var field : filters) {
            if ("Категория 1".equals(field.path("name").asText()) &&
                (!field.path("state").isInt() || !field.at("/values/1").asText().equals("Алхимия")))
                throw new AssertionError("Expected fixed menu");
        }
        var first = invoke(apk, """
            {"method":"getPopularManga","page":1}
            """);
        if (first.path("mangas").size() != 3 || !first.at("/mangas/0/title").asText().equals("[Читаю] Demo")
            || !first.at("/mangas/1/title").asText().equals("[В планах] Other")
            || !first.at("/mangas/2/title").asText().equals("Other 2"))
            throw new AssertionError("Unexpected preview " + first);
        var later = invoke(apk, """
            {"method":"getPopularManga","page":2}
            """);
        if (later.path("mangas").size() != 1 || later.toString().contains("/manga/other"))
            throw new AssertionError("Repeated preview");
        toggle(apk, "re_preview", false);
        if (invoke(apk, """
            {"method":"getPopularManga","page":1}
            """).toString().contains("[Читаю]")) throw new AssertionError("Hidden preview");
        toggle(apk, "re_preview", true);
        if (!invoke(apk, """
            {"method":"filtersManga"}
            """).equals(filters)) throw new AssertionError("Reopened filters changed");
        var result = invoke(apk, """
            {"method":"getSearchManga","page":2,"search":"Поиск","filterList":[
              {"name":"Закладки ReManga","type":"Select","stateInt":2},
              {"name":"Категория 1","type":"Select","stateInt":1},
              {"name":"Категория 2","type":"Select","stateInt":1},
              {"name":"Исключить категорию 1","type":"Select","stateInt":2},
              {"name":"Рейтинг от","type":"Text","stateString":"8,5"},
              {"name":"Сортировка","type":"Select","stateInt":3},
              {"name":"Тип","type":"Group","stateList":[{"name":"Манхва","stateInt":1},{"name":"Манга","stateInt":2}]},
              {"name":"Жанры","type":"Group","stateList":[{"name":"Экшен","stateInt":1},{"name":"Фэнтези","stateInt":1}]}
            ]}
            """);
        if (!result.toString().contains("/manga/demo")) throw new AssertionError(result);
        if (forms != 1 || sections != 1 || previews != 1) throw new AssertionError("Repeated catalog requests");
        String sharing = "ex_share_all_v19";
        var initial = invoke(apk, SETTINGS);
        if (initial.toString().contains("ex_contribute") ||
            pref(initial, sharing).at("/switchPreferenceCompat/value").asBoolean(true))
            throw new AssertionError("Expected opt-in switch");
        String paid = """
            {"method":"getPageList","chapterData":{"url":"/manga/demo/789","name":"Member"}}
            """;
        if (contributions != 0) throw new AssertionError("Unexpected upload");
        invoke(apk, paid.replace("789","790"));
        toggle(apk, sharing, true);
        if (!pref(invoke(apk, SETTINGS), sharing).at("/switchPreferenceCompat/value").asBoolean())
            throw new AssertionError("Switch did not persist");
        invoke(apk, paid);
        invoke(apk, paid);
        for (int i=0; i<100 && contributions==0; i++) Thread.sleep(25);
        if (contributions != 1) throw new AssertionError("Expected one upload: " +
            pref(invoke(apk, SETTINGS),sharing));
        toggle(apk, sharing, false);
        if (pref(invoke(apk, SETTINGS), sharing).at("/switchPreferenceCompat/value").asBoolean(true))
            throw new AssertionError("Switch stayed on");
        invoke(apk, paid.replace("789","790"));
        var selected = choose(apk, invoke(apk, SETTINGS), "re_title", 1);
        var pending = choose(apk, selected, "re_shelf", 1);
        if (writes != 0 || !pending.toString().contains("Подтвердить")) throw new AssertionError("Preview");
        choose(apk, pending, "re_send", 1);
        choose(apk, pending, "re_send", 1);
        if (writes != 1) throw new AssertionError("Bookmark replay");
        var invalid = change(apk, "re_read", "3-4");
        if (!invalid.toString().contains("не найдена")) throw new AssertionError("Missing chapter");
        var preview = change(apk, "re_read", "2.5, 3-3, 3");
        if (writes != 1 || !preview.toString().contains("Прочитано (1)")) throw new AssertionError("Read preview");
        choose(apk, preview, "re_send", 1);
        if (writes != 2) throw new AssertionError("Read count");
        if (!change(apk, "re_read", "3").toString().contains("уже прочитаны"))
            throw new AssertionError("A successful change should not be offered again");
        var stale = choose(apk, invoke(apk, SETTINGS), "re_shelf", 2);
        toggle(apk, "re_web", false);
        choose(apk, stale, "re_send", 1);
        var guest = invoke(apk, """
            {"method":"filtersManga"}
            """);
        if (guest.toString().contains("В планах") || guest.toString().contains("Читаю"))
            throw new AssertionError("Private sections visible after logout");
        toggle(apk, "re_web", true);
        if (writes != 2) throw new AssertionError("Write after logout");
    }

    private static void testReManga(NetworkHelper network, String apk) throws Exception {
        var jar = network.getCookieJar();
        jar.clear();
        if (!invoke(apk, CHECK).toString().contains("глобус") || checks != 0)
            throw new AssertionError("Missing WebView instructions");
        browserLogin(network, "auth%3Atoken", "%22demo%2Bbrowser%22");
        var status = invoke(apk, CHECK);
        if (!status.toString().contains("Вход подтверждён") || checks != 1
            || !status.toString().contains("Баланс ReManga · 1250,5 монеты")
            || status.toString().contains("demo+browser") || status.toString().contains("private-name")
            || pref(status, "re_check").at("/checkBoxPreference/value").asBoolean(true))
            throw new AssertionError("Incorrect WebView status");
        String details = LIST.replace("getChapterList", "getDetailsManga");
        var firstLine = invoke(apk, details).path("description").asText().lines().findFirst().orElseThrow();
        if (!firstLine.contains("Баланс ReManga") || !firstLine.contains("1250,5 монеты") || checks != 2)
            throw new AssertionError("Balance missing from first line by default");
        toggle(apk, "card_balance", false);
        if (invoke(apk, details).path("description").asText().contains("Баланс") || checks != 2)
            throw new AssertionError("Disabled balance was fetched or displayed");
        toggle(apk, "card_balance", true);
        if (!invoke(apk, details).path("description").asText().contains("1250,5 монеты") || checks != 3)
            throw new AssertionError("Balance not refreshed");
        balance = "0";
        if (!invoke(apk, details).path("description").asText().contains("0 монет"))
            throw new AssertionError("Zero balance");
        balance = "null";
        var missing = invoke(apk, details).path("description").asText();
        if (!missing.contains("Нет данных от ReManga") || missing.contains("0 монет")
            || !invoke(apk, SETTINGS).toString().contains("не сообщил баланс"))
            throw new AssertionError("Missing balance replaced by zero");
        balance = "579";
        if (!invoke(apk, CHECK).toString().contains("579 монет")) throw new AssertionError("Account refresh");
        var chapters = invoke(apk, LIST);
        if (chapters.size() != 3 || !"/manga/demo/789".equals(chapters.at("/0/url").asText())
            || !authenticated) throw new AssertionError("Independent logins and purchased chapter");
        if (invoke(apk, """
            {"method":"getPageList","chapterData":{"url":"/manga/demo/789","name":"Member"}}
            """).toString().contains("browser")) throw new AssertionError("Session in page response");
        if (!chapters.toString().contains("Прочитано на ReManga")) throw new AssertionError("No read marker");
        testSync(apk);
        String get = "{\"method\":\"getPageList\",\"chapterData\":{\"url\":\"%s\",\"name\":\"Member\"}}";
        toggle(apk, "re_auto_read", true);
        String ticket = invoke(apk, get.formatted("/manga/demo/789")).at("/0/url").asText();
        if (!ticket.startsWith("/kuchie-read/") || writes != 2) throw new AssertionError("Preload " + ticket);
        invoke(apk, get.formatted(ticket));
        invoke(apk, get.formatted(ticket));
        if (writes != 3) throw new AssertionError("Completion");
        String old = invoke(apk, get.formatted("/manga/demo/789")).at("/0/url").asText();
        toggle(apk, "re_auto_read", false);
        invoke(apk, get.formatted(old));
        if (writes != 3) throw new AssertionError("Disabled");
        for (boolean web : new boolean[]{false, true}) {
            invoke(apk, """
                {"method":"setPreferenceManga","preferences":[
                    {"key":"re_web","switchPreferenceCompat":{"value":%s}},
                    {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"re_web"}]}
                """.formatted(web));
            if (invoke(apk, LIST).size() != (web ? 3 : 2) || !authenticated)
                throw new AssertionError("Guest mode changed the wrong source");
            if (invoke(apk, SETTINGS).toString().contains("579 монет"))
                throw new AssertionError("Balance persisted after changing session");
        }
        browserLogin(network, "auth%3Atoken", "expired");
        if (invoke(apk, LIST).size() != 2 || expiredRequests != 1) throw new AssertionError("Guest retry");
        if (!invoke(apk, "{\"method\":\"preferencesManga\"}").toString().contains("отклонила"))
            throw new AssertionError("Expired session status");
        if (!invoke(apk, details).path("description").asText().contains("Повторите вход в WebView")
            || expiredRequests != 1) throw new AssertionError("Expired balance was reused or retried");
        jar.clear();
        browserLogin(network, "auth:token", "demo+browser");
        if (invoke(apk, LIST).size() != 3) throw new AssertionError("New browser login");
        jar.clear();
        browserLogin(network, "auth:token", "%ZZ");
        if (invoke(apk, LIST).size() != 2) throw new AssertionError("Invalid cookie");
        jar.clear();
        if (invoke(apk, LIST).size() != 2) throw new AssertionError("Browser logout");
    }

    private static int paidLoads;
    private static boolean newlyFree;
    private static boolean emptyRePages;
    private static boolean emptyExPages;

    private static void testPaid(String apk, JsonNode preferences) throws Exception {
        String list = LIST.replace("demo", "paid");
        String details = list.replace("getChapterList", "getDetailsManga");
        var data = invoke(apk, list);
        if (data.size() != 4 || !data.at("/0/name").asText().contains("платно до 22.12")
            || !data.at("/1/name").asText().contains("[ExManga]")
            || data.at("/2/name").asText().contains("платно")) throw new AssertionError(data);
        var desc = invoke(apk, details).path("description").asText();
        if (paidLoads != 1 || !desc.contains("2 из 4") || !desc.contains("40 · нужен вход")
            || !desc.contains("20 монет") || desc.split("data:image/png;base64,").length != 7
            || !desc.lines().findFirst().orElseThrow().contains("Войдите через WebView") || checks != 0)
            throw new AssertionError("Summary or paired request failed");
        if (!desc.contains("Купить главу 41](https://remanga.org/manga/paid/457)")
            || !desc.contains("Купить главу 40](https://remanga.org/manga/paid/456)")
            || desc.contains("/paid/455") || !desc.contains("Настройки") || !desc.endsWith("Описание"))
            throw new AssertionError(desc);
        if (!invoke(apk, """
            {"method":"getChapterUrl","chapterData":{"url":"/manga/paid/456#exmanga","name":"Extra"}}
            """).asText().equals("https://remanga.org/manga/paid/456")) throw new AssertionError("Website URL");
        // ID stability follows Kuchie _stableLocator. Switch to a free ReManga
        // chapter, then back, without changing the persistent part of the URL.
        String extra = data.at("/1/url").asText();
        if (!extra.startsWith("/manga/paid/456|mangayomi-memo|")) throw new AssertionError(extra);
        var pageCall = """
            {"method":"getPageList","chapterData":{"url":"%s","name":"Chapter 40"}}
            """;
        for (String id : new String[]{extra, "/manga/paid/456#exmanga", "/manga/paid/456#exmanga:456"}) {
            if (!invoke(apk, pageCall.formatted(id)).at("/0/imageUrl").asText().endsWith("/extra.jpg"))
                throw new AssertionError("ExManga routing");
        }
        if (!invoke(apk, pageCall.formatted("/manga/paid/456")).at("/0/imageUrl").asText().endsWith("/extra.jpg"))
            throw new AssertionError("Recheck exact history ID for old chapter links");
        emptyRePages = true;
        if (!invoke(apk, pageCall.formatted(extra)).at("/0/imageUrl").asText().endsWith("/extra.jpg"))
            throw new AssertionError("Empty ReManga response did not switch to ExManga");
        emptyRePages = false;
        newlyFree = true;
        toggle(apk, "check_purchase", false);
        emptyExPages = true;
        if (!invoke(apk, pageCall.formatted(extra)).at("/0/imageUrl").asText().endsWith("/free.jpg"))
            throw new AssertionError("Matched chapter did not fall back to ReManga");
        emptyExPages = false;
        toggle(apk, "check_purchase", true);
        String free = invoke(apk, list).at("/1/url").asText();
        if (!free.equals(extra.substring(0, extra.indexOf('|'))) ||
            !invoke(apk, pageCall.formatted(free)).at("/0/imageUrl").asText().endsWith("/free.jpg"))
            throw new AssertionError("Source transition");
        newlyFree = false;
        if (!invoke(apk, list).at("/1/url").asText().equals(extra) || paidLoads != 3)
            throw new AssertionError("Manual refresh was cached");
        toggle(apk, "buy_ex", false);
        var filtered = invoke(apk, details).path("description").asText();
        if (filtered.contains("/paid/456)") || !filtered.contains("/paid/457)") || !filtered.contains("40 · нужен вход"))
            throw new AssertionError("Optional purchase links for matching chapters");
        toggle(apk, "buy_ex", true);
        toggle(apk, "card_summary", false);
        toggle(apk, "buy_links", false);
        toggle(apk, "card_help", false);
        toggle(apk, "card_balance", false);
        if (!invoke(apk, details).path("description").asText().equals("Описание"))
            throw new AssertionError("Disabled card links");
        toggle(apk, "card_balance", true);
        toggle(apk, "card_summary", true);
        toggle(apk, "buy_links", true);
        toggle(apk, "card_help", true);
        toggle(apk, "ex_date", false);
        if (!invoke(apk, list).at("/1/name").asText().equals("Глава 40 [ExManga]"))
            throw new AssertionError("Dates hidden on ExManga");
        toggle(apk, "ex_date", true);
        var choices = pref(preferences,"paid_view").path("listPreference");
        if (choices.path("valueIndex").asInt(-1) != 0 || choices.path("entryValues").size() != 5)
            throw new AssertionError(choices);
        String locked = list.replace("/manga/paid", "/manga/hidden");
        if (invoke(apk, locked).size()!=38) throw new AssertionError("Initial paid list");
        for (int i : new int[]{1, 2, 3, 4, 0}) {
            var changed = invoke(apk, """
                {"method":"setPreferenceManga","preferences":[
                    {"key":"paid_view","listPreference":{"valueIndex":%d,"entryValues":%s}},
                    {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"paid_view"}]}
                """.formatted(i, choices.path("entryValues")));
            if (pref(changed,"paid_view").at("/listPreference/valueIndex").asInt(-1) != i)
                throw new AssertionError(changed);
            var rows = invoke(apk, list);
            String top = rows.at("/0/name").asText();
            if (i == 4) {
                if (rows.size() != 2 || !top.equals("Глава 39")) throw new AssertionError(rows);
                String hidden = details.replace("/manga/paid", "/manga/hidden");
                var card = invoke(apk, hidden).path("description").asText();
                if (card.contains("[Том ") || !card.contains("0 из 38")) throw new AssertionError("Hidden volume links");
                var empty = invoke(apk, locked);
                if (!empty.isArray() || empty.size() != 0) throw new AssertionError("Expected [] " + empty);
                if (!invoke(apk, hidden).path("description").asText().contains("Все главы скрыты фильтром")
                    || invoke(apk, details).path("description").asText().contains("Все главы скрыты фильтром"))
                    throw new AssertionError("Wrong empty list explanation");
            } else if (i == 0 && invoke(apk, locked).size() != 38) throw new AssertionError("Restore paid list");
            else if (rows.size() != 4 || top.contains("до ") != (i == 0 || i == 1)
                    || top.contains("ост.") != (i == 0 || i == 2)
                    || !rows.at("/0/url").equals(data.at("/0/url"))) throw new AssertionError(rows);
        }
    }

    private static String fixture(HttpUrl url) throws IOException {
        if (url.host().equals("exmanga.org")) {
            return switch (url.encodedPath()) {
                case "/api/manga/history" -> {
                    if ("hidden".equals(url.queryParameter("dir"))) yield "{\"success\":true,\"data\":[]}";
                    if ("restricted".equals(url.queryParameter("dir"))) yield """
                        {"success":true,"data":[{"id":456,"chapter":"40","index":40,"tome":1}]}
                        """;
                    if ("paid".equals(url.queryParameter("dir"))) yield """
                        {"success":true,"data":[{"id":456,"chapter":"40"}]}
                        """;
                    if (!"demo".equals(url.queryParameter("dir"))) throw new IOException("Wrong title");
                    yield """
                        {"success":true,"data":[{"id":123},{"id":456,"chapter":"2"},{"id":456}]}
                        """;
                }
                case "/api/chapter" -> {
                    if (!"456".equals(url.queryParameter("id"))) throw new IOException("Wrong chapter");
                    if (emptyExPages) yield "{\"success\":true,\"data\":[]}";
                    yield """
                        {"success":true,"data":[[{"link":"https://exmanga.org/extra.jpg"}]]}
                        """;
                }
                default -> throw new IOException("Unexpected request: " + url);
            };
        }
        if (!url.host().equals("api.remanga.org")) throw new IOException("Unexpected host");
        return switch (url.encodedPath()) {
            case "/api/v2/titles/paid/" -> """
                {"dir":"paid","description":"Описание","branches":[{"id":99}]}
                """;
            case "/api/v2/titles/hidden/" -> """
                {"dir":"hidden","branches":[{"id":101}]}
                """;
            case "/api/v2/titles/demo/" -> """
                {"id":91,"dir":"demo","branches":[{"id":42}]}
                """;
            case "/api/v2/titles/chapters/" -> {
                if ("101".equals(url.queryParameter("branch_id"))) {
                    var hidden = json.createArrayNode();
                    for (int i=0; i<38; i++) hidden.addObject().put("id", 987+i).put("chapter", String.valueOf(i))
                        .put("tome", i/4+1).put("is_paid", true).put("purchase_type", 3);
                    yield json.createObjectNode().putNull("next").set("results", hidden).toString();
                }
                if ("99".equals(url.queryParameter("branch_id"))) {
                    paidLoads++;
                    yield """
                    {"results":[{"id":457,"chapter":"41","is_paid":true,"price":"20.00","pub_date":"2099-12-22T00:00:00"},
                                {"id":456,"chapter":"40","is_paid":%s,"purchase_type":1,"pub_date":"2099-12-15T00:00:00"},
                                {"id":455,"chapter":"39","is_paid":true,"is_bought":true,"price":"20.00"},
                                {"id":454,"chapter":"38","is_paid":false}]}
                    """.formatted(!newlyFree);
                }
                if (!"42".equals(url.queryParameter("branch_id"))) throw new IOException("Wrong branch");
                yield """
                    {"results":[{"id":123,"chapter":"2.5","is_paid":false}],"next":null}
                    """;
            }
            case "/api/v2/titles/chapters/456/" -> emptyRePages ? "{\"pages\":[]}" : newlyFree
                ? "{\"pages\":[{\"link\":\"https://img.reimg.org/free.jpg\"}]}"
                : "{\"is_paid\":true}";
            case "/api/v2/titles/chapters/123/" -> """
                {"pages":[[{"link":"https://img.reimg.org/demo.jpg"}]]}
                """;
            default -> throw new IOException("Unexpected request: " + url);
        };
    }

    public static void main(String[] args) {
        // The server starts a looper that would keep the test process running.
        try {
            run(args);
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        MainKt.initApplication(args[1]);
        NetworkHelper network = InjektKt.getInjekt().getInstance(NetworkHelper.class);
        var client = network.getClient().newBuilder().addInterceptor(chain -> {
            Request request = chain.request();
            if (request.url().toString().equals("https://exmanga.org/api/auth/login")) {
                if (!request.method().equals("POST") || request.header("Authorization") != null)
                    throw new AssertionError("Invalid login request");
                var buffer = new okio.Buffer();
                request.body().writeTo(buffer);
                var input = json.readTree(buffer.readUtf8());
                if (!"demo@example.invalid".equals(input.path("email").asText()))
                    throw new AssertionError("Email missing");
                boolean valid = "test-only".equals(input.path("password").asText());
                String reply = valid ? """
                    {"success":true,"data":"fixture-session"}
                    """ : "{}";
                return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(valid ? 200 : 401).message("mock")
                    .body(ResponseBody.create(reply, MediaType.get("application/json"))).build();
            }

            String auth = request.header("Authorization");
            String path = request.url().encodedPath();
            boolean member = "Bearer demo+browser".equals(auth);
            boolean expired = "Bearer expired".equals(auth);
            if ("PUT".equals(request.method()) && "/api/chapter".equals(path)) {
                if (!"exmanga.org".equals(request.url().host()) || !"Bearer fixture-session".equals(auth)
                    || request.header("Cookie") != null) throw new AssertionError("Unexpected credentials");
                attempts++;
                var buf = new okio.Buffer();
                request.body().writeTo(buf);
                String payload = buf.readUtf8();
                var chapter = json.readTree(payload).path("content");
                if (chapter.path("id").asLong()!=789 || chapter.path("title").asLong()!=91 ||
                    !chapter.at("/pages/0/0/link").asText().equals("https://img.reimg.org/member.jpg") ||
                    payload.contains("sensitive")) throw new AssertionError("Invalid content");
                contributions++;
                return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("mock").body(ResponseBody.create("{\"success\":true}",MediaType.get("application/json"))).build();
            }
            if (!request.method().equals("GET")) {
                if (!member || !"api.remanga.org".equals(request.url().host()) || !request.method().equals("POST")
                    || request.header("Cookie") != null) throw new AssertionError("Unexpected write");
                var buf = new okio.Buffer();
                request.body().writeTo(buf);
                var body = json.readTree(buf.readUtf8());
                if (writes == 0 && path.equals("/api/users/bookmarks/") && body.path("type").asInt()==15
                    && body.path("title").asInt()==91) writes++;
                else if ((writes == 1 || writes == 2) && path.equals("/api/activity/views/") && body.at("/chapter_ids/0").asInt()==789
                    && body.path("chapter_ids").size()==1) writes++;
                else throw new AssertionError("Unexpected request " + path + body);
                return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(204).message("OK").body(ResponseBody.create("", MediaType.get("application/json"))).build();
            }
            if (request.url().host().equals("exmanga.org")) {
                if (request.header("Cookie") != null) throw new AssertionError("Unexpected cookies");
                if (auth != null && !"Bearer fixture-session".equals(auth))
                    throw new AssertionError("Wrong service credentials");
                authenticated = auth != null;
                if (path.equals("/api/auth")) {
                    if (!authenticated || !"4.3.0".equals(request.header("version")))
                        throw new AssertionError("Profile request");
                    profileChecks++;
                    if (profileCode == -1) throw new IOException("Network unavailable");
                    String reply = switch (profileCode) {
                        case 200 -> """
                            {"success":true,"data":{"id":7,"username":"profile-name","email":"demo@example.invalid"}}
                            """;
                        case -2 -> """
                            {"success":true,"data":{}}
                            """;
                        case -3 -> """
                            {"success":false,"statusCode":401}
                            """;
                        default -> "{}";
                    };
                    return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(profileCode > 0 ? profileCode : 200).message("mock")
                        .body(ResponseBody.create(reply, MediaType.get("application/json"))).build();
                }
            } else if (auth != null && !member && !expired) {
                throw new AssertionError("Unexpected authorization on ReManga");
            }
            if (expired) expiredRequests++;
            boolean restricted = expired || path.equals("/api/v2/titles/restricted/")
                || (rejectHistory && path.equals("/api/manga/history"));
            String body;
            if (restricted) {
                body = "{}";
            } else if (path.equals("/api/forms/titles/")) {
                forms++;
                if (auth != null || request.header("Cookie") != null || request.url().queryParameterValues("get").size() != 6)
                    throw new AssertionError("Unexpected public form request");
                body = """
                    {"content":{"types":[{"id":2,"name":"Манхва"},{"id":1,"name":"Манга"}],
                    "categories":[{"id":47,"name":"Алхимия"},{"id":121,"name":"Амнезия"}],
                    "genres":[{"id":2,"name":"Экшен"},{"id":38,"name":"Фэнтези"}],
                    "status":[{"id":2,"name":"Продолжается"}],"translate_status":[{"id":1,"name":"Закончен"}],
                    "age_limit":[{"id":0,"name":"Для всех"}]}}
                    """;
            } else if (path.equals("/api/v2/users/5/user_bookmarks/")) {
                sections++;
                if (!member) throw new AssertionError("Guest shelves");
                body = """
                    {"results":[{"id":15,"name":"Читаю"},{"id":16,"name":"В планах"}]}
                    """;
            } else if (path.equals("/api/v2/search/catalog/")) {
                var u = request.url();
                if (u.queryParameter("bookmarks") == null) {
                    body = "1".equals(u.queryParameter("page")) ? """
                        {"results":[{"dir":"demo","main_name":"Demo"},{"dir":"plain","main_name":"Other 2"}],"next":2}
                        """ : """
                        {"results":[{"dir":"other","main_name":"Other"},{"dir":"third","main_name":"Third"}],"next":null}
                        """;
                } else if ("12".equals(u.queryParameter("count"))) {
                    if (!member || !u.queryParameterValues("bookmarks").equals(java.util.List.of("15","16")))
                        throw new AssertionError("Wrong bookmark sections");
                    previews++;
                    body = """
                        {"results":[{"dir":"other","main_name":"Other","bookmark_type":16},
                            {"dir":"demo","main_name":"Demo","bookmark_type":15}],"next":null}
                        """;
                } else {
                    if (!member || !u.queryParameterValues("bookmarks").equals(java.util.List.of("15"))
                        || !u.queryParameterValues("categories").equals(java.util.List.of("47"))
                        || !"121".equals(u.queryParameter("exclude_categories"))
                        || !"2".equals(u.queryParameter("types")) || !"1".equals(u.queryParameter("exclude_types"))
                        || !u.queryParameterValues("genres").containsAll(java.util.List.of("2","38"))
                        || !"genres".equals(u.queryParameter("unstrict_search_fields"))
                        || !"8.5".equals(u.queryParameter("rating_gte")) || !"2".equals(u.queryParameter("page"))
                        || !"-rating".equals(u.queryParameter("ordering")) || !"Поиск".equals(u.queryParameter("search")))
                        throw new AssertionError(u);
                    body = """
                        {"results":[{"dir":"demo","main_name":"Demo"}],"next":null}
                        """;
                }
            } else if (path.equals("/api/v2/users/current/")) {
                if (!member) throw new AssertionError("Not signed in");
                checks++;
                body = """
                    {"id":5,"username":"private-name","balance":%s,"promo_points":99}
                    """.formatted(balance);
            } else if (path.equals("/api/v2/titles/chapters/")) {
                if ((member && !"1".equals(request.url().queryParameter("user_data")))
                    || (!member && request.url().queryParameter("user_data") != null))
                    throw new AssertionError("Wrong chapter query");
                body = member ? """
                    {"results":[{"id":789,"chapter":"3","is_paid":true,"is_bought":true},
                                {"id":123,"chapter":"2.5","is_paid":false,"viewed":true}],"next":null}
                    """ : fixture(request.url());
            } else if (path.equals("/api/v2/titles/chapters/789/") || path.equals("/api/v2/titles/chapters/790/")) {
                if (!member) throw new AssertionError("Not signed in for page list");
                body = """
                    {"id":789,"title":91,"is_paid":true,"is_bought":true,"user":"sensitive","pages":[[{"link":"https://img.reimg.org/member.jpg","token":"sensitive"}]]}
                    """.replace("789",path.endsWith("/790/") ? "790" : "789");
            } else {
                body = fixture(request.url());
            }
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(restricted ? 401 : 200).message("OK").body(ResponseBody.create(body, MediaType.get("application/json"))).build();
        }).build();
        // Install the test client before the APK is loaded. No external API or login needed.
        var field = NetworkHelper.class.getDeclaredField("client$delegate");
        field.setAccessible(true);
        field.set(network, LazyKt.lazyOf(client));

        String apk = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(args[0])));
        if (args.length > 2) {
            testRestart(apk, args[2]);
            return;
        }
        var chapters = invoke(apk, """
            {"method":"getChapterList","mangaData":{"url":"/manga/demo","title":"Demo"}}
            """);
        if (chapters.size() != 2 || !"/manga/demo/123".equals(chapters.at("/0/url").asText())
            || chapters.at("/0/chapter_number").asDouble() != 2.5) throw new AssertionError(chapters);
        var pages = invoke(apk, """
            {"method":"getPageList","chapterData":{"url":"/manga/demo/123","name":"Demo"}}
            """);
        if (!"https://img.reimg.org/demo.jpg".equals(pages.at("/0/imageUrl").asText()))
            throw new AssertionError(pages);
        String extra = chapters.at("/1/url").asText();
        if (!chapters.at("/1/name").asText().contains("[ExManga]")) throw new AssertionError(chapters);
        var extraPages = invoke(apk, """
            {"method":"getPageList","chapterData":{"url":"%s","name":"Extra"}}
            """.formatted(extra));
        if (!"https://exmanga.org/extra.jpg".equals(extraPages.at("/0/imageUrl").asText()))
            throw new AssertionError(extraPages);
        var restricted = invoke(apk, """
            {"method":"getChapterList","mangaData":{"url":"/manga/restricted","title":"Restricted"}}
            """);
        if (restricted.size() != 1 || restricted.at("/0/chapter_number").asInt() != 40)
            throw new AssertionError(restricted);
        var preferences = invoke(apk, """
            {"method":"preferencesManga"}
            """);
        if (pref(preferences,"all").at("/switchPreferenceCompat/value").asBoolean(true)
            || !pref(preferences,"card_balance").at("/switchPreferenceCompat/value").asBoolean()
            || !pref(preferences,"ex").at("/switchPreferenceCompat/value").asBoolean())
            throw new AssertionError(preferences);
        testPaid(apk, preferences);
        var changed = invoke(apk, """
            {"method":"setPreferenceManga","preferences":[
                {"key":"all","switchPreferenceCompat":{"value":true}},
                {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"all"}]}
            """);
        if (!pref(changed,"all").at("/switchPreferenceCompat/value").asBoolean()) throw new AssertionError(changed);
        change(apk, "ex_email", "demo@example.invalid");
        var bad = change(apk, "ex_password", "incorrect");
        if (bad.toString().contains("incorrect") || !bad.toString().contains("Ошибка входа"))
            throw new AssertionError("Failed login handling");
        var ok = change(apk, "ex_password", "test-only");
        if (!ok.toString().contains("Вход выполнен")) throw new AssertionError("Login failed");
        var saved = invoke(apk, "{\"method\":\"preferencesManga\"}");
        for (var snapshot : new JsonNode[]{ok, saved}) {
            if (snapshot.toString().contains("test-only") || snapshot.toString().contains("fixture-session")
                || !pref(snapshot, "ex_password").at("/editTextPreference/value").asText().isEmpty())
                throw new AssertionError("Sensitive data in preferences");
        }
        String read = """
            {"method":"getPageList","chapterData":{"url":"%s","name":"Extra"}}
            """.formatted(extra);
        invoke(apk, read);
        if (!authenticated) throw new AssertionError("Missing session on chapter");
        invoke(apk, """
            {"method":"getPageList","chapterData":{"url":"/manga/demo/123","name":"Demo"}}
            """);
        testReManga(network, apk);
        for (boolean enabled : new boolean[]{false, true}) {
            invoke(apk, """
                {"method":"setPreferenceManga","preferences":[
                    {"key":"ex","switchPreferenceCompat":{"value":%s}},
                    {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"ex"}]}
                """.formatted(enabled));
        }
        invoke(apk, read);
        if (authenticated) throw new AssertionError("Session survived logout");
        signIn(apk);
        if (attempts != 1 || contributions != 1) throw new AssertionError("Unexpected upload count: " + attempts);
        System.out.println("Kuchie APK tests passed");
    }
}
