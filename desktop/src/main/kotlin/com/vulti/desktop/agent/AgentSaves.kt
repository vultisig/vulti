// What a remote agent saved, so vulti_status can list each save, whether it
// was delivered and, where the owner's next package shows it, whether they
// kept it; and so vulti_cancel can withdraw one not yet delivered. Never a
// password: an edit's new password is kept only as a check (SHA-256 with the
// save's id), enough to see it again in a package.
package com.vulti.desktop.agent

import com.vulti.desktop.core.Fs
import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import com.vulti.engine.hex
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * One save: [id] its inbox item; [kind] "add", "edit", "retire", "label" or
 * "note"; [what] what it does, in words; [login] the shared login's entry
 * id ("" for an add, or when not known); [check] for a new password.
 */
data class AgentSave(
    val id: String, val atMs: Long, val kind: String, val what: String,
    val site: String, val username: String, val newUsername: String = "",
    val login: String = "", val check: String = "",
) {
    fun toJson(): Map<String, Any> = mapOf("id" to id, "at" to atMs, "kind" to kind, "what" to what, "site" to site,
        "username" to username, "new_username" to newUsername, "login" to login, "check" to check)

    /** Whether [password] is the one this save carried. */
    fun carries(password: String): Boolean = check.isNotEmpty() && check == checkOf(id, password)

    companion object {
        fun checkOf(id: String, password: String): String =
            hex(MessageDigest.getInstance("SHA-256").digest("vulti-agent-save\n$id\n$password".toByteArray(Charsets.UTF_8)))

        fun from(o: JsonObject): AgentSave? {
            val id = o["id"] as? String ?: return null
            if (id.isEmpty() || !id.all { it.isLetterOrDigit() }) return null
            return AgentSave(id, (o["at"] as? Number)?.toLong() ?: 0L, o["kind"] as? String ?: "", o["what"] as? String ?: "",
                o["site"] as? String ?: "", o["username"] as? String ?: "", o["new_username"] as? String ?: "",
                o["login"] as? String ?: "", o["check"] as? String ?: "")
        }
    }
}

class AgentSaves(private val file: Path) {
    @Synchronized fun all(): List<AgentSave> = try {
        if (!Files.isRegularFile(file)) emptyList()
        else (Json.parseObject(Files.readString(file))["saves"] as? List<*>).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(AgentSave::from) }
    } catch (_: Exception) { emptyList() }

    /**
     * Adds [save]. [pending]: the saves not yet delivered; delivered ones go
     * after [KEEP_MS], and past [MAX] the oldest delivered go first.
     */
    @Synchronized fun add(saves: List<AgentSave>, pending: Set<String>) { if (saves.isNotEmpty()) write(all() + saves, pending) }

    @Synchronized fun remove(id: String, pending: Set<String>) = write(all().filter { it.id != id }, pending)

    private fun write(saves: List<AgentSave>, pending: Set<String>) {
        val now = System.currentTimeMillis()
        var kept = saves.filter { it.id in pending || now - it.atMs < KEEP_MS }
        if (kept.size > MAX) {
            val drop = kept.filter { it.id !in pending }.take(kept.size - MAX).map { it.id }.toSet()
            kept = kept.filter { it.id !in drop }.takeLast(MAX)
        }
        Fs.writeAtomic(file, Json.write(mapOf("v" to 1, "saves" to kept.map { it.toJson() })).toByteArray(Charsets.UTF_8))
    }

    companion object {
        /** How long a delivered save stays listed. */
        const val KEEP_MS = 14L * 24 * 3600 * 1000
        const val MAX = 5000
    }
}
