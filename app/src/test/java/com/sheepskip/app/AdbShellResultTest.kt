package com.sheepskip.app

import com.sheepskip.app.priv.adbLossReason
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
    @Test fun localLossSeparatesDeadBinderFromRegistryChange() {
        val reason = ::adbLossReason
        assertEquals("user_stop", reason(false, null, true))
        assertEquals("binder_dead", reason(false, null, false))
        assertEquals("registry_empty", reason(true, null, false))
        assertEquals("binder_replaced", reason(true, false, false))
        assertEquals("identity_changed", reason(true, true, false))
        assertEquals("owner_missing", reason(null, false, false))
    }

    @Test fun localRecoverySkipsHealthyConnectionsAndIgnoresWirelessCooldown() {
        val code = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val base = File("src/main/java/com/sheepskip/app")
        assertTrue(File(base, "A11yRestore.kt").readText().contains("PrivilegeService.onAdbOpportunity(context, token)"))
        assertTrue(File(base, "priv/AutomationRuntime.kt").readText().contains("reason.startsWith(\"framework:\")"))
        val local = code.substringAfter("internal fun recoverAdb(").substringBefore("private fun recoverWireless(")
        assertTrue(local.indexOf("if (adbAvailable()) return@post") in 0 until local.indexOf("BinderPrivilege.connectReadyServer()"))
        assertFalse(local.contains("adbRecoveryAllowedAt"))
        val wireless = code.substringAfter("private fun recoverWireless(").substringBefore("private val adbMain")
        assertTrue(wireless.contains("running || liveRecoveryServer() != null"))
        assertTrue(wireless.contains("adbRecoveryAllowedAt"))
        val loss = code.substringAfter("fun refreshAdbState()").substringBefore("internal fun cancelPendingAdb()")
        assertTrue(loss.contains("!stoppedByUser && !adbStopping && !adbStarting && !AutomationRuntime.isSelected(context)"))
        assertTrue(loss.contains("onAdbOpportunity(context, \"local_disconnected\")"))
    }

    @Test fun automaticShizukuFailureRetriesTwiceUnlessStopped() {
        val policy = com.sheepskip.app.priv.AutomationRecoveryPolicy()
        val failure = com.sheepskip.app.priv.AutomationRecoveryPolicy.ChannelStartFailure(IllegalStateException())
        assertTrue(policy.nextDelay(failure, false) == null)
        assertEquals(2000L, policy.nextDelay(failure, true))
        assertEquals(6000L, policy.nextDelay(failure, true))
        assertTrue(policy.nextDelay(failure, true) == null)
    }

    @Test fun localRecoveryStopsAfterThreeFailuresAndRearmsForNewChannel() {
        val budget = com.sheepskip.app.priv.LocalRecoveryBudget()
        assertEquals(3000L, budget.failed())
        assertEquals(6000L, budget.failed())
        assertFalse(budget.exhausted)
        assertTrue(budget.failed() == null && budget.exhausted)
        assertTrue(budget.failed() == null && budget.failures == 3)
        budget.reset()
        assertFalse(budget.exhausted)
        assertEquals(3000L, budget.failed())
    }

    @Test fun unlockChecksLocalBeforeWirelessAndRechecksStop() {
        val code = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val gate = code.substringAfter("private fun unlocked(").substringBefore("internal fun recoverAdb(")
        assertTrue(gate.contains("isInteractive == true") && gate.contains("isKeyguardLocked == false"))
        val path = code.substringAfter("internal fun recoverAdb(").substringBefore("private fun recoverWireless(")
        val check = path.indexOf("BinderPrivilege.connectReadyServer()")
        assertTrue(check > 0 && check < path.indexOf("recoverWireless("))
        val after = path.substringAfter("adbMain.post ready@{").substringBefore("reconcileLocalShell(context)")
        listOf("!isCurrent(ticket)", "!stillNeeded()", "!unlocked(context)", "!hasAdbRecoveryIntent(context)")
            .forEach { assertTrue(after.contains(it)) }
        assertFalse(path.contains("stopAdb("))
    }

    @Test fun networkRecoveryReconnectsTransportWithoutSpawnOrReplace() {
        val code = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val opportunity = code.substringAfter("internal fun onAdbOpportunity(").substringBefore("private fun observeWifi(")
        assertTrue(opportunity.contains("if (!hasAdbRecoveryIntent(app) || stoppedByUser) return"))
        assertFalse(opportunity.contains("if (!hasAdbRecoveryIntent(app) || adbAvailable()"))
        val recover = code.substringAfter("internal fun recoverAdb(").substringBefore("private val adbMain")
        assertTrue(recover.contains("if (adbStarting || AdbPairService.running || !stillNeeded() ||"))
        assertTrue(recover.contains("!hasAdbRecoveryIntent(context) || stoppedByUser || !AdbKey.hasStoredIdentity(context)"))
        val start = code.substringAfter("private fun startAdb(").substringBefore("private fun stopLocalAdbServer(")
        assertTrue(start.contains("val keepServer = if (adbAvailable() && recovery != null) localAdbServer() else null"))
        assertTrue(start.contains("keepOwner = keepServer?.lifecycleBinder"))
        assertTrue(start.contains("check(keepOwner == null)"))
        assertTrue(start.contains("if (keepOwner != null && existing.lifecycleBinder !== keepOwner)"))
    }

    @Test fun tabDisconnectPersistsUserStopAndDoesNotRelabelPendingStart() {
        var fullStops = 0
        var adbStops = 0
        com.sheepskip.app.priv.stopSelectedPrivilege(true, "ADB", false, { fullStops++ }, { adbStops++ })
        assertEquals(1, fullStops)
        assertEquals(0, adbStops)
        com.sheepskip.app.priv.stopSelectedPrivilege(false, null, false, { fullStops++ }, { adbStops++ })
        assertEquals(1, fullStops)
        assertEquals(0, adbStops)
        com.sheepskip.app.priv.stopSelectedPrivilege(false, null, true, { fullStops++ }, { adbStops++ })
        assertEquals(1, adbStops)
        assertEquals(1, fullStops)
        val code = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val stop = code.substringAfter("fun stopAdb()").substringBefore("val stoppableSource")
        val lock = stop.indexOf("synchronized(intentLock)")
        assertTrue(lock >= 0 && lock < stop.indexOf("stopLocalAdbServer(owner)"))
        assertTrue(stop.substring(lock, stop.indexOf("stopLocalAdbServer(owner)")).contains("stopped = true"))
        assertTrue(stop.contains("putBoolean(\"service_stopped\", true)"))
        assertTrue(stop.contains("putBoolean(\"last_start_adb\", false)"))
        assertTrue(stop.contains("AutomationRuntime.stop(\"特权通道已停止\")"))
        val reconcile = code.substringAfter("internal fun reconcileLocalShell(").substringBefore("val ticket = setupTicket")
        assertTrue(reconcile.contains("if (stoppedByUser) return"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        val button = page.substringAfter("if (PrivilegeService.running && PrivilegeService.source == \"ADB\") {")
            .substringBefore("withAdbPermissions")
        assertTrue(button.contains("stop = { PrivilegeService.stop(\"ADB\") }"))
        assertTrue(button.contains("不会自动恢复连接"))
        val touch = File("src/main/java/com/sheepskip/app/priv/PrivilegedTouch.kt").readText()
            .substringAfter("fun prepare(").substringBefore("private suspend fun inject")
        assertTrue(touch.contains("!PrivilegeService.isCurrent(privilegeTicket) || PrivilegeService.stoppedByUser"))
    }

    @Test fun hotspotDiscoveryIsNetworkScopedAndStopsWithSession() {
        val endpoint = com.sheepskip.app.priv.LocalAdbEndpoint
        for (name in listOf("wlan2", "ap0", "swlan0", "softap0")) assertTrue(endpoint.isWifiInterface(name))
        for (name in listOf("lo", "rmnet_data0", "tun0", "eth0")) assertFalse(endpoint.isWifiInterface(name))
        val source = File("src/main/java/com/sheepskip/app/priv/AdbDiscovery.kt").readText()
        assertTrue(source.contains("hotspot && Build.VERSION.SDK_INT >= 35"))
        assertTrue(source.contains("NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK"))
        assertTrue(source.contains("setNetwork(scope)"))
        assertTrue(source.contains("generation != session || hotspotNetwork != network"))
        assertTrue(source.contains("unregisterNetworkCallback(callback)"))
        assertTrue(source.contains("NetworkInterface.getByInetAddress(address) != null"))
        assertFalse(source.contains("bindProcessToNetwork"))
    }

    @Test fun hotspotReadsOnlyValidPublishedTlsPorts() {
        val endpoint = com.sheepskip.app.priv.LocalAdbEndpoint
        assertEquals(41687, endpoint.tlsPort("41687\n"))
        for (invalid in listOf(null, "", "0", "-1", "65536", "port=41687", "1234 5678"))
            assertNull(endpoint.tlsPort(invalid))
    }

    @Test fun hotspotDnsRequiresMatchingLiveLocalAdbRecords() {
        val endpoint = com.sheepskip.app.priv.LocalAdbEndpoint
        fun reply(type: String = "_adb-tls-connect", id: String = "one", ttl: Int = 60): ByteArray {
            fun label(s: String) = byteArrayOf(s.length.toByte()) + s.toByteArray()
            val header = byteArrayOf(0,0,132.toByte(),0,0,0,0,1,0,0,0,1)
            val name = label(type) + label("_tcp") + label("local") + byteArrayOf(0)
            val pointer = byteArrayOf(192.toByte(), 12)
            val ptr = name + byteArrayOf(0,12,0,1,0,0,0,60,0,6) + label("one") + pointer
            val srv = label(id) + pointer + byteArrayOf(0,33,0,1,0,0,0,ttl.toByte(),0,8,0,0,0,0,0x12,0x34) + pointer
            return header + ptr + srv
        }
        val valid = reply()
        assertEquals(0x1234, endpoint.connectPort(valid))
        assertNull(endpoint.connectPort(reply(type = "_adb-tls-pairing")))
        assertNull(endpoint.connectPort(reply(id = "two")))
        assertNull(endpoint.connectPort(reply(ttl = 0)))
        for (length in valid.indices) assertNull(endpoint.connectPort(valid.copyOf(length)))
        assertNull(endpoint.connectPort(valid.apply { this[12] = 192.toByte(); this[13] = 12 }))
    }

    @Test fun shellReuseRequiresBothOwnershipAndVerifiedCommand() {
        val owner = Any()
        fun accepts(live: Any? = owner, uid: Int = 2000, pid: Int? = 10516, alive: Boolean = true,
            current: Boolean = true, authorized: Boolean = true, executed: Int? = 2000) =
            com.sheepskip.app.priv.canReuseShell(owner, live, uid, 10516, pid, alive, current, authorized, executed)
        assertTrue(accepts())
        assertFalse(accepts(live = Any()))
        assertFalse(accepts(live = null))
        assertFalse(accepts(uid = 0, executed = 0))
        assertFalse(accepts(pid = 10517))
        assertFalse(accepts(alive = false))
        assertFalse(accepts(current = false))
        assertFalse(accepts(authorized = false))
        assertFalse(accepts(executed = null))
        assertFalse(accepts(executed = 0))
    }

    @Test fun channelAttemptKeepsThePreviousRouteUntilSuccess() {
        val code = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val begin = code.substringAfter("internal fun beginStart(").substringBefore("internal fun rootServerChanged")
        assertTrue(begin.contains("ShizukuHandoff(ticket, it.uid, it.external, it.owner)"))
        val root = code.substringAfter("private fun startRootWithTicket").substringBefore("fun startShizuku(")
        assertFalse(root.contains("running = false"))
        assertFalse(root.contains("source = null"))
        assertTrue(root.contains("publishRoot(ticket, server, selected = true)"))
    }

    @Test fun wssSuccessRequiresAppReadbackRegardlessOfCommandExit() {
        val setup = com.sheepskip.app.priv.BrandSetup
        val ok = Privilege.Result(true, 0, "", Privilege.Channel.ADB)
        val denied = ok.copy(ok = false, exitCode = 255, error = "android.permission.GRANT_RUNTIME_PERMISSIONS")
        assertFalse(setup.verifiedWssResult(ok, false, false).ok)
        assertTrue(setup.verifiedWssResult(ok, false, true).ok)
        assertTrue(setup.verifiedWssResult(ok, true, true).output.contains("无需重复"))
        assertFalse(setup.verifiedWssResult(ok, true, false).ok)
        assertEquals(denied, setup.verifiedWssResult(denied, false, false))
        val verified = setup.verifiedWssResult(denied, false, true)
        assertTrue(verified.ok)
        assertFalse(setup.needsXiaomiWssHelp(setup.WSS_COMMAND, verified, "Xiaomi", "Redmi"))
    }

    @Test
    fun xiaomiWssHelpOnlyForShellGrantDenial() {
        val setup = com.sheepskip.app.priv.BrandSetup
        val denial = "java.lang.SecurityException: Neither user 2000 nor current process has android.permission.GRANT_RUNTIME_PERMISSIONS"
        val failure = Privilege.Result(false, 255, denial, Privilege.Channel.ADB)
        fun matches(result: Privilege.Result = failure, brand: String = "Xiaomi", command: String = setup.WSS_COMMAND) =
            setup.needsXiaomiWssHelp(command, result, "unknown", brand)
        for (brand in listOf("Xiaomi", "REDMI", "POCO")) assertTrue(matches(brand = brand))
        assertTrue(setup.needsXiaomiWssHelp(setup.WSS_COMMAND, failure.copy(output = "", error = denial,
            channel = Privilege.Channel.SHIZUKU), "xiaomi", "unknown"))
        assertFalse(matches(brand = "OPPO"))
        assertFalse(matches(command = "other"))
        assertFalse(matches(failure.copy(ok = true)))
        assertFalse(matches(failure.copy(channel = Privilege.Channel.ROOT)))
        assertFalse(matches(failure.copy(output = "SecurityException: another permission")))
    }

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
        assertTrue(callback.contains("if (pendingPairing || pendingHotspot)"))
        assertTrue(callback.contains("adbPermissions(context, pairing = pendingPairing, hotspot = pendingHotspot).isEmpty()"))
        assertTrue(callback.contains("else AdbDiscovery.hasLocalNetworkPermission(context)"))
        assertTrue(callback.contains("if (requiredGranted) action()"))
        assertFalse(callback.contains("permissions.launch("))
        assertEquals(4, Regex("withAdbPermissions(?:\\(| \\{)").findAll(tab).count() - 1)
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
        assertTrue(pair.substringAfter("fun start(ctx: Context,").substringBefore("fun stop(ctx:")
            .contains("!AdbDiscovery.hasLocalNetworkPermission(ctx)"))
    }

    @Test
    fun pairingNotificationKeepsInputWhenDiscoveryHasNoTarget() {
        val source = File("src/main/java/com/sheepskip/app/priv/AdbPairService.kt").readText()
        val notification = source.substringAfter("private fun buildNotification()")
        assertFalse(notification.contains("if (target != null && !pairing)"))
        assertTrue(notification.contains("if (!pairing && !useSavedPairing && (!hotspotRunning || hotspot != null))"))
        assertTrue(notification.contains("手动配对"))
        assertTrue(notification.contains("配对端口 配对码"))
    }

    @Test
    fun manualPairingUsesOnlyLoopbackAndCanStartWithoutDiscovery() {
        val source = File("src/main/java/com/sheepskip/app/priv/AdbPairService.kt").readText()
        val submit = source.substringAfter("private fun doPair(").substringBefore("private fun release()")
        assertTrue(submit.contains("AdbPairInput.parse("))
        assertTrue(submit.contains("\"127.0.0.1\""))
        assertFalse(submit.contains("val t = target\n"))
        val action = source.substringAfter("ACTION_SUBMIT ->").substringBefore("else -> if (!active)")
        assertTrue(action.contains("if (!active && intent.getBooleanExtra(EXTRA_MANUAL_PAIRING, false)) startSession()"))
        assertTrue(action.contains("stopSelf()"))
        assertTrue(source.substringAfter("fun submit(ctx:").substringBefore("private val main")
            .contains(".putExtra(EXTRA_MANUAL_PAIRING, true)"))
    }

    @Test
    fun wirelessNetworkTrustIsGuidedThroughSystemSettingsNotAppPreferences() {
        val settings = File("src/main/java/com/sheepskip/app/priv/WirelessDebuggingSettings.kt").readText()
        assertTrue(settings.contains("fun needsNetworkConfirmation("))
        assertTrue(settings.contains("\"adb_wifi_enabled\""))
        assertTrue(settings.contains("Settings.Global.putInt(context.contentResolver, \"adb_wifi_enabled\", 1)"))
        val writesOff = settings.substringAfter("fun restoreOff(").substringBefore("fun requestNetworkConfirmation(")
        assertTrue(writesOff.contains("putInt(context.contentResolver, \"adb_wifi_enabled\", 0)"))
        assertTrue(writesOff.contains("enabled(context) == false"))
        assertFalse(settings.contains("allowWirelessDebugging("))
        assertFalse(settings.contains("adb_allowed_connection_time"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.contains("fun AdbNetworkTrustDialog("))
        assertTrue(page.contains("系统的网络信任弹窗"))
        assertTrue(page.contains("WirelessDebuggingSettings.needsNetworkConfirmation(context)"))
        assertTrue(page.contains("showManualPair"))
        assertTrue(page.contains("配对端口"))
        assertFalse(page.contains("putBoolean(\"trusted"))
    }

    @Test
    fun manualPairingKeepsAndroid11MinimumAtPageAndServiceEntryPoints() {
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.contains("if (showManualPair && android.os.Build.VERSION.SDK_INT >= 30)"))
        val service = File("src/main/java/com/sheepskip/app/priv/AdbPairService.kt").readText()
        val start = service.substringAfter("fun start(ctx:").substringBefore("fun stop(ctx:")
        val submit = service.substringAfter("fun submit(ctx:").substringBefore("private val main")
        listOf(start, submit).forEach {
            assertTrue(it.indexOf("Build.VERSION.SDK_INT < 30") < it.indexOf("startForegroundService("))
            assertTrue(it.contains("Build.VERSION.SDK_INT < 30 || !AdbDiscovery.hasLocalNetworkPermission(ctx)"))
        }
        val request = page.substringAfter("WirelessDebuggingSettings.NetworkRequest.REQUESTED ->")
            .substringBefore("WirelessDebuggingSettings.NetworkRequest.OPEN_SETTINGS ->")
        assertTrue(request.contains("networkNextStep = true"))
        assertFalse(request.contains("showPair = true"))
        assertFalse(request.contains("resumePairAfterNetwork = true"))
    }

    @Test
    fun manualInputWorksWithoutDiscoveryPreservesLeadingZeroAndOverridesStalePort() {
        val parse = com.sheepskip.app.priv.AdbPairInput
        assertEquals(com.sheepskip.app.priv.AdbPairInput.Request(37123, "012345", true),
            parse.parse(" 37123 012345 "))
        assertEquals(37123, parse.parse("37123\t012345", 44444)?.port)
        assertEquals(com.sheepskip.app.priv.AdbPairInput.Request(44444, "012345", false),
            parse.parse("012345", 44444))
        assertNull(parse.parse("012345"))
        assertNull(parse.parse("012345", 0))
    }

    @Test
    fun manualInputRejectsInvalidPortCodesAddressesAndExtraFields() {
        val parse = com.sheepskip.app.priv.AdbPairInput
        listOf("", "0 012345", "65536 012345", "-1 012345", "+12 012345",
            "123456789 012345", "37a23 012345", "37123 12345", "37123 1234567",
            "37123 １２３４５６", "192.168.1.2:37123 012345", "37123 012345 extra")
            .forEach { assertNull(it, parse.parse(it, 44444)) }
        assertEquals(1, parse.parse("1 000001")?.port)
        assertEquals(65535, parse.parse("65535 999999")?.port)
    }

    @Test
    fun networkConfirmationRetriesAfterCancellationButSkipsAlreadyEnabledNetwork() {
        val settings = com.sheepskip.app.priv.WirelessDebuggingSettings
        var writes = 0
        val enable = { writes++; true }
        repeat(2) {
            // 系统未信任/取消后仍是关闭；每次用户主动点击都能重新请求。
            assertEquals(com.sheepskip.app.priv.WirelessDebuggingSettings.NetworkRequest.REQUESTED,
                settings.requestNetworkConfirmation(false, true, enable))
        }
        assertEquals(2, writes)
        repeat(2) {
            assertEquals(com.sheepskip.app.priv.WirelessDebuggingSettings.NetworkRequest.READY,
                settings.requestNetworkConfirmation(true, true, enable))
        }
        assertEquals(2, writes)
    }

    @Test
    fun networkConfirmationFallsBackToSettingsWithoutPermissionOrWhenWriteFails() {
        val settings = com.sheepskip.app.priv.WirelessDebuggingSettings
        val fallback = com.sheepskip.app.priv.WirelessDebuggingSettings.NetworkRequest.OPEN_SETTINGS
        assertEquals(fallback, settings.requestNetworkConfirmation(false, false) {
            fail("没有 WSS 不得写系统开关"); true
        })
        assertEquals(fallback, settings.requestNetworkConfirmation(false, true) { false })
        assertEquals(fallback, settings.requestNetworkConfirmation(false, true) { throw SecurityException() })
        assertEquals(com.sheepskip.app.priv.WirelessDebuggingSettings.NetworkRequest.READY,
            settings.requestNetworkConfirmation(true, false) { fail("已开启不得重写"); true })
    }

    @Test
    fun hiddenHotspotSkipsEntryPermissionsAndBothStartupPaths() {
        assertFalse(com.sheepskip.app.priv.WirelessDebuggingSettings.HOTSPOT_ENABLED)
        val app = File("src/main/java/com/sheepskip/app")
        val page = app.resolve("ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.substringAfter("fun offerHotspot(").substringBefore("var offlineHotspot")
            .contains("WirelessDebuggingSettings.HOTSPOT_ENABLED &&"))
        assertTrue(page.substringAfter("private fun adbPermissions(").substringBefore("NEARBY_WIFI_DEVICES")
            .contains("WirelessDebuggingSettings.HOTSPOT_ENABLED &&"))
        assertFalse(page.contains("「启动热点」"))
        val startup = app.resolve("priv/PrivilegeService.kt").readText().substringAfter("fun needsStartupHotspot(")
        assertTrue(startup.substringBefore("fun skip(").contains("if (!WirelessDebuggingSettings.HOTSPOT_ENABLED) return false"))
        val pairing = app.resolve("priv/AdbPairService.kt").readText().substringAfter("ACTION_START ->")
        assertTrue(pairing.substringBefore("startSession(hotspotMode)").contains("hotspotMode && !WirelessDebuggingSettings.HOTSPOT_ENABLED"))
    }

    @Test
    fun explicitHotspotEntryRequiresAndroid13AndKnownOfflineState() {
        val settings = com.sheepskip.app.priv.WirelessDebuggingSettings
        for (sdk in listOf(30, 32, 33, 37)) {
            for (wifi in listOf(null, false, true)) {
                assertEquals(sdk >= 33 && wifi == false, settings.offerHotspotEntry(sdk, wifi))
            }
        }
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.contains("offlineHotspot -> \"启动热点\""))
        assertTrue(page.contains("offlineHotspot -> beginHotspot()"))
        assertTrue(page.contains("withAdbPermissions(pairing = true, hotspot = true)"))
        assertTrue(page.contains("AdbPairService.start(context, hotspot = true)"))
        assertTrue(page.contains("hotspotRunning -> AdbPairService.stop(context)"))
    }

    @Test
    fun explicitHotspotKeepsTheReservationThroughPairingAndReleasesItOnSessionEnd() {
        val service = File("src/main/java/com/sheepskip/app/priv/AdbPairService.kt").readText()
        val hotspot = service.substringAfter("private fun startHotspot()").substringBefore("private fun startSearchSession()")
        assertTrue(hotspot.indexOf("hotspot = reservation") in 0 until hotspot.indexOf("requestNetworkConfirmation("))
        assertTrue(hotspot.contains("if (!active || session != attempt) {\n                    closeHotspot(reservation)"))
        assertTrue(hotspot.contains("main.postDelayed(hotspotTimeout, HOTSPOT_TIMEOUT_MS)"))
        assertTrue(hotspot.contains("startSearchSession()"))
        assertTrue(hotspot.contains("watchWireless(attempt)"))
        assertTrue(service.contains("stopWatchingWireless()"))
        assertTrue(service.contains("PrivilegeService.cancelPendingAdb()"))
        val discovery = service.substringAfter("private fun startSearch()").substringBefore("private fun doPair(")
        assertTrue(discovery.contains("it.type == AdbDiscovery.TYPE_CONNECT"))
        assertTrue(discovery.contains("WirelessDebuggingSettings.enabled(this) == true) {\n                startAfterPairing()"))
        val startup = service.substringAfter("private fun startAfterPairing()").substringBefore("private fun restorePairingWireless()")
        assertTrue(startup.indexOf("PrivilegeService.startAdb(this)") in 0 until startup.indexOf("finish(keepResult = true)"))
        assertFalse(startup.contains("closeHotspot("))
        val release = service.substringAfter("private fun release()").substringBefore("private fun finish(")
        assertTrue(release.indexOf("session++") in 0 until release.indexOf("closeHotspot(reservation)"))
        assertTrue(release.contains("main.removeCallbacks(hotspotTimeout)"))
        assertTrue(release.contains("restorePairingWireless()"))
    }

    @Test
    fun hotspotRequiresKnownOfflinePairedDeviceAndPermission() {
        val service = com.sheepskip.app.priv.WirelessDebuggingSettings
        assertTrue(service.useStartupHotspot(33, true, false, false, true))
        assertFalse(service.useStartupHotspot(32, true, false, false, true))
        assertFalse(service.useStartupHotspot(33, false, false, false, true))
        assertFalse(service.useStartupHotspot(33, true, false, false, false))
        for (unknownOrOn in listOf(true, null)) {
            assertFalse(service.useStartupHotspot(33, true, unknownOrOn, false, true))
            assertFalse(service.useStartupHotspot(33, true, unknownOrOn, true, true))
        }
        assertFalse(service.useStartupHotspot(33, true, false, null, true))
        for (wss in listOf(false, true)) {
            assertTrue(service.useStartupHotspot(33, true, false, true, wss))
            assertFalse(service.useStartupHotspot(33, false, false, true, wss))
        }
    }

    @Test
    fun automaticRecoveryNeverEnablesWirelessDebugging() {
        val settings = com.sheepskip.app.priv.WirelessDebuggingSettings
        val connect = com.sheepskip.app.priv.WirelessDebuggingSettings.RecoveryAction.CONNECT
        val wait = com.sheepskip.app.priv.WirelessDebuggingSettings.RecoveryAction.WAIT
        assertEquals(connect, settings.recoveryAction(true))
        assertEquals(wait, settings.recoveryAction(false))
        assertEquals(wait, settings.recoveryAction(null))
        val service = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        assertTrue(service.contains("AdbPairService.running || !stillNeeded()"))
        assertTrue(service.contains("onAdbOpportunity(context, \"wifi_available\")"))
        assertTrue(service.contains("recovery = stillNeeded,\n            allowTemporaryEnable = false"))
        assertFalse(File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText().contains("断线后临时开启无线调试"))
    }

    @Test
    fun automaticAdbRecoveryReusesPriorAuthorizationAndRechecksCancellation() {
        val service = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val recover = service.substringAfter("internal fun recoverAdb(").substringBefore("private val adbMain")
        val prepare = recover.indexOf("WirelessDebuggingSettings.prepareRecovery(")
        assertTrue(prepare > 0)
        listOf("!stillNeeded()", "!hasAdbRecoveryIntent(context)", "!AdbKey.hasStoredIdentity(context)",
            "!unlocked(context)", "!AdbDiscovery.hasLocalNetworkPermission(context)")
            .forEach { assertTrue(recover.substring(0, prepare).contains(it)) }
        assertTrue(service.contains("reuseOnly = recovery != null || adbPrefs(app).getBoolean(\"paired\", false), allowed = ::current"))
        assertTrue(service.contains("if (!current() || !adbStarting)"))
        assertTrue(service.contains("complete(null, \"ADB 启动已取消\")"))
        assertTrue(service.substringAfter("fun stopAdb()").contains("putBoolean(\"last_start_adb\", false)"))
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val gate = runtime.substringAfter("PrivilegeService.recoverAdb(context, reason)").substringBefore("if (!active")
        listOf("generation.get() == ticket", "isSelected(context)", "desired(context)",
            "!A11yRestore.isExplicitOff(context)", "!ScopedServiceController.blocks(context)")
            .forEach { assertTrue(gate.contains(it)) }
    }

    @Test
    fun wirelessAdbHandsOffToLiveShellBinderAndRestoresOnlyItsTemporaryEnable() {
        val service = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val start = service.substringAfter("private fun startAdb(").substringBefore("private fun stopLocalAdbServer(")
        val complete = start.substringAfter("fun complete(").substringBefore("adbTimeout = Runnable")
        assertTrue(start.contains("adbRestoreWireless = request == WirelessDebuggingSettings.NetworkRequest.REQUESTED"))
        assertTrue(start.contains("if (wirelessWasEnabled == true && savedPort in 1..65535)"))
        assertTrue(start.contains("if (!result.ok && port == null)"))
        assertTrue(start.contains("if (!cached && !attemptedPorts.add(endpoint.port)) return"))
        assertTrue(start.contains("if (current() && !connecting && discoveredEndpoints.none { it.port !in attemptedPorts })"))
        assertTrue(start.contains("first.error == AdbConnectionClient.SHELL_INCOMPLETE"))
        assertTrue(start.contains("check(verifyShell(existing)"))
        assertTrue(start.contains("return LocalStart(existing, created = false)"))
        assertTrue(start.contains("takeIf { it.created &&"))
        assertTrue(start.contains("allowReuse = recovery == null"))
        assertTrue(start.contains("it?.uid == 2000 && it.lifecycleBinder.isBinderAlive"))
        assertTrue(complete.indexOf("AdbConnectionClient.close()") < complete.indexOf("restoreWirelessAfterAdb(app)"))
        assertTrue(complete.contains("BinderPrivilege.serverState.value?.lifecycleBinder === it.lifecycleBinder"))
        assertTrue(service.substringAfter("fun stopAdb()").contains("restoreWirelessAfterAdb(context)"))
        val restore = service.substringAfter("private fun restoreWirelessAfterAdb(").substringBefore("private fun stopAdbDiscovery(")
        assertTrue(restore.contains("if (!adbRestoreWireless) { done(true); return }"))
        assertTrue(restore.contains("WirelessDebuggingSettings.restoreOffAfterStartup(context, adbMain)"))
        val settings = File("src/main/java/com/sheepskip/app/priv/WirelessDebuggingSettings.kt").readText()
        assertTrue(settings.contains("done(enabled(context) == false || restoreOff(context))"))
        val exec = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
            .substringAfter("fun exec(\n").substringBefore("// ---------------- Shizuku")
        assertTrue(exec.contains("Channel.ADB -> PrivilegeService.localAdbServer()"))
        assertTrue(exec.contains("BinderPrivilege.startCommand("))
        assertFalse(exec.contains("AdbConnectionClient.exec("))
    }

    @Test
    fun pairingReleasesWirelessOnlyWhenThePairingFlowOpenedIt() {
        val pair = File("src/main/java/com/sheepskip/app/priv/AdbPairService.kt").readText()
        val restore = pair.substringAfter("private fun restorePairingWireless()").substringBefore("private fun release()")
        assertTrue(restore.contains("if (!restoreWireless) return true"))
        assertTrue(restore.contains("WirelessDebuggingSettings.restoreOff(this)"))
        assertTrue(pair.substringAfter("private fun release()").substringBefore("private fun finish(").contains("restorePairingWireless()"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertEquals(1, Regex("AdbPairService.start\\(context, restoreWireless = true\\)").findAll(page).count())
    }

    private fun decode(bytes: ByteArray) = AdbConnectionClient.decodeShell(ByteArrayInputStream(bytes))
    private fun frame(kind: Int, payload: ByteArray) = header(kind, payload.size) + payload
    private fun header(kind: Int, length: Int) = ByteBuffer.allocate(5)
        .order(ByteOrder.LITTLE_ENDIAN).put(kind.toByte()).putInt(length).array()
}
