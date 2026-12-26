package com.github.kr328.clash.update

import com.github.kr328.clash.service.util.awaitResponse
import com.github.kr328.clash.service.util.useCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.Timeout
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ApkDownloaderSecurityTest {
    @Test
    fun `versionCode validator rejects invalid, downgrade, and metadata mismatch`() {
        assertNotNull(ApkDownloader.validateDownloadedApkVersionCode(0L, 211023L, 211024L))
        assertNotNull(ApkDownloader.validateDownloadedApkVersionCode(-1L, 211023L, 211024L))
        assertNotNull(ApkDownloader.validateDownloadedApkVersionCode(211022L, 211023L, 211022L))
        assertNotNull(ApkDownloader.validateDownloadedApkVersionCode(211024L, 211023L, 211025L))

        // Same versionCode rebuild and newer matching versionCode are allowed.
        assertNull(ApkDownloader.validateDownloadedApkVersionCode(211023L, 211023L, 211023L))
        assertNull(ApkDownloader.validateDownloadedApkVersionCode(211024L, 211023L, 211024L))
        assertNull(ApkDownloader.validateDownloadedApkVersionCode(211024L, -1L, null))
    }

    @Test
    fun `certificate validator fails closed when installed or archive certs are empty`() {
        val certA = listOf<Byte>(1, 2, 3)
        val certB = listOf<Byte>(4, 5, 6)

        assertNotNull(ApkDownloader.validateDownloadedApkCertificates(emptySet(), setOf(certA)))
        assertNotNull(ApkDownloader.validateDownloadedApkCertificates(setOf(certA), emptySet()))
        assertNotNull(ApkDownloader.validateDownloadedApkCertificates(emptySet(), emptySet()))
        assertNotNull(ApkDownloader.validateDownloadedApkCertificates(setOf(certA), setOf(certB)))
        assertNull(ApkDownloader.validateDownloadedApkCertificates(setOf(certA, certB), setOf(certB)))
    }

    @Test
    fun `sha256 helper computes digest and rejects mismatch or malformed hash`() {
        val tmp = File.createTempFile("apk-sha-test-", ".bin")
        try {
            tmp.writeBytes("clash-update".toByteArray(Charsets.UTF_8))
            val actual = ApkDownloader.computeSha256Hex(tmp)
            assertEquals(64, actual.length)

            assertNull(ApkDownloader.validateApkSha256(actual, null))
            assertNull(ApkDownloader.validateApkSha256(actual, "   "))
            assertNull(ApkDownloader.validateApkSha256(actual, actual.uppercase()))
            assertNotNull(ApkDownloader.validateApkSha256(actual, "not-a-hex-digest"))
            assertNotNull(ApkDownloader.validateApkSha256(actual, "0".repeat(64)))
        } finally {
            tmp.delete()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `awaitResponse cancels underlying okhttp call when coroutine is cancelled`() = runBlocking {
        val enqueued = CompletableDeferred<Unit>()
        val canceled = AtomicBoolean(false)
        val req = Request.Builder().url("https://example.com/update.apk").build()

        val fakeCall = object : Call {
            override fun request(): Request = req
            override fun execute(): Response = error("execute() must not be called")
            override fun enqueue(responseCallback: Callback) {
                enqueued.complete(Unit)
            }
            override fun cancel() {
                canceled.set(true)
            }
            override fun isExecuted(): Boolean = false
            override fun isCanceled(): Boolean = canceled.get()
            override fun timeout(): Timeout = Timeout.NONE
            override fun clone(): Call = this
        }

        val deferred = async {
            fakeCall.awaitResponse()
        }
        enqueued.await()
        deferred.cancel()
        try {
            deferred.await()
            throw AssertionError("expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertTrue(canceled.get())
    }

    @Test
    fun `awaitResponse returns response on success and propagates IOException`() = runBlocking {
        val req = Request.Builder().url("https://example.com/meta.json").build()
        val okCall = object : Call {
            override fun request(): Request = req
            override fun execute(): Response = error("execute() must not be called")
            override fun enqueue(responseCallback: Callback) {
                val res = Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
                responseCallback.onResponse(this, res)
            }
            override fun cancel() = Unit
            override fun isExecuted(): Boolean = false
            override fun isCanceled(): Boolean = false
            override fun timeout(): Timeout = Timeout.NONE
            override fun clone(): Call = this
        }
        okCall.awaitResponse().use { res ->
            assertEquals(200, res.code)
        }

        val failCall = object : Call {
            override fun request(): Request = req
            override fun execute(): Response = error("execute() must not be called")
            override fun enqueue(responseCallback: Callback) {
                responseCallback.onFailure(this, IOException("boom"))
            }
            override fun cancel() = Unit
            override fun isExecuted(): Boolean = false
            override fun isCanceled(): Boolean = false
            override fun timeout(): Timeout = Timeout.NONE
            override fun clone(): Call = this
        }
        val err = try {
            failCall.awaitResponse()
            null
        } catch (e: IOException) {
            e
        }
        assertNotNull(err)
        assertEquals("boom", err?.message)
    }

    @Test
    fun `useCancellable cancels call and throws CancellationException when cancelled mid-body read`() = runBlocking {
        val enteredRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val canceled = AtomicBoolean(false)
        val req = Request.Builder().url("https://example.com/update.apk").build()

        val blockingStream = object : InputStream() {
            override fun read(): Int {
                enteredRead.countDown()
                releaseRead.await(5, TimeUnit.SECONDS)
                throw IOException("Canceled")
            }
        }
        val body = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = blockingStream.source().buffer()
        }

        val fakeCall = object : Call {
            override fun request(): Request = req
            override fun execute(): Response = error("execute() must not be called")
            override fun enqueue(responseCallback: Callback) {
                val res = Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
                responseCallback.onResponse(this, res)
            }
            override fun cancel() {
                canceled.set(true)
                releaseRead.countDown()
            }
            override fun isExecuted(): Boolean = false
            override fun isCanceled(): Boolean = canceled.get()
            override fun timeout(): Timeout = Timeout.NONE
            override fun clone(): Call = this
        }

        val deferred = async(Dispatchers.IO) {
            fakeCall.useCancellable { response ->
                response.body!!.byteStream().read()
            }
        }
        assertTrue("expected body read to start", enteredRead.await(2, TimeUnit.SECONDS))
        deferred.cancel()
        val thrown = withTimeout(2_000L) {
            try {
                deferred.await()
                null
            } catch (t: Throwable) {
                t
            }
        }
        assertTrue("expected call.cancel() to be invoked", canceled.get())
        assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
    }
}
