// The grants a remote agent holds (SPEC.md 6.33), so one for a week or a
// year outlasts a restart: each sealed to the agent's device key, as the
// owner sent it, never a password in the clear. The file goes with the last.
package com.vulti.desktop.agent

import com.vulti.desktop.core.Fs
import com.vulti.engine.B64
import com.vulti.engine.GrantStore
import com.vulti.engine.Json
import java.nio.file.Files
import java.nio.file.Path

class SealedGrants(private val file: Path) : GrantStore {
    @Synchronized override fun load(): List<ByteArray> =
        if (!Files.isRegularFile(file)) emptyList()
        else (Json.parseObject(Files.readString(file))["grants"] as? List<*>).orEmpty().mapNotNull { (it as? String)?.let(B64::decode) }

    @Synchronized override fun save(sealed: List<ByteArray>) {
        if (sealed.isEmpty()) { Files.deleteIfExists(file); return }
        Fs.writeAtomic(file, Json.write(mapOf("v" to 1, "grants" to sealed.map { B64.encode(it) })).toByteArray(Charsets.UTF_8))
    }
}
