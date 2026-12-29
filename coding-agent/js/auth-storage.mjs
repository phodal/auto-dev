import { JsAuthStorage, JsMemoryAuthBackend } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

// The default store never opens a file, inherits environment variables or runs commands.
export class AuthStorage extends JsAuthStorage {
  static inMemory(data = {}, configValues) {
    return new this(new JsMemoryAuthBackend(JSON.stringify(data)), configValues);
  }

  static fromStorage(backend, configValues) {
    return new this(backend, configValues);
  }
}
