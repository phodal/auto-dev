package cc.unitmesh.autodev.context

private fun found(path: String, lines: List<String>) = extractSymbols(path, lines)
private fun named(path: String, lines: List<String>, name: String) = found(path, lines).filter { it.name == name }

fun main() {
    val groups = linkedMapOf<String, () -> Boolean>(
        "split-class-method" to {
            named(
                "ledger.js",
                listOf("class Ledger", "{", "  write() {", "    return 1;", "  }", "}"),
                "Ledger::write",
            ).isNotEmpty()
        },
        "static-class-method" to {
            named(
                "ledger.js",
                listOf("class Ledger {", "  static create() {", "    return 1;", "  }", "}"),
                "Ledger::create",
            ).isNotEmpty()
        },
        "default-export-class" to {
            val lines = listOf("export default class Wallet {", "  open() {", "    return 1;", "  }", "}")
            named("wallet.js", lines, "Wallet").any { it.kind == "type" } &&
                named("wallet.js", lines, "Wallet::open").isNotEmpty()
        },
        "concise-arrow-span" to {
            val lines = listOf("const identity = x => x", "function unrelated() {", "  return 1;", "}")
            named("ledger.js", lines, "identity").any { it.start == 1 && it.end == 1 } &&
                named("ledger.js", lines, "unrelated").any { it.start == 2 }
        },
        "sql-quoted-semicolon" to {
            named(
                "schema.sql",
                listOf("CREATE TABLE t (", "  marker TEXT DEFAULT ';',", "  value INTEGER", ");"),
                "t",
            ).any { it.end == 4 }
        },
        "sql-comment-semicolon" to {
            named(
                "schema.sql",
                listOf("CREATE TABLE t (", "  value INTEGER -- keep ; here", ");"),
                "t",
            ).any { it.end == 3 }
        },
        "rust-inline-struct" to {
            val lines = listOf("pub struct Point { x: i32, y: i32 }")
            named("point.rs", lines, "Point::x").any { it.kind == "field" && it.start == 1 } &&
                named("point.rs", lines, "Point::y").any { it.kind == "field" }
        },
        "rust-path-field" to {
            val symbols = found("wrap.rs", listOf("struct Wrap { inner: foo::Bar }"))
            symbols.any { it.name == "Wrap::inner" && it.kind == "field" } &&
                symbols.none { it.kind == "field" && (it.bare == "foo" || it.bare == "Bar") }
        },
        "keep-js-class" to {
            val lines = listOf("class Ledger {", "  write() {", "    return 1;", "  }", "}")
            named("ledger.js", lines, "Ledger").any { it.kind == "type" } &&
                named("ledger.js", lines, "Ledger::write").isNotEmpty()
        },
        "keep-multiline-arrow" to {
            named("ledger.js", listOf("const load = (x) =>", "  wrap(x);"), "load").any { it.end == 2 }
        },
        "keep-rust-fields" to {
            val lines = listOf("struct Point {", "    x: i32,", "    y: i32,", "}")
            named("point.rs", lines, "Point::x").isNotEmpty() && named("point.rs", lines, "Point::y").isNotEmpty()
        },
        "keep-python-and-table" to {
            named("pay.py", listOf("def charge():", "    return 1"), "charge").isNotEmpty() &&
                named("schema.sql", listOf("CREATE TABLE t (", "  value INTEGER", ");"), "t").any { it.end == 3 }
        },
    )
    for ((name, check) in groups) {
        val ok = try { check() } catch (_: Throwable) { false }
        println("$name=${if (ok) "ok" else "fail"}")
    }
}
