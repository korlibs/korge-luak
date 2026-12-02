package org.luaj.vm2

import kotlinx.coroutines.delay
import org.luaj.test.suspendTest
import org.luaj.vm2.compiler.LuaC
import org.luaj.vm2.io.ByteArrayLuaBinOutput
import org.luaj.vm2.io.LuaWriterBinOutput
import org.luaj.vm2.lib.*
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A suspended coroutine that is still referenced must stay resumable no matter how long it
 * waits. Coroutines used to wait for the next resume inside
 * `withTimeout(thread_orphan_check_interval)`, meant only as a periodic orphan check, but
 * `withTimeout` throws when it expires, which killed the coroutine.
 */
class CoroutineYieldTimeoutTest {
    @Test
    fun suspendedCoroutineSurvivesLongerThanOrphanCheckInterval() = suspendTest {
        val stdout = ByteArrayLuaBinOutput()
        val globals = Globals().apply {
            STDOUT = LuaWriterBinOutput(stdout)
            load(BaseLib())
            load(PackageLib())
            load(TableLib())
            load(StringLib())
            load(CoroutineLib())
            LoadState.install(this)
            LuaC.install(this)
            thread_orphan_check_interval = 100L
        }

        globals.load(
            // language=lua
            """
            co = coroutine.create(function ()
                coroutine.yield("first")
                return "second"
            end)
            print(coroutine.resume(co))
            """.trimIndent()
        ).callSuspend()

        // Stay suspended for several orphan-check intervals while `co` is still referenced.
        delay(500L)

        globals.load(
            // language=lua
            """
            print(coroutine.status(co))
            print(coroutine.resume(co))
            print(coroutine.status(co))
            """.trimIndent()
        ).callSuspend()

        assertEquals(
            """
            true	first
            suspended
            true	second
            dead
            """.trimIndent(),
            stdout.toByteArray().decodeToString().trim()
        )
    }

    @Test
    fun coroutineCanSuspendInKotlinBetweenYields() = suspendTest {
        val stdout = ByteArrayLuaBinOutput()
        val globals = Globals().apply {
            STDOUT = LuaWriterBinOutput(stdout)
            load(BaseLib())
            load(PackageLib())
            load(TableLib())
            load(StringLib())
            load(CoroutineLib())
            LoadState.install(this)
            LuaC.install(this)
        }
        globals["sleep"] = object : VarArgFunctionSuspend() {
            override suspend fun invokeSuspend(args: Varargs): Varargs {
                delay(args.checklong(1))
                return LuaValue.NONE
            }
        }

        globals.load(
            // language=lua
            """
            co = coroutine.wrap(function (a)
                sleep(20)
                local b = coroutine.yield(a + 1)
                sleep(20)
                return b * 10
            end)
            print(co(1))
            print(co(5))
            """.trimIndent()
        ).callSuspend()

        assertEquals("2\n50", stdout.toByteArray().decodeToString().trim())
    }
}
