package example;

import cc.unitmesh.autodev.host.jvm.plugins.JavaExtension;
import cc.unitmesh.autodev.host.jvm.plugins.JavaExtensionApi;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonArray;
import kotlinx.serialization.json.JsonObject;
import kotlinx.serialization.json.JsonPrimitive;

import java.util.concurrent.CompletableFuture;

public final class RouterExtension implements JavaExtension {
    public String id() { return "router"; }
    public String version() { return "1.0"; }

    public void activate(JavaExtensionApi api) {
        api.registerVirtualModel("router", "auto", requestJson -> {
            JsonObject request = (JsonObject) Json.Default.parseToJsonElement(requestJson);
            String level = field(request, "thinkingLevel");
            String id = "high".equals(level) ? "large" : "small";
            for (var entry : (JsonArray) request.get("targets")) {
                JsonObject target = (JsonObject) entry;
                if ("alpha".equals(field(target, "provider")) && id.equals(field(target, "id"))) {
                    return CompletableFuture.completedFuture("{\"model\":" + target + "}");
                }
            }
            return CompletableFuture.failedFuture(new IllegalStateException("Target is unavailable"));
        });
    }

    private static String field(JsonObject object, String name) {
        return ((JsonPrimitive) object.get(name)).getContent();
    }
}
