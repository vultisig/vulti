// UserCheck on Linux: polkit. The action org.vulti.desktop.verify
// (desktop/packaging/linux/org.vulti.desktop.policy, installed by the
// package into /usr/share/polkit-1/actions) has allow_active=auth_self: the
// session's authentication agent asks for THIS account's password (or
// fingerprint, through PAM), every time (auth_self, not auth_self_keep, so
// nothing is retained).
//
// The check runs `pkcheck --action-id org.vulti.desktop.verify --process
// <pid>,<start-time> --allow-user-interaction` for this process. The
// pid,start-time form (not a bare pid) avoids the pid-reuse race
// (CVE-2013-4288) and is understood by every polkit since 0.105, which is
// what glibc-2.28-era distributions ship. Exit 0 = authorized; 1 = not
// authorized; 2 = no agent could ask / not allowed to ask; 3 = the dialog
// was dismissed; 127 = error (for example, the policy is not installed).
//
// The reason: polkit refuses caller-supplied details (including
// polkit.message, the override for the dialog text) from an unprivileged
// caller, so the dialog shows the policy's fixed message, not [reason]. The
// UI should show the reason in its own window while the dialog is up.
//
// Without an agent (a bare window manager with no polkit agent started, an
// SSH session, a kiosk), pkcheck returns 2 at once and verify() is false;
// available() tries to tell beforehand by looking for a known agent
// process of this user (a heuristic: an agent it does not know makes
// available() false although verify() would work). With VULTI_DEV=1 and no
// polkit at all, verify() says yes without asking (development only).
//
// Unverified here (written on a Mac): the pkcheck runs and the agent list.
package com.vulti.desktop.platform.linux

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

object PolkitInfo {
    const val ACTION = "org.vulti.desktop.verify"
    val POLICY_DIRS = listOf("/usr/share/polkit-1/actions", "/usr/local/share/polkit-1/actions")
    const val POLICY_FILE = "org.vulti.desktop.policy"

    /**
     * Process names (argv[0] basename) of polkit authentication agents, and
     * of shells with a built-in agent.
     */
    val AGENTS = setOf(
        "gnome-shell", "cinnamon", "phosh", "budgie-polkit-dialog", "gala",
        "polkit-gnome-authentication-agent-1", "polkit-kde-authentication-agent-1",
        "polkit-mate-authentication-agent-1", "mate-polkit", "xfce-polkit", "lxpolkit",
        "lxqt-policykit-agent", "polkit-efl-authentication-agent-1", "hyprpolkitagent",
        "io.elementary.desktop.agent-polkit", "pantheon-agent-polkit", "deepin-polkit-agent",
        "ukui-polkit", "cosmic-osd", "soteria", "polkit-dumb-agent", "ts-polkitagent",
    )

    fun isAgent(argv0: String): Boolean = argv0.substringAfterLast('/') in AGENTS

    /**
     * The process start time (field 22 of /proc/<pid>/stat, clock ticks
     * since boot). The command name (field 2) may contain spaces and ')', so
     * fields are counted from after the last ')'.
     */
    fun startTime(stat: String): Long? {
        val rest = stat.substringAfterLast(')', "").trim()
        if (rest.isEmpty()) return null
        val f = rest.split(' ').filter { it.isNotEmpty() }
        // rest starts at field 3 (state); field 22 is index 19.
        return f.getOrNull(19)?.toLongOrNull()
    }

    fun subject(pid: Long, stat: String): String? = startTime(stat)?.let { "$pid,$it" }

    fun command(subject: String): List<String> =
        listOf("pkcheck", "--action-id", ACTION, "--process", subject, "--allow-user-interaction")
}

internal class Polkit {
    private val dev = com.vulti.desktop.platform.vultiDevEnabled()

    private fun pkcheck(): Path? =
        (System.getenv("PATH").orEmpty().split(':').filter { it.isNotEmpty() } + listOf("/usr/bin", "/bin"))
            .map { Paths.get(it, "pkcheck") }
            .firstOrNull { Files.isExecutable(it) }

    private fun policyInstalled(): Boolean = PolkitInfo.POLICY_DIRS.any { Files.isRegularFile(Paths.get(it, PolkitInfo.POLICY_FILE)) }

    private fun agentRunning(): Boolean {
        val uid = try { Files.getAttribute(Paths.get("/proc/self"), "unix:uid") } catch (e: Exception) { return false }
        return try {
            Files.list(Paths.get("/proc")).use { s ->
                s.filter { it.fileName.toString().all(Char::isDigit) }.anyMatch { p ->
                    try {
                        if (Files.getAttribute(p, "unix:uid") != uid) return@anyMatch false
                        val cmd = Files.readAllBytes(p.resolve("cmdline"))
                        val argv0 = String(cmd, 0, cmd.indexOf(0).let { if (it < 0) cmd.size else it })
                        PolkitInfo.isAgent(argv0)
                    } catch (e: Exception) {
                        false
                    }
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    fun available(): Boolean {
        if (pkcheck() == null || !policyInstalled()) return dev
        return agentRunning()
    }

    fun verify(@Suppress("UNUSED_PARAMETER") reason: String): Boolean {
        val tool = pkcheck()
        if (tool == null || !policyInstalled()) return dev
        val pid = ProcessHandle.current().pid()
        val stat = try { String(Files.readAllBytes(Paths.get("/proc/self/stat"))) } catch (e: Exception) { return false }
        val subject = PolkitInfo.subject(pid, stat) ?: return false
        val cmd = PolkitInfo.command(subject).toMutableList().also { it[0] = tool.toString() }
        return try {
            val p = ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (!p.waitFor(5, TimeUnit.MINUTES)) {
                p.destroy()
                false
            } else {
                p.exitValue() == 0
            }
        } catch (e: Exception) {
            false
        }
    }
}
