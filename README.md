# AutoDev 4.0

> **WIP (Work in Progress)**  
> AutoDev 4.0 is being developed on the `autodev4` branch. Commands, layout, and supported surfaces will keep changing while the new runtime is built.

AutoDev 4.0 is a Kotlin Multiplatform coding agent you can run without an IDE. The independent build lives in [`autodev4/`](autodev4/). Build the JVM CLI, point it at a model endpoint, and work inside a local workspace. Editors can attach as ACP clients over stdio.

```text
You / editor
    |  CLI prompt, or ACP stdio from an IDE
    v
cli  ->  host  ->  coding-agent  ->  agent  ->  ai
                                      \-> schema
```

The host binds the workspace and permissions for each run. File writes go through authorization and receipts. Session history is stored outside the project directory.

Today you can use the JVM CLI, the ACP stdio server, and the Node SDK. The CLI binary is named `autodev3` and its environment variables retain the `AUTODEV3_` prefix.

Start here: [`autodev4/README.md`](autodev4/README.md). Runtime design: [`autodev4/ARCHITECTURE.md`](autodev4/ARCHITECTURE.md).

## Earlier products

The Xiuper / `mpp-*` modules remain in the repository for existing entry points.

- **AutoDev Xiuper / 3.0 line**: [`mpp-core`](mpp-core/README.md), [`mpp-ui`](mpp-ui/README.md), and the other `mpp-*` modules in this repository
- **AutoDev 2.0** (stable): [`autodev2` branch](https://github.com/phodal/auto-dev/tree/autodev2)

## License

This code is distributed under the MPL 2.0 license. See [`LICENSE`](LICENSE).
