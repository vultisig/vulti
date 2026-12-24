// A Rust object passed as an argument while another thread destroys it (the
// key screens close as a picture that came is still being checked): the call
// finishes or throws, and never reads freed memory
// (scripts/guard-kotlin-handles.sh). Unguarded, this ends the process.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

fun handleTest() {
    val key = HiddenPicture()
    val read = keyOfPicture(hiddenPng(key))
    check(read.isKeyOf(key), "handles: an object passed as an argument")
    val bytes = key.bytes()
    key.destroy()
    check(try { read.isKeyOf(key); false } catch (_: IllegalStateException) { true }, "handles: one already destroyed is refused")

    val rounds = 20_000
    val keys = Array(rounds) { HiddenPicture.fromBytes(bytes) }
    val start = CyclicBarrier(2)
    var right = 0; var refused = 0
    val user = thread {
        for (k in keys) {
            start.await()
            try { if (read.isKeyOf(k)) right++ } catch (_: IllegalStateException) { refused++ }
        }
    }
    for (k in keys) { start.await(); k.destroy() }
    user.join()
    check(right + refused == rounds, "handles: destroyed during $rounds calls, each is answered or refused ($right / $refused)")
    read.destroy()
}
