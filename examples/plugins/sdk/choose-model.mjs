// A Pi-style extension. The host supplies the catalog and the transport.
export default function chooseModel(pi) {
  pi.registerVirtualModel({
    provider: "workspace",
    id: "auto",
    name: "Workspace",
    thinkingLevels: ["low", "high"],
    route(request, ctx) {
      const id = request.thinkingLevel === "high" ? "deep" : "quick";
      const model = ctx.modelRegistry.find("offline", id);
      if (!model) throw new Error("Missing registered model offline/" + id);
      return { model, thinkingLevel: request.thinkingLevel };
    },
  });
}
