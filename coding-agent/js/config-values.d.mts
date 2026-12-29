/** Callbacks are the only way to access environment values or execute a command. */
export interface ConfigValueHost {
  environment?(name: string): string | undefined;
  execute?(command: string): string | undefined;
}
type Values = Record<string, string>;
export declare class ConfigValues {
  private readonly configValuesBrand;
  constructor(host?: ConfigValueHost);
  readonly allowsCommands: boolean;
  getConfigValueEnvVarName(value: string): string | undefined;
  getConfigValueEnvVarNames(value: string): string[];
  getMissingConfigValueEnvVarNames(value: string, env?: Values): string[];
  isCommandConfigValue(value: string): boolean;
  isConfigValueConfigured(value: string, env?: Values): boolean;
  resolveConfigValue(value: string, env?: Values): string | undefined;
  resolveConfigValueUncached(value: string, env?: Values): string | undefined;
  resolveConfigValueOrThrow(value: string, description: string, env?: Values): string;
  resolveHeaders(headers: Values | undefined, env?: Values): Values | undefined;
  resolveHeadersOrThrow(headers: Values | undefined, description: string, env?: Values): Values | undefined;
  clearConfigValueCacheEntry(value: string): void;
  clearConfigValueCache(): void;
}
