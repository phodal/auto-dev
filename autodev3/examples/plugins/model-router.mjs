// Host plugins may only choose among the physical targets the host already approved.
export default function register(api) {
  api.registerVirtualModel({
    provider: "router",
    id: "auto",
    route(request) {
      request.signal?.throwIfAborted();
      const keys = request.targets ?? [];
      const next = request.previous?.model?.id === "small" ? "large" : "small";
      const pick = keys.find(key => key.provider === "offline" && key.id === next) ?? keys[0];
      if (!pick) throw new Error("No approved physical target");
      return { model: { provider: pick.provider, id: pick.id }, thinkingLevel: request.thinkingLevel };
    },
  });
}
