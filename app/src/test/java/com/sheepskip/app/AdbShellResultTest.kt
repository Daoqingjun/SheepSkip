package com.sheepskip.app

import com.sheepskip.app.priv.AdbConnectionClient
import com.sheepskip.app.priv.Privilege
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AdbShellResultTest {
    @Test
    fun rootOutputPipeClosedDuringReadDoesNotEscapeTheReaderThread() {
        val reading = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val input = object : java.io.InputStream() {
            override fun read(): Int {
                reading.countDown()
                check(closed.await(2, java.util.concurrent.TimeUnit.SECONDS))
                throw java.io.InterruptedIOException("read interrupted by close() on another thread")
            }
            override fun close() { closed.countDown() }
        }
        val failure = java.util.concurrent.atomic.AtomicReference<IOException?>()
        val uncaught = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val reader = Thread { failure.set(Privilege.readRootOutput(input, StringBuilder())) }
        reader.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught.set(error) }
        reader.start()
        assertTrue(reading.await(2, java.util.concurrent.TimeUnit.SECONDS))
        input.close()
        reader.join(2_000L)
        assertFalse(reader.isAlive)
        assertNull(uncaught.get())
        assertTrue(failure.get() is java.io.InterruptedIOException)
    }

    @Test
    fun rootOutputKeepsUtf8AndReportsReadAndCloseFailures() {
        val output = StringBuilder()
        assertNull(Privilege.readRootOutput("正常输出\n".toByteArray(Charsets.UTF_8).inputStream(), output))
        assertEquals("正常输出\n", output.toString())
        val closeFailure = IOException("pipe close failed")
        val input = object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() { throw closeFailure }
        }
        assertSame(closeFailure, Privilege.readRootOutput(input, StringBuilder()))
        val source = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
            .substringAfter("private fun execRoot(")
        assertEquals(2, Regex("readRootOutput\\(").findAll(source).count())
        assertTrue(source.contains("outputFailure.get()"))
        assertTrue(source.contains("code == 0 && readError == null"))
    }

    @Test
    fun commandResultSuccessIsReadableWithoutExitCode() {
        val result = Privilege.Result(true, 0, "", Privilege.Channel.ADB)
        assertEquals("加入 ColorOS 豁免名单：执行成功",
            com.sheepskip.app.ui.pages.formatSetupCommandResult("加入 ColorOS 豁免名单", result))
        assertEquals("WSS 授权：执行成功\n权限已授予",
            com.sheepskip.app.ui.pages.formatSetupCommandResult("WSS 授权", result.copy(output = "权限已授予\n")))
    }

    @Test
    fun commandResultFailureKeepsReasonAndReturnCode() {
        val result = Privilege.Result(false, 1, "Permission denied", Privilege.Channel.SHIZUKU)
        assertEquals("WSS 授权：执行失败（返回码 1）\nPermission denied",
            com.sheepskip.app.ui.pages.formatSetupCommandResult("WSS 授权", result))
        assertEquals("WSS 授权：执行失败\n连接已断开",
            com.sheepskip.app.ui.pages.formatSetupCommandResult("WSS 授权",
                result.copy(exitCode = -1, error = "连接已断开")))
        assertEquals("WSS 授权：执行失败（返回码 1）",
            com.sheepskip.app.ui.pages.formatSetupCommandResult("WSS 授权", result.copy(output = "")))
    }

    @Test
    fun oneByteReadsPreserveUtf8AcrossFramesAndSeparateStderr() {
        val stdout = "开始\n".toByteArray(Charsets.UTF_8)
        val stderr = "警告\n".toByteArray(Charsets.UTF_8)
        val bytes = frame(1, stdout.copyOfRange(0, 1)) + frame(1, stdout.copyOfRange(1, stdout.size)) +
            frame(2, stderr.copyOfRange(0, 2)) + frame(2, stderr.copyOfRange(2, stderr.size)) +
            frame(1, "结束".toByteArray(Charsets.UTF_8)) + frame(3, byteArrayOf(3))
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(length, 1))
        }
        val result = AdbConnectionClient.decodeShell(input)
        assertFalse(result.ok)
        assertEquals(3, result.exitCode)
        assertEquals("开始\n警告\n结束", result.output)
        assertEquals("警告", result.error)
        assertEquals(Privilege.Channel.ADB, result.channel)
    }

    @Test
    fun aospOneByteZeroExitSucceedsEvenWithStderr() {
        val result = decode(frame(2, "提示".toByteArray(Charsets.UTF_8)) + frame(3, byteArrayOf(0)))
        assertTrue(result.ok)
        assertEquals(0, result.exitCode)
        assertEquals("提示", result.output)
        assertNull(result.error)
    }

    @Test
    fun nonzeroExitWithoutStderrKeepsUnsignedStatusAndDiagnostic() {
        val result = decode(frame(3, byteArrayOf(-1)))
        assertFalse(result.ok)
        assertEquals(255, result.exitCode)
        assertEquals("", result.output)
        assertEquals("ADB 命令退出码 255", result.error)
    }

    @Test
    fun truncatedHeadersAndPayloadsThrowEof() {
        listOf(header(1, 1).copyOf(4), header(1, 2) + byteArrayOf(65), header(3, 1)).forEach {
            assertThrows(EOFException::class.java) { decode(it) }
        }
    }

    @Test
    fun missingExitCannotBecomeSuccessfulResult() {
        listOf(byteArrayOf(), frame(1, "done".toByteArray())).forEach {
            assertThrows(EOFException::class.java) { decode(it) }
        }
    }

    @Test
    fun invalidKindsAndExitLengthsAreRejected() {
        listOf(header(0, 0), header(4, 0), header(255, 0), header(3, 0), header(3, 2)).forEach {
            assertEquals(IOException::class.java, assertThrows(IOException::class.java) { decode(it) }.javaClass)
        }
    }

    @Test
    fun oversizedAndUnsignedPayloadLengthsAreRejectedBeforeReadingPayload() {
        listOf(header(1, 1_048_577), header(2, -1)).forEach {
            assertEquals(IOException::class.java, assertThrows(IOException::class.java) { decode(it) }.javaClass)
        }
    }

    @Test
    fun combinedStdoutAndStderrCannotExceedOutputLimit() {
        val bytes = frame(1, ByteArray(1_048_576)) + header(2, 1)
        assertEquals(IOException::class.java, assertThrows(IOException::class.java) { decode(bytes) }.javaClass)
    }

    @Test
    fun silentDiscoveryRequiresNetworkPermissionAndForbidsSystemPickerOnApi37() {
        val source = File("src/main/java/com/sheepskip/app/priv/AdbDiscovery.kt").readText()
        val start = source.substringAfter("fun start() = onMain {").substringBefore("fun stop()")
        assertTrue(start.indexOf("!hasLocalNetworkPermission(app)") < start.indexOf("running = true"))
        assertTrue(start.contains("report(LOCAL_NETWORK_REQUIRED)"))
        assertTrue(start.contains("Build.VERSION.SDK_INT >= 37"))
        assertTrue(start.contains(".setFlags(DiscoveryRequest.FLAG_NO_PICKER)"))
        assertTrue(start.contains("manager.discoverServices(request, app.mainExecutor, listener)"))
        assertFalse(start.contains("FLAG_SHOW_PICKER"))
        val resolve = source.substringAfter("private fun resolveNext()").substringBefore("private fun finishResolve(")
        assertTrue(resolve.indexOf("hasLocalNetworkPermission(request.owner.app)") < resolve.indexOf("nsd!!.resolveService("))
        val check = source.substringAfter("fun hasLocalNetworkPermission(").substringBefore("private const val SUFFIX_PAIRING")
        assertTrue(check.contains("getPermissionInfo(LOCAL_NETWORK_PERMISSION, 0)"))
        assertTrue(check.contains("checkSelfPermission(LOCAL_NETWORK_PERMISSION)"))
        assertTrue(check.contains("PackageManager.NameNotFoundException"))
    }

    @Test
    fun permissionRequestsOnlyResumeExplicitActionsAndPageNeverStartsDiscovery() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        val tab = source.substringAfter("private fun AdbTab(").substringBefore("private fun ManualTab(")
        assertFalse(tab.contains("Lifecycle.Event.ON_RESUME"))
        assertFalse(tab.contains("Lifecycle.Event.ON_PAUSE"))
        assertTrue(tab.contains("Lifecycle.Event.ON_START"))
        val lifecycle = tab.substringAfter("DisposableEffect(lifecycleOwner)").substringBefore("DisposableEffect(Unit)")
        assertFalse(lifecycle.contains("permissions.launch("))
        assertFalse(tab.contains("AdbDiscovery(context"))
        assertFalse(tab.contains("discovery.start("))
        val launch = tab.substringAfter("fun withAdbPermissions(").substringBefore("fun beginPairing()")
        assertTrue(launch.contains("pendingAction = action"))
        assertTrue(launch.contains("permissions.launch("))
        val callback = tab.substringAfter("ActivityResultContracts.RequestMultiplePermissions()").substringBefore("fun withAdbPermissions(")
        assertTrue(callback.contains("pendingAction = null"))
        assertTrue(callback.contains("if (adbPermissions(context, pendingPairing).isEmpty()) action()"))
        assertFalse(callback.contains("permissions.launch("))
        assertEquals(2, Regex("withAdbPermissions(?:\\(| \\{)").findAll(tab).count() - 1)
        val permissions = source.substringAfter("private fun adbPermissions(")
        assertTrue(permissions.contains("if (pairing &&"))
        assertTrue(permissions.contains("AdbDiscovery.hasLocalNetworkPermission(context)"))
    }

    @Test
    fun serviceAndNotificationPairingCannotBypassTheNetworkPermissionGate() {
        val source = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val start = source.substringAfter("fun startAdb(").substringBefore("fun refreshAdbState(")
        assertTrue(start.indexOf("!AdbDiscovery.hasLocalNetworkPermission(app)") < start.indexOf("adbStarting = true"))
        assertTrue(start.indexOf("!AdbDiscovery.hasLocalNetworkPermission(app)") < start.indexOf("if (port != null)"))
        val pair = File("src/main/java/com/sheepskip/app/priv/AdbPairService.kt").readText()
        val submit = pair.substringAfter("private fun doPair(").substringBefore("private fun release()")
        assertTrue(submit.indexOf("!AdbDiscovery.hasLocalNetworkPermission(this)") < submit.indexOf("pairingInFlight.compareAndSet"))
        assertTrue(submit.contains("finish(keepResult = true)"))
        assertTrue(submit.indexOf("discovery?.stop()") < submit.indexOf("PrivilegeService.startAdb(this)"))
        assertTrue(pair.substringAfter("fun start(ctx: Context)").substringBefore("fun stop(ctx:")
            .contains("!AdbDiscovery.hasLocalNetworkPermission(ctx)"))
    }

    private fun decode(bytes: ByteArray) = AdbConnectionClient.decodeShell(ByteArrayInputStream(bytes))
    private fun frame(kind: Int, payload: ByteArray) = header(kind, payload.size) + payload
    private fun header(kind: Int, length: Int) = ByteBuffer.allocate(5)
        .order(ByteOrder.LITTLE_ENDIAN).put(kind.toByte()).putInt(length).array()
}
