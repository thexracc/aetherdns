package app.aetherdns.vpn

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

fun interface ScheduledTask {
    fun cancel()
}

fun interface TimeoutScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): ScheduledTask
}

class ExecutorTimeoutScheduler(
    private val executor: ScheduledExecutorService,
) : TimeoutScheduler {
    override fun schedule(delayMs: Long, task: () -> Unit): ScheduledTask {
        val future = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return ScheduledTask { future.cancel(false) }
    }
}
