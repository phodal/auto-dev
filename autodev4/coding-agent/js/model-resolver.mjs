import { jsDefaultModelPerProvider } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export const defaultModelPerProvider = jsDefaultModelPerProvider.get();

export {
  jsResolveModelReference as resolveModelReference,
  jsFindExactModelReferenceMatch as findExactModelReferenceMatch,
  jsResolveModelScopeFromModels as resolveModelScopeFromModels,
  jsResolveModelScopeWithDiagnostics as resolveModelScopeWithDiagnostics,
  jsResolveCliModel as resolveCliModel,
  jsFindProviderDefault as findProviderDefault,
  jsFindInitialModel as findInitialModel,
} from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
