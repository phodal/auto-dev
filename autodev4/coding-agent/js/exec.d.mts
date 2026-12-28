export interface ExecOptions {
  signal?: AbortSignal;
  timeout?: number;
  cwd?: string;
  maxBuffer?: number;
}

export interface ExecResult {
  stdout: string;
  stderr: string;
  code: number;
  killed: boolean;
  truncated: boolean;
}

/** Injected Node ports. spawn is required; buffer and decoder limits stay on the host. */
export interface ExecHost {
  spawn: (...args: unknown[]) => unknown;
  child_process?: { spawn?: (...args: unknown[]) => unknown };
  buffer?: { constants?: { MAX_STRING_LENGTH?: number } };
  constants?: { MAX_STRING_LENGTH?: number };
  MAX_STRING_LENGTH?: number;
  StringDecoder?: new (encoding: string) => { write(chunk: unknown): string; end(): string };
  string_decoder?: {
    StringDecoder?: new (encoding: string) => { write(chunk: unknown): string; end(): string };
  };
  signals?: Record<string, number>;
  os?: { constants?: { signals?: Record<string, number> } };
  osConstants?: { signals?: Record<string, number> };
}

export declare function createExecCommand(host: ExecHost): typeof execCommand;

/** Run a command with shell:false. Missing compiled Kotlin fails closed. */
export declare function execCommand(
  command: string,
  args: string[],
  cwd: string,
  options?: ExecOptions,
): Promise<ExecResult>;
