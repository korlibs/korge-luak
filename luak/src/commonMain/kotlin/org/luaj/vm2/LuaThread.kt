/*******************************************************************************
 * Copyright (c) 2007-2012 LuaJ. All rights reserved.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package org.luaj.vm2


import kotlinx.coroutines.suspendCancellableCoroutine
import org.luaj.vm2.internal.*
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.createCoroutineUnintercepted
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.jvm.*
import kotlin.native.concurrent.*

/**
 * Subclass of [LuaValue] that implements
 * a lua coroutine backed by a Kotlin coroutine.
 *
 *
 * A LuaThread is typically created in response to a scripted call to
 * `coroutine.create()`
 *
 *
 * The threads must be initialized with the globals, so that
 * the global environment may be passed along according to rules of lua.
 *
 *
 * Each lua coroutine runs as a Kotlin coroutine in the context of the code that first
 * resumes it, so suspend functions called from lua run on that dispatcher. It is not a child
 * job of that code. Lua can yield from anywhere on the suspending call path, but not across
 * calls made through the non-suspending API, such as metamethods.
 *
 *
 * A coroutine that is yielded and never resumed again needs no cleanup: once all references
 * to its [LuaThread] are dropped, the garbage collector frees it like any other object.
 *
 *
 * @see LuaValue
 *
 * @see org.luaj.vm2.lib.jse.JsePlatform
 *
 * @see org.luaj.vm2.lib.jme.JmePlatform
 *
 * @see org.luaj.vm2.lib.CoroutineLib
 */
class LuaThread : LuaValue {

    @kotlin.jvm.JvmField
    val state: State

    /** Thread-local used by DebugLib to store debugging state.
     * This is an opaque value that should not be modified by applications.  */
    @kotlin.jvm.JvmField
    var callstack: Any? = null

    @kotlin.jvm.JvmField
    val globals: Globals

    /** Error message handler for this thread, if any.   */
    @kotlin.jvm.JvmField
    var errorfunc: LuaValue? = null

    val status: String
        get() = STATUS_NAMES[state.status]

    val isMainThread: Boolean
        get() = this.state.function == null

    /** Private constructor for main thread only  */
    constructor(globals: Globals) {
        state = State(globals, this, null)
        state.status = STATUS_RUNNING
        this.globals = globals
    }

    /**
     * Create a LuaThread around a function and environment
     * @param func The function to execute
     */
    constructor(globals: Globals, func: LuaValue?) {
        LuaValue.assert_(func != null, "function cannot be null")
        state = State(globals, this, func)
        this.globals = globals
    }

    override fun type(): Int {
        return LuaValue.TTHREAD
    }

    override fun typename(): String {
        return "thread"
    }

    override fun isthread(): Boolean {
        return true
    }

    override fun optthread(defval: LuaThread?): LuaThread? {
        return this
    }

    override fun checkthread(): LuaThread? {
        return this
    }

    override fun getmetatable(): LuaValue? {
        return s_metatable
    }

    suspend fun resume(args: Varargs): Varargs {
        val s = this.state
        return when {
            s.status > LuaThread.STATUS_SUSPENDED -> LuaValue.varargsOf(
                LuaValue.BFALSE,
                LuaValue.valueOf("cannot resume " + (if (s.status == LuaThread.STATUS_DEAD) "dead" else "non-suspended") + "(${s.status}) coroutine")
            )
            else -> s.lua_resume(this, args)
        }
    }

    class State internal constructor(private val globals: Globals, lua_thread: LuaThread, val function: LuaValue?) {
        @kotlin.jvm.JvmField
        internal val lua_thread: WeakReference<*> =
            WeakReference(lua_thread)
        @kotlin.jvm.JvmField
        internal var args: Varargs = LuaValue.NONE
        @kotlin.jvm.JvmField
        internal var result: Varargs = LuaValue.NONE
        @kotlin.jvm.JvmField
        internal var error: String? = null

        /** Hook function control state used by debug lib.  */
        @kotlin.jvm.JvmField
        var hookfunc: LuaValue? = null

        @kotlin.jvm.JvmField
        var hookline: Boolean = false
        @kotlin.jvm.JvmField
        var hookcall: Boolean = false
        @kotlin.jvm.JvmField
        var hookrtrn: Boolean = false
        @kotlin.jvm.JvmField
        var hookcount: Int = 0
        @kotlin.jvm.JvmField
        var inhook: Boolean = false
        @kotlin.jvm.JvmField
        var lastline: Int = 0
        @kotlin.jvm.JvmField
        var bytecodes: Int = 0

        @kotlin.jvm.JvmField
        var status = LuaThread.STATUS_INITIAL

        /** The caller of [lua_resume], waiting for this coroutine to yield, return or fail. */
        private var resumer: Continuation<Unit>? = null

        /** This coroutine, waiting in [lua_yield] for the next [lua_resume]. */
        private var yielded: Continuation<Varargs>? = null

        private suspend fun runSuspend() {
            try {
                val a = this.args
                this.args = LuaValue.NONE
                this.result = function!!.invokeSuspend(a)
            } catch (t: Throwable) {
                this.error = t.message ?: t.toString()
            } finally {
                this.status = LuaThread.STATUS_DEAD
                handBackToResumer()
            }
        }

        private fun handBackToResumer() {
            val r = resumer ?: return
            resumer = null
            r.resume(Unit)
        }

        /**
         * Transfers control to this coroutine until it yields, returns or fails.
         *
         * The coroutine runs on the caller's stack. If it yields without suspending in between,
         * the caller continues without a dispatch. If the coroutine suspends in some other
         * suspend function first, the caller suspends too and is resumed through its own
         * dispatcher once the coroutine yields.
         *
         * Cancelling the caller stops this wait with a [kotlinx.coroutines.CancellationException].
         * The coroutine itself is left as it is; if it later yields, it can be resumed again.
         */
        suspend fun lua_resume(new_thread: LuaThread, args: Varargs): Varargs {
            val previous_thread = globals.running
            try {
                globals.running = new_thread
                previous_thread?.state?.status = STATUS_NORMAL
                val starting = this.status == STATUS_INITIAL
                this.status = STATUS_RUNNING
                suspendCancellableCoroutine<Unit> { caller ->
                    resumer = caller
                    if (starting) {
                        ++coroutine_count
                        this.args = args
                        // Not a child job of the caller: a coroutine that is never resumed again
                        // is just an unreachable continuation, which the garbage collector frees.
                        suspend { runSuspend() }
                            .createCoroutineUnintercepted(Continuation(caller.context) { it.getOrThrow() })
                            .resume(Unit)
                    } else {
                        val c = yielded!!
                        yielded = null
                        c.resume(args)
                    }
                }
                return when {
                    this.error != null -> LuaValue.varargsOf(LuaValue.BFALSE, LuaValue.valueOf(this.error!!))
                    else -> LuaValue.varargsOf(LuaValue.BTRUE, this.result)
                }
            } finally {
                this.args = LuaValue.NONE
                this.result = LuaValue.NONE
                this.error = null
                globals.running = previous_thread
                previous_thread?.state?.status = STATUS_RUNNING
            }
        }

        /** Suspends this coroutine, handing [args] to its resumer, until it is resumed again. */
        suspend fun lua_yield(args: Varargs): Varargs {
            if (resumer == null) throw LuaError("attempt to yield from outside a coroutine")
            return suspendCoroutine { self ->
                yielded = self
                this.result = args
                this.status = STATUS_SUSPENDED
                handBackToResumer()
            }
        }
    }

    companion object {

        /** Shared metatable for lua threads.  */
        var s_metatable: LuaValue?
            get() = LuaThread_metatable
            set(value) {
                LuaThread_metatable = value
            }

        /** The current number of coroutines.  Should not be set.  */
        var coroutine_count = 0

        /** No longer used: suspended coroutines are not polled. Kept for source compatibility. */
        var thread_orphan_check_interval: Long = 5000

        const val STATUS_INITIAL = 0
        const val STATUS_SUSPENDED = 1
        const val STATUS_RUNNING = 2
        const val STATUS_NORMAL = 3
        const val STATUS_DEAD = 4

        val STATUS_NAMES = arrayOf("suspended", "suspended", "running", "normal", "dead")

        const val MAX_CALLSTACK = 256
    }

}

@ThreadLocal
private var LuaThread_metatable: LuaValue? = null
