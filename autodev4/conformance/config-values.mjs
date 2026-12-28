// Only the offline test runner supplies a shell. It gives each suite a temporary
// home and an explicit environment. The SDK itself ships no command executor.
import { spawnSync } from "node:child_process";
import { ConfigValues } from "../coding-agent/js/config-values.mjs";
import { getShellConfig, SHELL_COMMAND_ENV_VAR } from "../../build/pi-reference/packages/coding-agent/src/utils/shell.ts";

if (process.env.PI_OFFLINE !== "1" || !["configValues", "modelRegistry", "authStorage"].includes(process.env.AUTODEV_SUITE)) {
  throw new Error("This host is reserved for offline Pi config tests");
}

export const configValues = new ConfigValues({
  environment: name => process.env[name],
  execute(command) {
    const { shell, args, commandTransport = "argv" } = getShellConfig();
    const stdin = commandTransport === "stdin";
    const result = spawnSync(shell, commandTransport === "argv" ? [...args, command] : args, {
      input: stdin ? command : undefined,
      env: commandTransport === "env" ? { ...process.env, [SHELL_COMMAND_ENV_VAR]: command } : undefined,
      encoding: "utf8", timeout: 10000, stdio: [stdin ? "pipe" : "ignore", "pipe", "ignore"], windowsHide: true,
    });
    return result.status === 0 ? result.stdout : undefined;
  },
});

export const resolveConfigValue = configValues.resolveConfigValue.bind(configValues);
export const resolveConfigValueUncached = configValues.resolveConfigValueUncached.bind(configValues);
export const clearConfigValueCache = configValues.clearConfigValueCache.bind(configValues);
