package example;

import cc.unitmesh.autodev.host.Effect;
import cc.unitmesh.autodev.host.jvm.plugins.JavaExtension;
import cc.unitmesh.autodev.host.jvm.plugins.JavaExtensionApi;
import cc.unitmesh.autodev.host.jvm.plugins.JavaToolCall;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

public final class WorkspaceExtension implements JavaExtension {
    public String id() { return "workspace"; }
    public String version() { return "1.0"; }

    public void activate(JavaExtensionApi api) {
        Path workspace = Path.of(api.getBinding().getWorkspace());
        api.registerTool("workspace_name", "Get the name of the current workspace",
            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}",
            Effect.READ, call -> {
                call.update(JavaToolCall.text("Reading workspace name"));
                Path name = workspace.getFileName();
                return CompletableFuture.completedFuture(JavaToolCall.text((name == null ? workspace : name).toString()));
            });
    }
}
