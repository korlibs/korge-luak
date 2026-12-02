package org.luaj.vm2

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.luaj.test.suspendTest
import org.luaj.vm2.compiler.LuaC
import org.luaj.vm2.lib.*
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Code waiting in `coroutine.resume` must stop when its own scope is cancelled, even if the
 * Lua coroutine it resumed is waiting on something that scope does not control.
 *
 * `waitForever` stands in for any such wait: for example, a coroutine whose context belongs to
 * another scope, or one cross-wired with another script's coroutine (#18).
 *
 * This checks only that the resumer stops. The cancellation reaches Kotlin wrapped in a
 * [LuaError], because `LuaClosure` wraps every exception raised under Lua code.
 */
class CoroutineResumeCancellationTest {
    @Test
    fun resumerCanBeCancelledWhileItsCoroutineWaits() = suspendTest {
        val globals = Globals().apply {
            load(BaseLib())
            load(PackageLib())
            load(TableLib())
            load(StringLib())
            load(CoroutineLib())
            LoadState.install(this)
            LuaC.install(this)
        }
        globals["waitForever"] = object : VarArgFunctionSuspend() {
            override suspend fun invokeSuspend(args: Varargs): Varargs {
                suspendCoroutine<Unit> { } // never resumed, and not cancellable
                return LuaValue.NONE
            }
        }
        val script = globals.load(
            // language=lua
            """
            local co = coroutine.create(function() waitForever() end)
            coroutine.resume(co)
            """.trimIndent()
        )

        // A Job with no parent, so a resumer that cannot be cancelled fails this test
        // instead of keeping the test's own scope from ever completing.
        val scope = CoroutineScope(coroutineContext + Job())
        val job = scope.launch { script.callSuspend() }
        delay(50L)
        job.cancel()

        val finished = withTimeoutOrNull(2_000L) { job.join() } != null
        assertTrue(finished, "resumer did not stop after its scope was cancelled")
    }
}
