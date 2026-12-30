import { JsModelRuntime, jsApplyProviderRegistrations, jsInitializeSelection } from "../../js-sdk/runtime/coding-agent.mjs";
import { findInitialModel } from "./model-resolver.mjs";
import { getBranchSelection } from "./virtual-models.mjs";

export async function sessionModelOptions(options, manager) {
  if (options.agent) return options;
  const { modelRuntime, settingsManager: settings } = options;
  const pending = !options.model && options.resourceLoader?.getExtensions?.()?.runtime;
  const localModels = !modelRuntime && (pending?.pendingProviderRegistrations?.length ||
    pending?.pendingNativeProviderRegistrations?.length || pending?.pendingVirtualModelRegistrations?.length)
    ? new JsModelRuntime({ streamFn: options.streamFn }) : undefined;
  const runtime = modelRuntime ?? localModels;
  if (!options.model && !runtime) return options;
  if (pending && typeof jsApplyProviderRegistrations !== "function") {
    throw new Error("Compiled Kotlin jsApplyProviderRegistrations is required");
  }
  const registrationErrors = pending ? jsApplyProviderRegistrations(runtime, pending) : [];
  let { model, modelFallbackMessage } = options;
  if (!model && runtime) {
    const history = manager.buildSessionContext();
    const isContinuing = history.messages.length > 0;
    const selected = await findInitialModel({
      modelRuntime: runtime, scopedModels: [], isContinuing,
      sessionModel: isContinuing ? getBranchSelection(manager.getBranch(), (p, id) => runtime.getModel(p, id)) : undefined,
      defaultProvider: settings?.getDefaultProvider?.(), defaultModelId: settings?.getDefaultModel?.(),
    });
    model = selected.model;
    modelFallbackMessage = selected.fallbackMessage;
  }
  const thinkingLevel = jsInitializeSelection(manager, model, options.thinkingLevel,
    model && settings?.getModelThinkingLevel?.(model.provider, model.id), settings?.getDefaultThinkingLevel?.());
  return { ...options, model, thinkingLevel, modelFallbackMessage, localModels, registrationErrors,
    customStream: options.streamFn != null, streamFn: options.streamFn ?? modelRuntime?.streamSimple?.bind(modelRuntime) };
}
