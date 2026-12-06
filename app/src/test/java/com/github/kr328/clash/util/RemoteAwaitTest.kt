package com.github.kr328.clash.util

import com.github.kr328.clash.remote.Resource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAwaitTest {
    @Test
    fun unboundResourceWaitsPastTimeoutUntilBoundAndPopulated() = runBlocking {
        val resource = Resource<String>()
        val bound = MutableStateFlow(false)

        val feeder = launch {
            delay(150L)
            bound.value = true
            delay(20L)
            resource.set("ok-after-bind")
        }

        val result = awaitBoundResource(
            resource = resource,
            bound = bound,
            timeoutMs = 60L,
            onTimeout = { IllegalStateException("unexpected timeout") },
        )

        feeder.join()
        assertEquals("ok-after-bind", result)
    }

    @Test
    fun unbindBeforeTimeoutCancelsTimeoutUntilRebound() = runBlocking {
        val resource = Resource<String>()
        val bound = MutableStateFlow(true)

        val feeder = launch {
            delay(25L)
            bound.value = false
            delay(120L)
            bound.value = true
            delay(15L)
            resource.set("ok-after-rebind")
        }

        val result = awaitBoundResource(
            resource = resource,
            bound = bound,
            timeoutMs = 60L,
            onTimeout = { IllegalStateException("unexpected timeout") },
        )

        feeder.join()
        assertEquals("ok-after-rebind", result)
    }

    @Test
    fun continuouslyBoundMissingResourceThrowsOnTimeout() = runBlocking {
        val resource = Resource<String>()
        val bound = MutableStateFlow(true)
        var timedOut = false

        val thrown = try {
            awaitBoundResource(
                resource = resource,
                bound = bound,
                timeoutMs = 50L,
                onTimeout = { IllegalStateException("expected bind timeout") },
            )
            null
        } catch (e: IllegalStateException) {
            timedOut = true
            e
        }

        assertTrue(timedOut)
        assertEquals("expected bind timeout", thrown?.message)
    }

    @Test
    fun callerCancellationWhileUnboundPropagatesCancellation() = runBlocking {
        val resource = Resource<String>()
        val bound = MutableStateFlow(false)
        var cancelled = false

        val job = launch {
            try {
                awaitBoundResource(
                    resource = resource,
                    bound = bound,
                    timeoutMs = 50L,
                    onTimeout = { IllegalStateException("unexpected timeout") },
                )
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }

        delay(30L)
        job.cancel()
        job.join()

        assertTrue(cancelled)
    }
}
