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
            String id = "high".equals(field(request, "thinkingLevel")) ? "large" : "small";
            JsonObject target = uniqueTarget((JsonArray) request.get("targets"), id);
            if (target == null) {
                return CompletableFuture.failedFuture(new IllegalStateException("Target is unavailable"));
            }
            return CompletableFuture.completedFuture("{\"model\":" + target + "}");
        });
    }

    private static JsonObject uniqueTarget(JsonArray targets, String id) {
        JsonObject match = null;
        for (var entry : targets) {
            JsonObject target = (JsonObject) entry;
            if (!id.equals(field(target, "id"))) continue;
            if (match != null) return null;
            match = target;
        }
        return match;
    }

    private static String field(JsonObject object, String name) {
        return ((JsonPrimitive) object.get(name)).getContent();
    }
}
