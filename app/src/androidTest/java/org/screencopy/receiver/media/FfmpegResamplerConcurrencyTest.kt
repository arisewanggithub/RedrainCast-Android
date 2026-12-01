package org.screencopy.receiver.media

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@RunWith(AndroidJUnit4::class)
// JNI safety coverage, not a proof of independent progress: a global conversion lock also passes.
class FfmpegResamplerConcurrencyTest {
    @Test fun nativeOperationsSerializeTheSameFilterHistoryWithoutTheWrapperMonitor() {
        NativeSession().use { concurrent ->
            NativeSession().use { serial ->
                val samples = ShortArray(1920) { if (it % 2 == 0) 1234 else -1234 }
                val produced = AtomicLong()
                runConcurrently(
                    { repeat(100) { produced.addAndGet(concurrent.convert(samples).size.toLong() / 2) } },
                    { repeat(100) { produced.addAndGet(concurrent.convert(samples).size.toLong() / 2) } },
                    { repeat(200) { concurrent.compensate(); assertTrue(concurrent.delay() >= 0) } }
                )
                var expected = 0L
                repeat(200) { expected += serial.convert(samples).size / 2 }
                assertEquals(expected, produced.get())
                assertEquals(serial.delay(), concurrent.delay())
                assertEquals(200 * 960L, produced.get() + concurrent.delay())
            }
        }
    }

    @Test fun nativeRetirementRacesAreExplicitAndDoNotDamageAnotherSession() {
        repeat(20) {
            NativeSession().use { retiring ->
                NativeSession().use { survivor ->
                    val samples = ShortArray(1920) { 1234 }
                    retiring.convert(samples)
                    val survived = AtomicLong()
                    runConcurrently(
                        {
                            repeat(100) {
                                allowRetirement { retiring.convert(samples) }
                            }
                        },
                        {
                            repeat(100) {
                                allowRetirement { retiring.compensate() }
                                allowRetirement { retiring.delay() }
                            }
                        },
                        { retiring.destroy() },
                        {
                            repeat(100) {
                                survived.addAndGet(survivor.convert(samples).size.toLong() / 2)
                            }
                        }
                    )
                    assertEquals(100 * 960L, survived.get() + survivor.delay())
                    assertRetired(retiring)
                    retiring.destroy()
                }
            }
        }
    }

    @Test fun retiredNativeIdsCannotAliasNewSessionsAndStillRejectBeforeValidatingInput() {
        NativeSession().use { retired ->
            retired.destroy()
            NativeSession().use { replacement ->
                assertNotEquals(retired.handle, replacement.handle)
                assertRetired(retired)
                val failure = assertThrows(IllegalStateException::class.java) {
                    retired.convert(ShortArray(0))
                }
                assertEquals("PCM resampler is closed or invalid", failure.message)
                assertTrue(replacement.convert(ShortArray(1920)).isNotEmpty())
            }
        }
    }

    private fun assertRetired(session: NativeSession) {
        assertThrows(IllegalStateException::class.java) { session.convert(ShortArray(1920)) }
        assertThrows(IllegalStateException::class.java) { session.compensate() }
        assertThrows(IllegalStateException::class.java) { session.delay() }
    }

    private fun allowRetirement(operation: () -> Any) {
        try {
            operation()
        } catch (expected: IllegalStateException) {
            assertEquals("PCM resampler is closed or invalid", expected.message)
        }
    }

    private fun runConcurrently(vararg operations: () -> Unit) {
        val executor = Executors.newFixedThreadPool(operations.size)
        val start = CountDownLatch(1)
        try {
            val futures = operations.map { operation ->
                executor.submit {
                    assertTrue("Start barrier timed out", start.await(5, TimeUnit.SECONDS))
                    operation()
                }
            }
            start.countDown()
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }

    // Bypass the synchronized Kotlin methods to exercise the JNI lifetime and context locks.
    private class NativeSession : AutoCloseable {
        private val owner = FfmpegPcmResampler(48000, 2)
        val handle = owner.javaClass.getDeclaredField("handle").apply {
            isAccessible = true
        }.getLong(owner)

        fun convert(samples: ShortArray) =
            call(convertMethod, handle, samples, 0, 960) as ShortArray
        fun compensate() { call(compensateMethod, handle, 0, 0) }
        fun delay() = call(delayMethod, handle) as Int
        fun destroy() { call(destroyMethod, handle) }
        override fun close() = owner.close()

        private fun call(method: Method, vararg arguments: Any): Any? = try {
            method.invoke(owner, *arguments)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }

        companion object {
            private fun nativeMethod(name: String, vararg types: Class<*>) =
                FfmpegPcmResampler::class.java.getDeclaredMethod(name, *types).apply {
                    isAccessible = true
                }
            private val convertMethod = nativeMethod("convertNative",
                Long::class.javaPrimitiveType!!, ShortArray::class.java,
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
            private val compensateMethod = nativeMethod("compensateNative",
                Long::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!)
            private val delayMethod = nativeMethod("delayNative", Long::class.javaPrimitiveType!!)
            private val destroyMethod = nativeMethod("destroy", Long::class.javaPrimitiveType!!)
        }
    }
}
