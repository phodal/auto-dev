import type { Model } from "../../agent/js/index.mjs";

/** POSIX or Windows absolute path to a local models.json file. Relative paths are rejected. */
export type AbsoluteModelsJsonPath =
  | `/${string}.json`
  | `${string}:/${string}.json`
  | `${string}:\\${string}.json`;

export interface ModelsJsonChatModel {
  type?: "chat";
  id: string;
  name?: string;
  api?: string;
  baseUrl?: string;
  reasoning?: boolean;
  input?: ("text" | "image")[];
  headers?: Record<string, string>;
  cost?: Model["cost"];
  contextWindow?: number;
  maxTokens?: number;
}

export interface ModelsJsonImageModel {
  type: "image";
  id: string;
  name?: string;
  api?: string;
  baseUrl?: string;
  input?: ("text" | "image")[];
  output?: ("text" | "image")[];
  headers?: Record<string, string>;
  cost?: Model["cost"];
}

export interface ModelsJsonClassifierModel {
  type: "classifier";
  id: string;
  name?: string;
  api?: string;
  baseUrl?: string;
  input?: ("text" | "image")[];
  contextWindow: number;
  headers?: Record<string, string>;
  cost?: Model["cost"];
}

export type ModelsJsonModel = ModelsJsonChatModel | ModelsJsonImageModel | ModelsJsonClassifierModel;

/** Credential-blind models.json provider. Command values such as "!cmd" fail at load. */
export interface ModelsJsonProvider {
  name?: string;
  baseUrl?: string;
  apiKey?: string;
  api?: string;
  headers?: Record<string, string>;
  authHeader?: boolean;
  models?: ModelsJsonModel[];
  modelOverrides?: Record<string, Partial<ModelsJsonChatModel>>;
  imageModelOverrides?: Record<string, Partial<ModelsJsonImageModel>>;
  classifierModelOverrides?: Record<string, Partial<ModelsJsonClassifierModel>>;
}

/**
 * Immutable catalog snapshot. load() reads only an absolute local JSON file.
 * Missing files yield an empty catalog. Parse and schema errors stay on getError().
 */
export declare class ModelConfig {
  private constructor();
  static load(modelsJsonPath?: AbsoluteModelsJsonPath | null, configValues?: import("./config-values.mjs").ConfigValues): Promise<ModelConfig>;
  getProvider(providerId: string): ModelsJsonProvider | undefined;
  getProviderIds(): string[];
  getError(): string | undefined;
}

export declare const loadModelsConfig: typeof ModelConfig.load;
