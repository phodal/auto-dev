package cc.unitmesh.autodev.example

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val DEADLINE_MS = 30_000L

/** Runs one real Node check, cancels it with SIGTERM at a loopback barrier, returns observed facts. */
internal fun Example.cancelCheck(): JsonObject {
    val effect = root.resolve("effect.txt")
    fun command(id: String) = cliCommand("checks", "run", "--allow-shell", "--request-id", id, "--file", "hold.mjs")
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        server.soTimeout = DEADLINE_MS.toInt()
        Files.writeString(repo.resolve("hold.mjs"), holdScript(effect, server.localPort))
        val child = start("cancel.log", command("cancel"))
        try {
            server.accept().use { socket ->
                socket.soTimeout = DEADLINE_MS.toInt()
                val pid = socket.getInputStream().bufferedReader().readLine().toLong()
                val node = child.descendants().use { handles ->
                    handles.filter { it.pid() == pid }.findFirst().orElseThrow()
                }
                val running = show("running.json")
                val row = running.getValue("history").jsonArray.last().jsonObject
                check(running.text("execution") == "RUNNING" && row["evidence"] is JsonNull)
                check(running.getValue("unknowns").jsonArray.size == 1)

                // Observe the signal, the actual child exit and the durable task separately.
                child.destroy()
                check(child.waitFor(DEADLINE_MS, TimeUnit.MILLISECONDS) && child.exitValue() != 0)
                record("cancel.log", child)
                node.onExit().get(DEADLINE_MS, TimeUnit.MILLISECONDS)
                check(!node.isAlive)
                val socketClosed = socket.getInputStream().read() == -1
                check(socketClosed)
                val cancelled = show("cancelled.json")
                check(cancelled.text("execution") == "CANCELLED" && cancelled.text("reason") == "unknown_outcome")
                check(cancelled["unknowns"] == running["unknowns"])
                for (id in listOf("cancel", "new-id")) {
                    check(execute("reject-$id.log", command(id), 3).isEmpty())
                }
                check(Files.readString(effect) == "x")
                return buildJsonObject {
                    put("pid", pid)
                    put("exitCode", child.exitValue())
                    put("nodeGone", !node.isAlive)
                    put("socketClosed", socketClosed)
                    put("running", running.text("execution"))
                    put("cancelled", cancelled.text("execution"))
                    put("effect", Files.readString(effect))
                }
            }
        } finally {
            if (child.isAlive) {
                child.descendants().use { handles -> handles.forEach { it.destroyForcibly() } }
                child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }
}

/** Node appends one x, then sends its PID and blocks until the listener closes the socket. */
private fun holdScript(effect: Path, port: Int): String {
    val marker = JsonPrimitive(effect.toString())
    return """
        import test from 'node:test';
        import { appendFileSync } from 'node:fs';
        import { connect } from 'node:net';
        test('hold', async () => {
          appendFileSync($marker, 'x');
          const socket = connect($port, '127.0.0.1', () => socket.write(String(process.pid) + '\n'));
          await new Promise(resolve => socket.once('close', resolve));
        });
    """.trimIndent()
}
