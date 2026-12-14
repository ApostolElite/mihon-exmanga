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

    private static boolean authenticated;

    private static String fixture(HttpUrl url) throws IOException {
        if (url.host().equals("exmanga.org")) {
            return switch (url.encodedPath()) {
                case "/api/manga/history" -> {
                    if ("restricted".equals(url.queryParameter("dir"))) yield """
                        {"success":true,"data":[{"id":456,"chapter":"40","index":40,"tome":1}]}
                        """;
                    if (!"demo".equals(url.queryParameter("dir"))) throw new IOException("Wrong title");
                    yield """
                        {"success":true,"data":[{"id":123},{"id":456,"chapter":"2"},{"id":456}]}
                        """;
                }
                case "/api/chapter" -> {
                    if (!"456".equals(url.queryParameter("id"))) throw new IOException("Wrong chapter");
                    yield """
                        {"success":true,"data":[[{"link":"https://exmanga.org/extra.jpg"}]]}
                        """;
                }
                default -> throw new IOException("Unexpected request: " + url);
            };
        }
        if (!url.host().equals("api.remanga.org")) throw new IOException("Unexpected host");
        return switch (url.encodedPath()) {
            case "/api/v2/titles/demo/" -> """
                {"dir":"demo","branches":[{"id":42}]}
                """;
            case "/api/v2/titles/chapters/" -> {
                if (!"42".equals(url.queryParameter("branch_id"))) throw new IOException("Wrong branch");
                yield """
                    {"results":[{"id":123,"chapter":"2.5","is_paid":false}],"next":null}
                    """;
            }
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
            if (request.url().host().equals("exmanga.org")) {
                authenticated = "Bearer fixture-session".equals(request.header("Authorization"));
            } else if (request.header("Authorization") != null) {
                throw new AssertionError("Unexpected authorization on ReManga");
            }
            boolean restricted = chain.request().url().encodedPath().equals("/api/v2/titles/restricted/");
            String body = restricted ? "{}" : fixture(chain.request().url());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(restricted ? 401 : 200).message("OK").body(ResponseBody.create(body, MediaType.get("application/json"))).build();
        }).build();
        // Install the test client before the APK is loaded. No external API or login needed.
        var field = NetworkHelper.class.getDeclaredField("client$delegate");
        field.setAccessible(true);
        field.set(network, LazyKt.lazyOf(client));

        String apk = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(args[0])));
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
        if (preferences.size() != 4 || !"all".equals(preferences.at("/0/key").asText())
            || !"ex".equals(preferences.at("/1/key").asText())
            || !preferences.at("/1/switchPreferenceCompat/value").asBoolean())
            throw new AssertionError(preferences);
        var changed = invoke(apk, """
            {"method":"setPreferenceManga","preferences":[
                {"key":"all","switchPreferenceCompat":{"value":true}},
                {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"all"}]}
            """);
        if (!changed.at("/0/switchPreferenceCompat/value").asBoolean()) throw new AssertionError(changed);
        change(apk, "ex_email", "demo@example.invalid");
        var bad = change(apk, "ex_password", "incorrect");
        if (bad.toString().contains("incorrect") || !bad.toString().contains("Ошибка входа"))
            throw new AssertionError("Failed login handling");
        var ok = change(apk, "ex_password", "test-only");
        if (!ok.toString().contains("Вход выполнен")) throw new AssertionError("Login failed");
        var saved = invoke(apk, "{\"method\":\"preferencesManga\"}");
        for (var snapshot : new JsonNode[]{ok, saved}) {
            if (snapshot.toString().contains("test-only") || snapshot.toString().contains("fixture-session")
                || !snapshot.at("/3/editTextPreference/value").asText().isEmpty())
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
        for (boolean enabled : new boolean[]{false, true}) {
            invoke(apk, """
                {"method":"setPreferenceManga","preferences":[
                    {"key":"ex","switchPreferenceCompat":{"value":%s}},
                    {"key":"__mangayomi_bridge_context__","changedPreferenceKey":"ex"}]}
                """.formatted(enabled));
        }
        invoke(apk, read);
        if (authenticated) throw new AssertionError("Session survived logout");
        System.out.println("Kuchie APK tests passed");
    }
}
