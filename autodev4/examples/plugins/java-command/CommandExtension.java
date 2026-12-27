package example;

import cc.unitmesh.autodev.host.jvm.plugins.JavaCommandCall;
import cc.unitmesh.autodev.host.jvm.plugins.JavaExtension;
import cc.unitmesh.autodev.host.jvm.plugins.JavaExtensionApi;

import java.util.concurrent.CompletableFuture;

public final class CommandExtension implements JavaExtension {
    public String id() { return "commands"; }
    public String version() { return "1.0"; }

    public void activate(JavaExtensionApi api) {
        api.registerCommand("echo", "Return the command arguments", call -> {
            if (call.isAborted()) {
                CompletableFuture<String> aborted = new CompletableFuture<>();
                aborted.cancel(false);
                return aborted;
            }
            return CompletableFuture.completedFuture(reply(call));
        });
    }

    private static String reply(JavaCommandCall call) {
        String args = call.getArgs();
        return args.isEmpty() ? call.getBinding().getWorkspace() : args;
    }
}
