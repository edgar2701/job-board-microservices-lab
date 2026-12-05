package jobboard.users

import org.slf4j.LoggerFactory
import java.net.BindException

private val lifecycleLog = LoggerFactory.getLogger("jobboard.users.lifecycle")

/** One named step of an orderly shutdown, or of the cleanup after a failed startup. */
class ShutdownStep(val name: String, val action: () -> Unit)

/**
 * Runs [steps] in the order given. A step that throws (an Exception or an Error) is logged by class only, and the
 * steps after it still run: one failing close never skips the rest. Returns the names of the failed steps.
 */
class ShutdownSteps(private val steps: List<ShutdownStep>) {
    fun run(): List<String> {
        val failed = ArrayList<String>()
        for (step in steps) {
            try {
                step.action()
                lifecycleLog.info("shutdown step {} done", step.name)
            } catch (e: Throwable) {
                failed += step.name
                lifecycleLog.error("shutdown step {} failed ({})", step.name, e.javaClass.name)
            }
        }
        return failed
    }
}

/** True when a [BindException] is anywhere in the cause chain (Netty wraps the bind failure). */
fun isBindFailure(e: Throwable): Boolean = causeChain(e).any { it is BindException }
