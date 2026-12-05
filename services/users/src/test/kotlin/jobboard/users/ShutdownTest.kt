package jobboard.users

import java.net.BindException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShutdownTest {

    /** An Error, not an Exception: a step that dies this way must not skip the steps after it. */
    private class StepError : Error("simulated step error")

    @Test
    fun `steps run in the order they were given`() {
        val ran = ArrayList<String>()
        val failed = ShutdownSteps(
            listOf(
                ShutdownStep("http server") { ran += "http server" },
                ShutdownStep("outbox relay") { ran += "outbox relay" },
                ShutdownStep("kafka producer") { ran += "kafka producer" },
                ShutdownStep("valkey") { ran += "valkey" },
                ShutdownStep("database pool") { ran += "database pool" },
            ),
        ).run()

        assertEquals(listOf("http server", "outbox relay", "kafka producer", "valkey", "database pool"), ran)
        assertTrue(failed.isEmpty())
    }

    @Test
    fun `a failing step does not skip the steps after it`() {
        val ran = ArrayList<String>()
        val failed = ShutdownSteps(
            listOf(
                ShutdownStep("first") { ran += "first" },
                ShutdownStep("throws") { ran += "throws"; throw IllegalStateException("close failed") },
                ShutdownStep("errors") { ran += "errors"; throw StepError() },
                ShutdownStep("last") { ran += "last" },
            ),
        ).run()

        assertEquals(listOf("first", "throws", "errors", "last"), ran)
        assertEquals(listOf("throws", "errors"), failed)
    }

    @Test
    fun `bind failure is recognised anywhere in the cause chain`() {
        assertTrue(isBindFailure(BindException("Address already in use")))
        assertTrue(isBindFailure(RuntimeException("start failed", IOException("wrapper", BindException("in use")))))
        assertFalse(isBindFailure(IOException("something else")))
        assertFalse(isBindFailure(IllegalStateException("no cause")))
    }

    @Test
    fun `a cyclic cause chain does not hang the bind check`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertFalse(isBindFailure(a))
    }
}
