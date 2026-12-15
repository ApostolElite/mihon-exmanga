import android.app.Application;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class CatalogKuchieTest {
    private static final ObjectMapper json = JsonResponses.INSTANCE.getMapper();
    private static final String FILTERS = "{\"method\":\"filtersManga\"}";

    private static JsonNode invoke(String apk, String request) throws Exception {
        var data = json.readValue(request, DataBody.class);
        return json.valueToTree(MExtensionServerLoader.INSTANCE.invokeWithExtension(
            apk, null, ext -> MihonInvoker.INSTANCE.invokeMethod(ext, data)).getResult());
    }

    private static void waitFor(java.util.function.BooleanSupplier ready) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean() && System.nanoTime() < end) Thread.sleep(25);
        if (!ready.getAsBoolean()) throw new AssertionError("Cache was not refreshed");
    }

    public static void main(String[] args) {
        try {
            run(args);
            System.out.println("Kuchie catalog cache/filter tests passed");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        MainKt.initApplication(args[1]);
        NetworkHelper network = InjektKt.getInjekt().getInstance(NetworkHelper.class);
        Application app = InjektKt.getInjekt().getInstance(Application.class);
        var cache = app.getSharedPreferences("exmanga_taxonomy_2310050891939828026", 0);
        var metadata = json.createObjectNode();
        var genres = metadata.putArray("genres");
        for (int i = 1; i <= 5; i++) genres.addObject().put("id", i).put("name", "Жанр " + i);
        var categories = metadata.putArray("categories");
        categories.addObject().put("id", 47).put("name", "Алхимия");
        categories.addObject().put("id", 15).put("name", "Демоны");
        categories.addObject().put("id", 86).put("name", "Подземелья");
        for (int i = 4; i <= 10; i++) categories.addObject().put("id", 100+i).put("name", "Тест " + i);
        final var calls = new AtomicInteger();
        final var queries = new AtomicInteger();
        final var client = network.getClient().newBuilder().addInterceptor(chain -> {
            var req = chain.request();
            final String payload;
            final String type;
            if (req.url().encodedPath().equals("/catalog")) {
                if (!req.url().host().equals("remanga.org") || !"_rsc".equals(req.url().queryParameterName(0)) ||
                    req.header("Authorization") != null || req.header("Cookie") != null ||
                    !"1".equals(req.header("RSC"))) throw new AssertionError(req);
                if (calls.incrementAndGet() > 1) throw new IOException("Offline fixture");
                payload = "7:[\"$\",\"$Lcb\",null,{\"filtersOptions\":" + metadata + "}]\n";
                type = "text/x-component";
            } else if (req.url().encodedPath().equals("/api/v2/search/catalog/")) {
                int attempt = queries.incrementAndGet();
                var u = req.url();
                if (attempt == 1 && (!"47".equals(u.queryParameter("categories")) ||
                    !"86".equals(u.queryParameter("exclude_categories")))) throw new AssertionError(u);
                if (attempt == 2 && (!"15".equals(u.queryParameter("categories")) ||
                    u.queryParameter("exclude_categories") != null)) throw new AssertionError(u);
                payload = "{\"results\":[{\"dir\":\"demo\",\"main_name\":\"Demo\"}],\"next\":null}";
                type = "application/json";
            } else throw new AssertionError(req);
            return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("mock").header("Content-Type", type)
                .body(ResponseBody.create(payload, MediaType.get(type))).build();
        }).build();
        var field = NetworkHelper.class.getDeclaredField("client$delegate");
        field.setAccessible(true);
        field.set(network, LazyKt.lazyOf(client));

        var apk = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(args[0])));
        if (!invoke(apk, FILTERS).toString().contains("Категории · А–В")) throw new AssertionError("Missing seed category groups");
        waitFor(() -> cache.contains("fetched"));
        for (int i = 0; i < 3; i++)
            if (!invoke(apk, FILTERS).toString().contains("Жанр 1")) throw new AssertionError("Missing cached catalog metadata");
        if (calls.get() != 1) throw new AssertionError("Unexpected requests before cache expiry");
        invoke(apk, """
            {"method":"getSearchManga","page":1,"search":"Поиск","filterList":[
              {"name":"Категории · А–В","type":"Group","stateList":[{"name":"Алхимия","stateInt":1}]},
              {"name":"Категории · Л–П","type":"Group","stateList":[{"name":"Подземелья","stateInt":2}]}
            ]}
            """);
        // Close/re-open from the bridge's point of view, then send another selection.
        var reopened = invoke(apk, FILTERS).toString();
        if (!reopened.contains("Демоны")) throw new AssertionError("Category missing after reopening");
        invoke(apk, """
            {"method":"getSearchManga","page":1,"search":"Поиск","filterList":[
              {"name":"Категории · Г–К","type":"Group","stateList":[{"name":"Демоны","stateInt":1}]}
            ]}
            """);
        if (queries.get() != 2) throw new AssertionError("Missing filtered requests");

        var old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8);
        cache.edit().putLong("fetched", old).putLong("last_attempt", old).commit();
        invoke(apk, FILTERS);
        waitFor(() -> calls.get() == 2);
        // Keep the last snapshot on failure and back off rather than retrying each open.
        if (!invoke(apk, FILTERS).toString().contains("Жанр 1") || cache.getLong("fetched", 0) != old ||
            calls.get() != 2) throw new AssertionError("Failed refresh lost the last known data");
    }
}
