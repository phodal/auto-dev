import { ConfigValues } from "../../coding-agent/js/config-values.mjs";
import {
  AuthStorage, type AuthStorageBackend, type AuthStorageData, type AuthStorageLockResult,
} from "../../coding-agent/js/auth-storage.mjs";
import {
  FileAuthStorageBackend, openFileAuthStorage,
  type AbsoluteAuthJsonPath, type FileAuthLockfile, type OpenFileAuthStorageOptions,
} from "../../coding-agent/js/file-auth-storage.mjs";
import type { RuntimeCredential, RuntimeCredentialStore } from "../../coding-agent/js/model-runtime.mjs";

const authPath: AbsoluteAuthJsonPath = "/var/tmp/local-auth/auth.json";
const windowsPath: AbsoluteAuthJsonPath = "C:\\auth\\auth.json";

const lockfile: FileAuthLockfile = {
  lockSync() { return () => {}; },
  async lock() { return async () => {}; },
};

const backend: AuthStorageBackend = {
  withLock<T>(fn: (current: string | undefined) => AuthStorageLockResult<T>): T {
    const outcome = fn(undefined);
    return outcome.result;
  },
  async withLockAsync<T>(
    fn: (current: string | undefined) => Promise<AuthStorageLockResult<T>>,
    options?: { signal?: AbortSignal },
  ): Promise<T> {
    options?.signal?.aborted.valueOf();
    const outcome = await fn("{}");
    outcome.next?.toUpperCase();
    return outcome.result;
  },
};

const data: AuthStorageData = {
  anthropic: { type: "api_key", key: "stored", env: { REGION: "test" } },
  oauth: { type: "oauth", access: "access", refresh: "refresh", expires: 1 },
};

export async function client() {
  const configValues = new ConfigValues({ environment: name => name === "HOST" ? "local" : undefined });
  const memory = AuthStorage.inMemory(data, configValues);
  const empty = AuthStorage.inMemory();
  const injected = AuthStorage.fromStorage(backend, configValues);
  const store: RuntimeCredentialStore = memory;
  memory.reload();
  const credential: RuntimeCredential | undefined = await store.read("anthropic", { signal: undefined });
  if (credential?.type === "api_key") credential.key?.toUpperCase();
  if (credential?.type === "oauth") credential.access.toUpperCase();
  (await memory.list()).map(entry => entry.providerId.toUpperCase());
  await memory.modify("anthropic", current => current);
  await memory.modify("anthropic", async current => current, { signal: undefined });
  await memory.delete("anthropic");
  await empty.read("missing");
  await injected.read("anthropic");
  const fileBackend = new FileAuthStorageBackend(authPath, lockfile);
  fileBackend.withLock(current => ({ result: current }));
  await fileBackend.withLockAsync(async current => ({ result: current, next: current }), { signal: undefined });
  const opened = openFileAuthStorage(windowsPath, { lockfile, configValues });
  const options: OpenFileAuthStorageOptions = { lockfile };
  openFileAuthStorage(authPath, options);
  opened.reload();
  return { memory, fileBackend, opened };
}

export function checkContracts(storage: AuthStorage, fileBackend: FileAuthStorageBackend) {
  storage.reload();
  fileBackend.withLock(current => ({ result: current }));
  // @ts-expect-error AuthStorage has no public constructor and no default disk path.
  new AuthStorage();
  // @ts-expect-error Disk create is not part of the public AuthStorage API.
  AuthStorage.create("/var/tmp/local-auth/auth.json");
  // @ts-expect-error fromStorage requires an injected backend.
  AuthStorage.fromStorage();
  // @ts-expect-error Config values must be a ConfigValues instance.
  AuthStorage.inMemory({}, { environment() { return "local"; } });
  // @ts-expect-error Backends must provide withLock and withLockAsync.
  AuthStorage.fromStorage({});
  // @ts-expect-error File backends require an explicit lockfile.
  new FileAuthStorageBackend(authPath);
  // @ts-expect-error File backends cannot open a default auth.json path.
  new FileAuthStorageBackend();
  // @ts-expect-error File backends take a lockfile, not a host object.
  new FileAuthStorageBackend(authPath, { fs: {}, path: {}, lockfile, platform() { return "linux"; } });
  // @ts-expect-error openFileAuthStorage requires lockfile.
  openFileAuthStorage(authPath, {});
  // @ts-expect-error openFileAuthStorage cannot omit options.
  openFileAuthStorage(authPath);
  // @ts-expect-error Read-only disk helpers are not exported.
  storage.readStoredCredential;
  return storage;
}
