package app.silvr

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.PriorityQueue
import kotlin.coroutines.resume

/**
 * The film engine stays while Silvr is on screen or a shot is developing, and stops after: a grace
 * period after leaving the screen, at once when Silvr is closed.
 */
class EngineKeeperTest {
    @Test
    fun theLastActivityLeavingAnIdleDeveloperStopsTheEngine() = keeperTest { scope, clock ->
        var stops = 0
        val keeper = EngineKeeper(scope, MutableStateFlow(0), wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.detach()
        settle()
        assertEquals(1, stops)
    }

    @Test
    fun aShotStillDevelopingKeepsTheEngineUntilItIsDone() = keeperTest { scope, clock ->
        var stops = 0
        val pending = MutableStateFlow(2)
        val keeper = EngineKeeper(scope, pending, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.detach()
        settle()
        assertEquals("closed right after the shutter: the develop must finish", 0, stops)
        pending.value = 1
        settle()
        assertEquals(0, stops)
        pending.value = 0
        settle()
        assertEquals(1, stops)
    }

    @Test
    fun anActivityComingBackBeforeTheDevelopEndsKeepsTheEngine() = keeperTest { scope, clock ->
        var stops = 0
        val pending = MutableStateFlow(1)
        val keeper = EngineKeeper(scope, pending, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.detach() // recreated: the old activity goes...
        keeper.attach() // ...and the new one arrives while the shot develops
        pending.value = 0
        settle()
        assertEquals(0, stops)
        keeper.detach()
        settle()
        assertEquals(1, stops)
    }

    @Test
    fun oneOfTwoActivitiesLeavingKeepsTheEngine() = keeperTest { scope, clock ->
        var stops = 0
        val keeper = EngineKeeper(scope, MutableStateFlow(0), wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.attach()
        keeper.detach()
        settle()
        assertEquals(0, stops)
        keeper.detach()
        settle()
        assertEquals(1, stops)
    }

    @Test
    fun workThatStartsTheEngineAfterItStoppedStopsItAgain() = keeperTest { scope, clock ->
        var stops = 0
        val pending = MutableStateFlow(0)
        val keeper = EngineKeeper(scope, pending, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.detach()
        settle()
        assertEquals(1, stops)
        pending.value = 1 // a shot the app died before saving, resumed with no activity
        settle()
        pending.value = 0
        settle()
        assertEquals("the engine it started must stop too", 2, stops)
    }

    @Test
    fun shownSaysWhetherSilvrIsOnScreen() = keeperTest { scope, clock ->
        val keeper = EngineKeeper(scope, MutableStateFlow(0), wait = clock::wait) {}
        assertEquals(false, keeper.shown)
        keeper.attach()
        assertEquals("created, not yet started", false, keeper.shown)
        keeper.show()
        assertEquals(true, keeper.shown)
        keeper.hide()
        assertEquals(false, keeper.shown)
    }

    @Test
    fun leavingTheScreenStopsTheEngineOnlyAfterTheGracePeriod() = keeperTest { scope, clock ->
        var stops = 0
        val keeper = EngineKeeper(scope, MutableStateFlow(0), graceMs = GRACE, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.show()
        keeper.hide() // HOME
        clock.advanceBy(GRACE - 1)
        assertEquals("a share sheet or a quick switch comes back to a warm engine", 0, stops)
        clock.advanceBy(1)
        assertEquals(1, stops)
    }

    @Test
    fun comingBackWithinTheGracePeriodKeepsTheEngine() = keeperTest { scope, clock ->
        var stops = 0
        val keeper = EngineKeeper(scope, MutableStateFlow(0), graceMs = GRACE, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.show()
        keeper.hide()
        clock.advanceBy(GRACE - 1)
        keeper.show()
        clock.advanceBy(GRACE * 2)
        assertEquals(0, stops)
    }

    @Test
    fun closingSilvrWhileOffScreenStopsTheEngineAtOnce() = keeperTest { scope, clock ->
        var stops = 0
        val keeper = EngineKeeper(scope, MutableStateFlow(0), graceMs = GRACE, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.show()
        keeper.hide() // BACK: onStop...
        keeper.detach(finishing = true) // ...then onDestroy
        settle()
        assertEquals(1, stops)
    }

    @Test
    fun aConfigurationChangeDoesNotStopTheEngine() = keeperTest { scope, clock ->
        var stops = 0
        val keeper = EngineKeeper(scope, MutableStateFlow(0), graceMs = GRACE, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.show()
        keeper.hide()
        keeper.detach(finishing = false) // recreated, not closed
        keeper.attach()
        keeper.show()
        clock.advanceBy(GRACE * 2)
        assertEquals(0, stops)
    }

    @Test
    fun aShotDevelopingWhenSilvrLeavesTheScreenKeepsTheEngineUntilItIsDone() = keeperTest { scope, clock ->
        var stops = 0
        val pending = MutableStateFlow(1)
        val keeper = EngineKeeper(scope, pending, graceMs = GRACE, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.show()
        keeper.hide()
        clock.advanceBy(GRACE * 2)
        assertEquals("past the grace period, but the develop must finish", 0, stops)
        pending.value = 0
        settle()
        assertEquals(1, stops)
    }

    @Test
    fun comingBackAfterTheEngineStoppedWarmsItUpAgain() = keeperTest { scope, clock ->
        var warmUps = 0
        val keeper = EngineKeeper(scope, MutableStateFlow(0), graceMs = 0, onShownAfterStop = { warmUps++ }, wait = clock::wait) {}
        keeper.attach()
        keeper.show()
        assertEquals("the first start has its own warm-up", 0, warmUps)
        keeper.hide()
        settle()
        keeper.show()
        assertEquals(1, warmUps)
        keeper.hide()
        keeper.show() // back before the stop ran: the engine is still warm
        settle()
        assertEquals(1, warmUps)
    }

    @Test
    fun theStopWaitsForTheRequestHoldingTheEngine() = keeperTest { scope, clock ->
        var stops = 0
        val session = Mutex()
        val keeper = EngineKeeper(scope, MutableStateFlow(0), graceMs = 0, lock = session, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.show()
        session.lock() // an editor render in progress
        keeper.hide()
        settle()
        assertEquals("never mid-request", 0, stops)
        session.unlock()
        settle()
        assertEquals(1, stops)
    }

    @Test
    fun comingBackWhileTheStopWaitsForTheEngineCancelsIt() = keeperTest { scope, clock ->
        var stops = 0
        val session = Mutex()
        val keeper = EngineKeeper(scope, MutableStateFlow(0), graceMs = 0, lock = session, wait = clock::wait) { stops++ }
        keeper.attach()
        keeper.show()
        session.lock()
        keeper.hide()
        settle()
        keeper.show()
        session.unlock()
        settle()
        assertEquals(0, stops)
    }

    @Test
    fun workTheDerivedCountHasNotSeenYetKeepsTheEngine() = keeperTest { scope, clock ->
        var stops = 0
        val session = Mutex()
        val pending = MutableStateFlow(0)
        var workNow = 0
        val keeper = EngineKeeper(scope, pending, graceMs = 0, lock = session, wait = clock::wait, work = { workNow }) { stops++ }
        keeper.attach()
        keeper.show()
        session.lock() // an editor render holds the engine
        keeper.hide()
        settle()
        workNow = 1 // a clip was queued; the derived count hasn't caught up yet
        session.unlock()
        settle()
        assertEquals("the stop reads the work itself once it holds the engine", 0, stops)
        pending.value = 1
        settle()
        workNow = 0
        pending.value = 0
        settle()
        assertEquals(1, stops)
    }

    /**
     * Deterministic virtual clock for [EngineKeeper]'s grace timer: zero wall-clock sleeps,
     * zero background timer threads, and cancellation semantics matching `kotlinx.coroutines.delay`.
     */
    private class VirtualClock {
        private var nowMs = 0L
        private var seq = 0L

        private data class Waiter(val atMs: Long, val id: Long, val cont: CancellableContinuation<Unit>)

        private val waiters = PriorityQueue(compareBy<Waiter> { it.atMs }.thenBy { it.id })

        suspend fun wait(ms: Long) {
            if (ms <= 0L) return
            suspendCancellableCoroutine<Unit> { cont ->
                val waiter = Waiter(nowMs + ms, seq++, cont)
                synchronized(waiters) { waiters.add(waiter) }
                cont.invokeOnCancellation { synchronized(waiters) { waiters.remove(waiter) } }
            }
        }

        suspend fun advanceBy(ms: Long) {
            require(ms >= 0L)
            settle()
            val target = nowMs + ms
            while (true) {
                val next = synchronized(waiters) {
                    val head = waiters.peek() ?: return@synchronized null
                    if (head.atMs > target) null else waiters.poll()
                } ?: break
                nowMs = next.atMs
                if (next.cont.isActive) {
                    next.cont.resume(Unit)
                    settle()
                }
            }
            nowMs = target
            settle()
        }
    }

    private companion object {
        const val GRACE = EngineKeeper.GRACE_MS

        /** Lets every ready coroutine on the test's single-threaded event loop run until it suspends. */
        suspend fun settle() = repeat(10) { yield() }
    }

    /** Runs [body] on a single-threaded event loop with a virtual clock and scope for the keeper. */
    private fun keeperTest(body: suspend (CoroutineScope, VirtualClock) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val clock = VirtualClock()
        try {
            body(scope, clock)
        } finally {
            scope.cancel()
        }
    }
}
