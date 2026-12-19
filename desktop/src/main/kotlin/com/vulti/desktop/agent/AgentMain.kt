// vulti-agent: Vulti for an AI agent on its own server (docs/REMOTE-AGENT.md).
//
//   vulti-agent [--dir DIR] [--name NAME] join 'VULTI…'
//   vulti-agent [--dir DIR] mcp
//   vulti-agent [--dir DIR] status
//   vulti-agent --version
//
// stdout belongs to MCP in `mcp`: everything else goes to stderr.
package com.vulti.desktop.agent

import com.vulti.engine.Outcome
import com.vulti.engine.UNKNOWN_DEVICE
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.system.exitProcess

private const val USAGE = """usage: vulti-agent [--dir DIR] [--name NAME] join '<share code>'
       vulti-agent [--dir DIR] mcp
       vulti-agent [--dir DIR] status
       vulti-agent --version
DIR defaults to ~/.vulti-agent. NAME (what the owner sees) is kept from join."""

fun main(argv: Array<String>) {
    var dir: Path = Paths.get(System.getProperty("user.home"), ".vulti-agent")
    var name: String? = null
    val rest = ArrayList<String>()
    var i = 0
    while (i < argv.size) {
        when (val a = argv[i]) {
            "--dir" -> dir = Paths.get(argv.getOrNull(++i) ?: fail("--dir needs a folder"))
            "--name" -> name = argv.getOrNull(++i) ?: fail("--name needs a name")
            "-h", "--help" -> { System.err.println(USAGE); exitProcess(0) }
            "-V", "--version" -> { println("vulti-agent $agentVersion"); exitProcess(0) }
            else -> rest += a
        }
        i++
    }
    val nameFile = dir.resolve("name.txt")
    val kept = if (Files.isRegularFile(nameFile)) Files.readString(nameFile).trim() else null
    val shown = name ?: kept ?: "Agent on ${hostName()}"

    when (rest.firstOrNull()) {
        "join" -> {
            val code = rest.getOrNull(1) ?: fail("join needs the share code")
            RemoteAgent(dir, shown).use { agent ->
                if (name != null || kept == null) Files.writeString(nameFile, shown)
                System.err.println("Waiting for the owner to answer \"Share with $shown?\"…")
                when (val o = joinWithRetry(agent, code)) {
                    is Outcome.SharedBy -> println(if (o.updated) "Updated from ${o.from}." else "Shared by ${o.from}.")
                    Outcome.NotShared -> fail("Not shared.")
                    Outcome.NoLongerShared -> fail("No longer shared: the owner removed this agent.")
                    is Outcome.Failed -> fail(if (o.reason == UNKNOWN_DEVICE) "Failed: the share code's device is not one this agent knows as its owner's; nothing was changed."
                        else "Failed: ${o.reason}. Is the share code still showing?")
                    else -> fail("Failed: $o")
                }
            }
        }
        "mcp" -> RemoteAgent(dir, shown).use { agent ->
            val mcp = AgentMcp(agent, agentVersion)
            agent.startSync()
            val out = System.out
            System.setOut(System.err) // nothing else may write to the MCP stream
            val input = System.`in`.bufferedReader(Charsets.UTF_8)
            while (true) {
                val line = input.readLine() ?: break
                if (line.isBlank()) continue
                val reply = mcp.handleLine(line) ?: continue
                out.write((reply + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
        "status" -> RemoteAgent(dir, shown).use { agent ->
            println(when {
                !agent.isMember -> "Nothing shared yet."
                else -> "Shared by ${agent.sharedBy ?: "the owner"}, as \"$shown\". Saves not yet delivered: ${agent.unsynced()}."
            })
        }
        else -> fail(USAGE)
    }
    exitProcess(0)
}

/** How many times join tries when the owner's device cannot be reached. */
private const val JOIN_TRIES = 3

/**
 * Join, saying every 15 s that it is still waiting (so a caller that stops
 * a quiet command keeps it), and trying again, up to [JOIN_TRIES] times,
 * when it failed to reach the owner's device. A No from the owner is final.
 */
private fun joinWithRetry(agent: RemoteAgent, code: String): Outcome {
    val started = System.currentTimeMillis()
    val ticker = Thread {
        try {
            while (true) {
                Thread.sleep(15_000)
                System.err.println("Still waiting (${(System.currentTimeMillis() - started) / 1000} s): reaching the owner's device, " +
                    "or for them to say Share…")
            }
        } catch (_: InterruptedException) {}
    }.apply { isDaemon = true; start() }
    try {
        var o: Outcome = Outcome.NotShared
        for (attempt in 1..JOIN_TRIES) {
            o = agent.join(code)
            // A device it refused is the answer, not a network problem.
            if (o !is Outcome.Failed || o.reason == UNKNOWN_DEVICE || attempt == JOIN_TRIES) break
            System.err.println("Could not finish (${o.reason}); trying again (${attempt + 1} of $JOIN_TRIES)…")
            Thread.sleep(3_000)
        }
        return o
    } finally { ticker.interrupt() }
}

/** The release it is (build.gradle.kts `version`), from the resource the build writes. */
val agentVersion: String by lazy {
    try {
        RemoteAgent::class.java.getResourceAsStream("/vulti-version.txt")?.use { it.readBytes().toString(Charsets.UTF_8).trim() }
    } catch (_: Exception) { null }?.takeIf { it.isNotEmpty() } ?: "unknown"
}

private fun hostName(): String = try { java.net.InetAddress.getLocalHost().hostName.substringBefore('.') } catch (_: Exception) { "server" }

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
