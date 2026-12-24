// A task stays in the home it was begun for (docs/APP-PROTOCOL.md "Homes").
// The app acts on "the home in front" (or the one (+) is making). A task
// handed to another thread must not read that again when it runs: the user
// may have brought the other vault to the front meanwhile. So each task is
// pinned, when it is handed over, to the home that was acting then, and
// "the acting home" read on its thread is that home for as long as it runs.
// A task begun from a user check (or from a task so begun) is a flow: while
// one is waiting or running, no other vault comes to the front.
package com.vulti.engine

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

class HomePin(
    /** The home acting now, for a thread that is not pinned. */
    private val now: () -> Home?,
    /** +1 when a flow's task is handed over, -1 when it has run (any thread). */
    private val held: (Int) -> Unit,
) {
    private val pin = ThreadLocal<Home?>()
    private val flow = ThreadLocal<Boolean>()

    /** The home this thread's task was begun for; null on a thread that runs no pinned task. */
    val pinned: Home? get() = pin.get()

    /** This thread is in a flow: what it hands over holds the front. */
    val flowing: Boolean get() = flow.get() == true

    /** [body] in [home], as a flow or not; what was before is put back after. */
    fun <T> within(home: Home?, flowing: Boolean = this.flowing, body: () -> T): T {
        val oldPin = pin.get()
        val oldFlow = flow.get()
        pin.set(home); flow.set(flowing)
        try { return body() } finally { pin.set(oldPin); flow.set(oldFlow) }
    }

    /**
     * The running task changed which home acts itself (it deleted a vault,
     * or a scanned code was another vault's): it goes on in whatever acts
     * now, or in [to].
     */
    fun free(to: Home? = null) { pin.set(to) }

    /** [r], to be run on another thread: in the home acting now; holding the front if this is a flow (or [asFlow]). */
    fun wrap(r: Runnable, asFlow: Boolean = false): Runnable {
        val home = pin.get() ?: try { now() } catch (_: Exception) { null }
        val f = asFlow || flowing
        if (f) held(1)
        val done = java.util.concurrent.atomic.AtomicBoolean()
        return object : Runnable, Dropped {
            override fun run() { try { within(home, f) { r.run() } } finally { drop() } }
            override fun drop() { if (f && !done.getAndSet(true)) held(-1) }
        }
    }

    /** A wrapped task that will never run: its hold goes. */
    interface Dropped { fun drop() }

    /** [under], every task of which runs pinned ([wrap]); with [flows], each is a flow of its own. */
    fun executor(under: ExecutorService, flows: Boolean = false): ExecutorService = object : ExecutorService by under {
        override fun execute(command: Runnable) {
            val w = wrap(command, flows)
            try { under.execute(w) } catch (e: Throwable) { (w as Dropped).drop(); throw e }
        }
        // (Through [execute]: a Future cancelled while it waits still passes through the wrapper, which lets its hold go.)
        override fun submit(task: Runnable): Future<*> = java.util.concurrent.FutureTask<Any?>(task, null).also { execute(it) }
        override fun <T> submit(task: Runnable, result: T): Future<T> = java.util.concurrent.FutureTask(task, result).also { execute(it) }
        override fun <T> submit(task: Callable<T>): Future<T> = java.util.concurrent.FutureTask(task).also { execute(it) }
        // Tasks that never ran: each one's hold goes.
        override fun shutdownNow(): MutableList<Runnable> = under.shutdownNow().onEach { (it as? Dropped)?.drop() }
        // Not used by the apps, and would run unpinned: refused rather than wrong.
        override fun <T> invokeAll(tasks: MutableCollection<out Callable<T>>): MutableList<Future<T>> = throw UnsupportedOperationException()
        override fun <T> invokeAll(tasks: MutableCollection<out Callable<T>>, timeout: Long, unit: java.util.concurrent.TimeUnit): MutableList<Future<T>> = throw UnsupportedOperationException()
        override fun <T> invokeAny(tasks: MutableCollection<out Callable<T>>): T = throw UnsupportedOperationException()
        override fun <T> invokeAny(tasks: MutableCollection<out Callable<T>>, timeout: Long, unit: java.util.concurrent.TimeUnit): T = throw UnsupportedOperationException()
    }
}
