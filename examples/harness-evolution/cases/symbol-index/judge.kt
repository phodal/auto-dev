package cc.unitmesh.autodev.context

private fun found(path: String, lines: List<String>) = extractSymbols(path, lines)
private fun named(path: String, lines: List<String>, name: String) = found(path, lines).filter { it.name == name }

fun main() {
    val groups = linkedMapOf<String, () -> Boolean>(
        "js-class-type" to {
            named("ledger.js", listOf("class Ledger {", "  write() {", "    return 1;", "  }", "}"), "Ledger")
                .any { it.kind == "type" && it.start == 1 }
        },
        "js-class-method" to {
            named("ledger.js", listOf("class Ledger {", "  write() {", "    return 1;", "  }", "}"), "Ledger::write")
                .any { it.kind == "function" && it.start == 2 }
        },
        "js-module-class" to {
            val lines = listOf("export class Ledger {", "  write() {", "    return 1;", "  }", "}")
            named("ledger.mjs", lines, "Ledger").any { it.kind == "type" } &&
                named("ledger.ts", lines, "Ledger::write").isNotEmpty()
        },
        "js-async-method" to {
            named(
                "ledger.js",
                listOf("class Ledger {", "  async write() {", "    return 1;", "  }", "}"),
                "Ledger::write",
            ).isNotEmpty()
        },
        "js-multiline-arrow" to {
            named("ledger.js", listOf("const load = (x) =>", "  wrap(x);"), "load").any { it.start == 1 && it.end == 2 }
        },
        "js-dollar-binding" to {
            named("ledger.js", listOf("const \$id = (x) => x;"), "\$id").any { it.start == 1 && it.end == 1 }
        },
        "rust-variant-fields" to {
            val lines = listOf("enum Shape {", "    Rect { w: i32, h: i32 },", "}")
            named("shape.rs", lines, "Shape::Rect::w").any { it.kind == "field" } &&
                named("shape.rs", lines, "Shape::Rect::h").any { it.kind == "field" }
        },
        "sql-view" to {
            named("schema.sql", listOf("CREATE VIEW recent AS SELECT 1;"), "recent").any { it.kind == "type" }
        },
        "sql-virtual-table" to {
            named("schema.sql", listOf("CREATE VIRTUAL TABLE docs USING fts5(body);"), "docs").any { it.kind == "type" }
        },
        "keep-js-function" to {
            named("ledger.js", listOf("function charge() {", "  return 1;", "}"), "charge")
                .any { it.start == 1 && it.end == 3 }
        },
        "keep-rust-fields" to {
            val lines = listOf("struct Point {", "    x: i32,", "    y: i32,", "}")
            named("point.rs", lines, "Point::x").any { it.kind == "field" } &&
                named("point.rs", lines, "Point::y").any { it.kind == "field" }
        },
        "keep-python-and-table" to {
            named("pay.py", listOf("def charge():", "    return 1"), "charge").isNotEmpty() &&
                named("schema.sql", listOf("CREATE TABLE t (", "  value INTEGER", ");"), "t")
                    .any { it.kind == "type" && it.end == 3 }
        },
    )
    for ((name, check) in groups) {
        val ok = try { check() } catch (_: Throwable) { false }
        println("$name=${if (ok) "ok" else "fail"}")
    }
}
