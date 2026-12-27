package com.sheepskip.app.engine

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class UpdateNetworkTest {
    @Test fun headerDeadlineCancelsStalledRouteAndAllowsNextSource() {
        assertEquals(10_000L,UpdateNetwork.TIMEOUT_MS)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/stalled") { exchange ->
            entered.countDown()
            release.await(5,TimeUnit.SECONDS)
            runCatching { exchange.sendResponseHeaders(200,-1) }
            exchange.close()
        }
        server.createContext("/ready") { exchange ->
            val bytes = "ready".toByteArray()
            exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val attempted = mutableListOf<String>()
            val result = UpdateChecker.firstSuccessful(listOf(
                UpdateChecker.DownloadSource("stalled","$base/stalled"),
                UpdateChecker.DownloadSource("ready","$base/ready"))) { source ->
                attempted += source.label
                try {
                    UpdateNetwork.open(source.url,timeoutMs=500).use { response ->
                        assertEquals(200,response.code)
                        assertEquals("ready",response.body!!.string())
                    }
                    UpdateChecker.Result(true,false,"ok")
                } catch (_: java.net.SocketTimeoutException) {
                    UpdateChecker.Result(false,false,"timeout")
                }
            }
            assertTrue(entered.await(1,TimeUnit.SECONDS))
            assertTrue(result.ok)
            assertEquals(listOf("stalled","ready"),attempted)
        } finally { release.countDown(); server.stop(0); executor.shutdownNow() }
    }

    @Test fun interruptCancelsHeaderWaitInsteadOfLeavingItAlive() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/wait") { exchange ->
            entered.countDown()
            release.await(5,TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val interrupted = java.util.concurrent.atomic.AtomicBoolean()
        val worker = Thread {
            try { UpdateNetwork.open("http://127.0.0.1:${server.address.port}/wait").close() }
            catch (e: Throwable) { failure.set(e) }
            finally { interrupted.set(Thread.currentThread().isInterrupted) }
        }
        try {
            worker.start()
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(3000)
            assertFalse(worker.isAlive)
            assertTrue(failure.get() is InterruptedException)
            assertTrue(interrupted.get())
        } finally { release.countDown(); worker.interrupt(); server.stop(0); worker.join(3000) }
    }

    @Test fun manifestReadsRedirectedBodyAndRejectsHttpErrorsAndOversizedPayloads() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location","/valid")
            exchange.sendResponseHeaders(302,-1); exchange.close()
        }
        server.createContext("/valid") { exchange ->
            val bytes = "{\"versionCode\":1}".toByteArray()
            exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }; exchange.close()
        }
        server.createContext("/bad") { exchange -> exchange.sendResponseHeaders(503,-1); exchange.close() }
        server.createContext("/large") { exchange ->
            exchange.sendResponseHeaders(200,262145); exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            assertEquals("{\"versionCode\":1}",UpdateNetwork.manifest("$base/redirect"))
            assertThrows(java.io.IOException::class.java) { UpdateNetwork.manifest("$base/bad") }
            assertThrows(IllegalArgumentException::class.java) { UpdateNetwork.manifest("$base/large") }
        } finally { server.stop(0) }
    }
}
