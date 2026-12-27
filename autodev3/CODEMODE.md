# Code Mode Phase 1

Code Mode lets a model run a short guest script that calls host tools. Phase 1 lands in the AutoDev 3 kernel and is read-only on the JVM CLI.

## Design

- `CodeModeEngine` is language-neutral. A request names a `GuestLanguage`. Phase 1 ships `QuickJsCodeModeEngine` only. `GuestLanguage.PYTHON` is reserved for a later sidecar and is not implemented.
- Guest JavaScript runs in QuickJS compiled to WASM inside a Node sidecar process. The VM has no filesystem, network, process, or module loader. The only exit is the host callback.
- Every guest `tools.<name>(args)` call goes through `CodeModeBroker` and `NestedToolCallRunner`. Bound `Registration`s, `Authorizer`, schema checks, and receipts stay on that path.
- Phase 1 policy allows only `Effect.READ` tools. Write and shell tools stay rejected even when `--allow-write` or `--allow-shell` registered them for direct model calls.
- `codemode` cannot be invoked from a guest script.
- Progressive discovery (`api`, `searchTools`, `describeTool`, `describeNamespace`) returns only tools the current session may call from guest code.
- Nested calls are recorded on the parent tool result as `nestedCalls`. Script output is truncated with the existing 2000 line / 50KB limits.
- Timeout and cancellation stop the sidecar and wait for the process to exit.

## Enable

Code Mode is off by default.

```bash
cd autodev3
./gradlew :codemode:installCodemodeSidecar :cli:installDist
export AUTODEV3_MODEL=...
export AUTODEV3_BASE_URL=...
./cli/build/install/autodev3/bin/autodev3 --code-mode --workspace . -- "Summarize README.md"
```

ACP uses the same host path:

```bash
./cli/build/install/autodev3/bin/autodev3 acp --code-mode --workspace .
```

The JVM host needs Node and the sidecar dependencies from `codemode/sidecar`. Installed launches use the bundled `codemode` directory. Development runs must set `AUTODEV3_CODEMODE_HOME`; Code Mode does not search the workspace or launch directory for `sidecar.mjs`.

`--code-mode` does not enable writes or shell. Those flags still apply only to direct tool calls.

## Guest surface

```js
const listing = await tools.ls({});
const body = await tools.read({ path: "README.md" });
text(await searchTools("read"));
return body;
```

Top-level `await` and `return` work. `text()` and `console.log()` append output.
