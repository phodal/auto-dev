import { createExtensionResourceLoader, SessionManager } from "@unit-mesh/autodev-sdk";
// @ts-expect-error The browser host has no local file importer.
import { loadExtensionModule } from "@unit-mesh/autodev-sdk/host";
// @ts-expect-error The browser entry has no file tools.
import { createReadTool } from "@unit-mesh/autodev-sdk";
// @ts-expect-error The browser entry only creates memory sessions.
SessionManager.open("file.jsonl");
void createExtensionResourceLoader;
