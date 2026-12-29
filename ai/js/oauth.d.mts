/** Type-only OAuth contract used by extensions. */
export interface OAuthCredentials {
  access: string;
  expires: number;
  refresh: string;
  [key: string]: unknown;
}
export interface OAuthPrompt { message: string; placeholder?: string; allowEmpty?: boolean }
export interface OAuthAuthInfo { url: string; instructions?: string }
export interface OAuthDeviceCodeInfo {
  userCode: string;
  verificationUri: string;
  intervalSeconds?: number;
  expiresInSeconds?: number;
  openBrowserOnConfirm?: boolean;
  copyCodeOnConfirm?: boolean;
}
export interface OAuthSelectOption { id: string; label: string }
export interface OAuthSelectPrompt { options: OAuthSelectOption[]; message: string }
export interface OAuthLoginCallbacks {
  signal?: AbortSignal;
  onAuth(info: OAuthAuthInfo): void;
  onDeviceCode(info: OAuthDeviceCodeInfo): void;
  onPrompt(prompt: OAuthPrompt): Promise<string>;
  onSelect(prompt: OAuthSelectPrompt): Promise<string | undefined>;
  onManualCodeInput?(): Promise<string>;
  onProgress?(message: string): void;
}
