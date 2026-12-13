package network.ght.pocketshell

import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ServiceTestRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.regex.Pattern

/**
 * Dropped SSH tabs reconnect by themselves. Real PTY shells stand in for ssh: `exit 255` is ssh's
 * lost-connection status and `kill -9 $$` is Android killing the process. Each fixture tab has a
 * reconnect command, exactly like an SSH tab, and keeps its tab identity across the reconnect.
 */
class AutoReconnectUiTest {
    @get:Rule val serviceRule = ServiceTestRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private lateinit var service: TermService
    private val shots = File(ctx.filesDir, "screenshots").apply { mkdirs() }

    @Before fun setUp() {
        assumeTrue(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        device.executeShellCommand("pm grant " + ctx.packageName + " android.permission.POST_NOTIFICATIONS")
        WorkspacePrefs.setAutoReconnect(ctx, true)
        service = (serviceRule.bindService(Intent(ctx, TermService::class.java)) as TermService.LocalBinder).service
        inst.runOnMainSync { service.sessions.toList().forEach(service::closeSession) }
        // The network tests turn airplane mode off as they finish, and an emulator may bring cellular
        // back first and hand over to Wi-Fi seconds later. Each new default network restarts open SSH
        // tabs (correctly), so start every test only once the default network has held still.
        val manager = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + 60_000
        var last = manager.activeNetwork
        var stableSince = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() < deadline) {
            val now = manager.activeNetwork
            if (now != last) { last = now; stableSince = SystemClock.elapsedRealtime() }
            if (now != null && SystemClock.elapsedRealtime() - stableSince >= 8_000) break
            Thread.sleep(200)
        }
        Thread.sleep(AutoReconnect.NETWORK_SETTLE_MS + 500) // The service handles the last report.
    }

    @After fun tearDown() {
        if (!::service.isInitialized) return
        device.executeShellCommand("cmd connectivity airplane-mode disable")
        device.executeShellCommand("svc wifi enable")
        WorkspacePrefs.setAutoReconnect(ctx, true)
        inst.runOnMainSync {
            service.reconnectTiming = AutoReconnect.Timing.DEFAULT
            service.sessions.toList().forEach(service::closeSession)
        }
    }

    private fun sshLikeTab(name: String): TermSession {
        lateinit var holder: TermSession
        inst.runOnMainSync {
            holder = service.newSession(SessionMode.SYSTEM, startupCommand = "true", customName = name)
            holder.session.updateSize(80, 24)
        }
        return holder
    }

    private fun write(holder: TermSession, text: String) = inst.runOnMainSync { holder.session.write(text) }

    private fun <T> main(block: () -> T): T { var value: T? = null; inst.runOnMainSync { value = block() }; @Suppress("UNCHECKED_CAST") return value as T }

    private fun waitUntil(what: String, timeoutMs: Long, test: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!main(test)) {
            assertTrue("Timed out waiting for: $what", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(50)
        }
    }

    private fun current(tabId: String): TermSession? = main { service.sessions.firstOrNull { it.tabId == tabId } }

    private fun waitForOutput(holder: TermSession, text: String) =
        waitUntil("output $text", 8_000) { holder.session.emulator?.screen?.transcriptText?.contains(text) == true }

    /** The tab came back as a new, running process with the same identity. */
    private fun waitForReconnect(old: TermSession, timeoutMs: Long): TermSession {
        waitUntil("tab ${old.tabId} to reconnect", timeoutMs) {
            service.sessions.any { it.tabId == old.tabId && it.session !== old.session && it.alive.value && it.session.isRunning }
        }
        return checkNotNull(current(old.tabId))
    }

    @Test fun droppedTabReconnectsOnItsOwnEvenWhileAnotherTabIsOnScreen() {
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 600, retryIntervalMs = 60_000, connectedLifetimeMs = 300) }
        val dropped = sshLikeTab("Dropped")
        val other = sshLikeTab("Other")
        inst.runOnMainSync { service.selectedSessionId.value = other.id }
        write(dropped, "export TAB_STATE=before\n")
        waitForOutput(dropped, "TAB_STATE=before")
        Thread.sleep(400) // Past the "had connected" threshold, so this is a fresh drop.

        write(dropped, "exit 255\n")
        waitUntil("drop to be scheduled", 5_000) { service.reconnectStatus[dropped.tabId]?.phase == ReconnectStatus.Phase.SCHEDULED }
        val status = main { checkNotNull(service.reconnectStatus[dropped.tabId]) }
        assertEquals("A fresh drop has made no attempts yet", 0, status.attempts)
        val back = waitForReconnect(dropped, 5_000)

        main {
            assertEquals(1, service.sessions.count { it.tabId == dropped.tabId })
            assertEquals("Background tab stays in its place", 0, service.sessions.indexOf(back))
            assertEquals("Dropped", back.displayName)
            assertNull("Status clears once reconnected", service.reconnectStatus[dropped.tabId])
            assertEquals("The on-screen tab was not touched", other.id, service.selectedSessionId.value)
            assertSame(other.session, service.sessions.first { it.tabId == other.tabId }.session)
            assertTrue(other.alive.value)
        }
        write(back, "printf 'BACK_%s_END\\n' \"\$GHT_TAB_ID\"\n")
        waitForOutput(back, "BACK_" + dropped.tabId + "_END")
    }

    @Test fun systemKilledTabReconnects() {
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 300, retryIntervalMs = 300, connectedLifetimeMs = 60_000) }
        val tab = sshLikeTab("Killed")
        write(tab, "kill -9 \$\$\n")
        waitUntil("process to be killed", 5_000) { !tab.alive.value }
        assertEquals(-9, main { tab.session.exitStatus })
        waitForReconnect(tab, 5_000)
    }

    @Test fun failedAttemptsKeepTryingOnTheIntervalAndCountTries() {
        // Every exit counts as a failed attempt (lifetime below the threshold): the full interval applies.
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 100, retryIntervalMs = 1_500, connectedLifetimeMs = 60_000) }
        var tab = sshLikeTab("Flaky")
        val tabId = tab.tabId
        for (failed in 1..3) {
            write(tab, "exit 255\n")
            waitUntil("scheduled retry after $failed failed tries", 5_000) {
                service.reconnectStatus[tabId]?.let { it.attempts == failed && it.phase == ReconnectStatus.Phase.SCHEDULED } == true && !tab.alive.value
            }
            val wait = main { checkNotNull(service.reconnectStatus[tabId]?.nextAttemptAt) - SystemClock.elapsedRealtime() }
            assertTrue("Next try is one interval away ($wait ms)", wait in 1..1_500)
            tab = waitForReconnect(tab, 5_000)
        }
    }

    @Test fun aLongOutageSlowsDownAndARestartedLiveTabCountsAfresh() {
        inst.runOnMainSync {
            service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 100, retryIntervalMs = 300, connectedLifetimeMs = 60_000,
                slowRetryIntervalMs = 4_000, slowAfterAttempts = 2)
        }
        var tab = sshLikeTab("Long outage")
        val tabId = tab.tabId
        fun waitForTries(tries: Int) = waitUntil("scheduled retry after $tries failed tries", 5_000) {
            service.reconnectStatus[tabId]?.let { it.attempts == tries && it.phase == ReconnectStatus.Phase.SCHEDULED } == true
        }
        fun nextWait() = main { checkNotNull(service.reconnectStatus[tabId]?.nextAttemptAt) - SystemClock.elapsedRealtime() }

        write(tab, "exit 255\n")
        waitForTries(1)
        assertTrue("First tries use the normal interval", nextWait() in 1..300)
        tab = waitForReconnect(tab, 5_000)
        write(tab, "exit 255\n")
        waitForTries(2)
        assertTrue("After slowAfterAttempts tries the slow interval applies", nextWait() in 301..4_000)

        // Restarting a live tab (by hand, or after a network switch) starts a new count.
        tab = waitForReconnect(tab, 8_000)
        val restarted = checkNotNull(main { service.restartSession(tab) })
        write(restarted, "exit 255\n")
        waitForTries(1)
        assertTrue("A fresh outage is back on the normal interval", nextWait() in 1..300)
    }

    @Test fun cleanExitsSignInFailuresAndClosedTabsDoNotReconnect() {
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 200, retryIntervalMs = 200, connectedLifetimeMs = 60_000) }
        val clean = sshLikeTab("Clean")
        val signIn = sshLikeTab("SignIn")
        val closed = sshLikeTab("Closed")
        write(clean, "exit 0\n")
        write(signIn, "printf 'connor@agent.ght.network: Permission denied (publickey).\\n'; exit 255\n")
        waitUntil("clean and sign-in tabs to end", 5_000) { !clean.alive.value && !signIn.alive.value }
        main { assertEquals(ReconnectStatus.Phase.SIGN_IN_FAILED, service.reconnectStatus[signIn.tabId]?.phase) }

        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 60_000, retryIntervalMs = 60_000, connectedLifetimeMs = 60_000) }
        write(closed, "exit 255\n")
        waitUntil("closed tab drop to be scheduled", 5_000) { service.reconnectStatus[closed.tabId]?.retrying == true }
        inst.runOnMainSync { service.closeSession(closed) }

        Thread.sleep(1_500) // Several of the short intervals: nothing may come back.
        main {
            assertSame(clean.session, service.sessions.first { it.tabId == clean.tabId }.session)
            assertNull(service.reconnectStatus[clean.tabId])
            assertSame(signIn.session, service.sessions.first { it.tabId == signIn.tabId }.session)
            assertNull(service.sessions.firstOrNull { it.tabId == closed.tabId })
            assertNull(service.reconnectStatus[closed.tabId])
        }
    }

    @Test fun turningTheSettingOffCancelsPendingAttempts() {
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 1_500, retryIntervalMs = 1_500, connectedLifetimeMs = 60_000) }
        val tab = sshLikeTab("Setting")
        write(tab, "exit 255\n")
        waitUntil("drop to be scheduled", 5_000) { service.reconnectStatus[tab.tabId]?.retrying == true }
        WorkspacePrefs.setAutoReconnect(ctx, false)
        inst.runOnMainSync { service.autoReconnectPreferenceChanged() }
        main { assertNull(service.reconnectStatus[tab.tabId]) }
        Thread.sleep(2_500)
        main { assertSame(tab.session, service.sessions.first { it.tabId == tab.tabId }.session) }

        WorkspacePrefs.setAutoReconnect(ctx, true)
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 200, retryIntervalMs = 200, connectedLifetimeMs = 60_000) }
        inst.runOnMainSync { service.autoReconnectPreferenceChanged() }
        waitForReconnect(tab, 5_000)
    }

    @Test fun waitsForANetworkAndReconnectsWhenItReturns() {
        assumeTrue("Needs a network to start with", AutoReconnect.networkAvailable(ctx))
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 300, retryIntervalMs = 60_000, connectedLifetimeMs = 60_000, networkSettleMs = 300) }
        val tab = sshLikeTab("Offline")
        try {
            device.executeShellCommand("cmd connectivity airplane-mode enable")
            waitUntil("network to go away", 20_000) { !AutoReconnect.networkAvailable(ctx) }
            write(tab, "exit 255\n")
            waitUntil("tab to wait for a network", 5_000) { service.reconnectStatus[tab.tabId]?.phase == ReconnectStatus.Phase.WAITING_FOR_NETWORK }
            main { assertSame("No attempt is made without a network", tab.session, service.sessions.first { it.tabId == tab.tabId }.session) }
        } finally {
            device.executeShellCommand("cmd connectivity airplane-mode disable")
        }
        // The network callback, not the 60 s timer, brings it back.
        waitForReconnect(tab, 30_000)
    }

    @Test fun aNewDefaultNetworkReconnectsOpenSshTabsButNotLocalShells() {
        // Android tears down sockets on a lost network and hands back a new Network when one returns,
        // as after Wi-Fi to cellular. Airplane mode off and on produces that on any emulator.
        val manager = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val before = manager.activeNetwork
        assertNotNull("Starts online", before)
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(networkSettleMs = 300, staggerMs = 100) }
        val ssh = sshLikeTab("Switch")
        lateinit var local: TermSession
        inst.runOnMainSync { local = service.newSession(SessionMode.SYSTEM); local.session.updateSize(80, 24) }
        try {
            device.executeShellCommand("cmd connectivity airplane-mode enable")
            // Some emulators hand the default from Wi-Fi to cellular on the way down: that switch
            // alone already reconnects the SSH tab, which is correct.
            waitUntil("network to go away", 20_000) { manager.activeNetwork == null }
        } finally {
            device.executeShellCommand("cmd connectivity airplane-mode disable")
        }
        waitUntil("a new default network", 30_000) { manager.activeNetwork.let { it != null && it != before } }
        waitForReconnect(ssh, 10_000)
        main {
            assertSame("Local shells are never restarted", local.session, service.sessions.first { it.tabId == local.tabId }.session)
            assertTrue(local.alive.value)
        }
    }

    @Test fun endedBarShowsCountdownStopAndReconnectNow() {
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 45_000, retryIntervalMs = 45_000, connectedLifetimeMs = 300) }
        val tab = sshLikeTab("Bar")
        inst.runOnMainSync {
            // A live Linux-labelled tab satisfies the first-run gate without provisioning a guest.
            val real = service.newSession(SessionMode.SYSTEM)
            real.session.updateSize(80, 24)
            service.sessions[service.sessions.indexOf(real)] = TermSession(real.id, real.label, real.alive, real.session, SessionMode.LINUX, real.tabId)
            service.selectedSessionId.value = tab.id
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            val ready = ToolbarRobot.workspaceReady(device, 10_000)
            if (!ready) {
                device.dumpWindowHierarchy(File(shots, "auto-reconnect-workspace-missing.xml"))
                device.takeScreenshot(File(shots, "auto-reconnect-workspace-missing.png"))
            }
            assertTrue("Workspace loads", ready)
            write(tab, "exit 255\n")
            val countdown = device.wait(Until.hasObject(By.text(Pattern.compile("Connection lost · reconnecting in [0-9]+s"))), 8_000)
            if (!countdown) {
                device.dumpWindowHierarchy(File(shots, "auto-reconnect-countdown-missing.xml"))
                device.takeScreenshot(File(shots, "auto-reconnect-countdown-missing.png"))
            }
            assertTrue("Countdown shown (status ${main { service.reconnectStatus[tab.tabId] }}, alive ${main { tab.alive.value }})", countdown)
            assertTrue(device.hasObject(By.text("Reconnect now")))
            device.waitForIdle(); device.takeScreenshot(File(shots, "auto-reconnect-countdown.png"))

            device.findObject(By.text("Stop")).click()
            assertTrue("Stopped state shown", device.wait(Until.hasObject(By.text("Connection lost · automatic reconnect stopped")), 5_000))
            assertTrue(device.hasObject(By.text("Reconnect this tab")))
            main { assertEquals(ReconnectStatus.Phase.STOPPED, service.reconnectStatus[tab.tabId]?.phase) }
            device.waitForIdle(); device.takeScreenshot(File(shots, "auto-reconnect-stopped.png"))

            device.findObject(By.text("Reconnect this tab")).click()
            val back = waitForReconnect(tab, 5_000)
            main { assertEquals(back.id, service.selectedSessionId.value) }
            assertTrue("Bar is gone once reconnected", device.wait(Until.gone(By.text("Reconnect this tab")), 5_000))

            // This time the process is short-lived: a failed try.
            inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing(firstRetryMs = 45_000, retryIntervalMs = 45_000, connectedLifetimeMs = 60_000) }
            write(back, "exit 255\n")
            assertTrue("A failed attempt shows its try count",
                device.wait(Until.hasObject(By.text(Pattern.compile("Still disconnected · 1 try · next in [0-9]+s"))), 8_000))
            device.waitForIdle(); device.takeScreenshot(File(shots, "auto-reconnect-retrying.png"))
            device.findObject(By.text("Reconnect now")).click()
            waitForReconnect(back, 5_000)
        }
    }
}
