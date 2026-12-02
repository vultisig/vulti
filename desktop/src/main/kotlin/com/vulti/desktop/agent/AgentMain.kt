// vulti-agent: Vulti for an AI agent on its own server (docs/REMOTE-AGENT.md).
//
//   vulti-agent [--dir DIR] [--name NAME] join 'VULTI…'
//   vulti-agent [--dir DIR] mcp
//   vulti-agent [--dir DIR] status
//
// stdout belongs to MCP in `mcp`: everything else goes to stderr.
package com.vulti.desktop.agent

import com.vulti.engine.Outcome
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.system.exitProcess

private const val USAGE = """usage: vulti-agent [--dir DIR] [--name NAME] join '<share code>'
       vulti-agent [--dir DIR] mcp
       vulti-agent [--dir DIR] status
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
                when (val o = agent.join(code)) {
                    is Outcome.SharedBy -> println(if (o.updated) "Updated from ${o.from}." else "Shared by ${o.from}.")
                    Outcome.NotShared -> fail("Not shared.")
                    Outcome.NoLongerShared -> fail("No longer shared: the owner removed this agent.")
                    is Outcome.Failed -> fail("Failed: ${o.reason}. Is the share code still showing?")
                    else -> fail("Failed: $o")
                }
            }
        }
        "mcp" -> RemoteAgent(dir, shown).use { agent ->
            val mcp = AgentMcp(agent)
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

private fun hostName(): String = try { java.net.InetAddress.getLocalHost().hostName.substringBefore('.') } catch (_: Exception) { "server" }

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
