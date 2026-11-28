package network.ght.pocketshell

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ServiceTestRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Opt-in: real Alpine guest + real OpenSSH server (a throwaway unprivileged sshd on the host).
 * Skipped unless run with -e sshPort <p> -e sshUser <u> -e sshKey <file readable by the app>
 * -e sshPidFile <sshd PidFile>; case 4 also needs -e sshBadKey <file>.
 */
class AutoReconnectRealSshTest {
    @get:Rule val serviceRule = ServiceTestRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var service: TermService
    private var keyFile: File? = null
    private var backup: File? = null
    private var pubFile: File? = null
    private var pubBackup: File? = null
    private var hadKey = false

    private val port get() = args.getString("sshPort")!!.toInt()
    private val user get() = args.getString("sshUser")!!
    private val pidFile get() = args.getString("sshPidFile")!!

    private fun status(msg: String) = inst.sendStatus(2, Bundle().apply { putString("stream", "E2E $msg\n") })

    @Before fun setUp() {
        assumeTrue(args.getString("sshPort") != null && args.getString("sshUser") != null && args.getString("sshKey") != null)
        assumeTrue(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        runBlocking {
            if (Userland.installedDistro(ctx) == null) {
                status("installing Alpine guest")
                Bootstrap.install(ctx, Distro.Alpine) { s -> status("setup $s") }.getOrThrow()
            } else Bootstrap.healthCheck(ctx).getOrThrow()
        }
        val distro = Userland.installedDistro(ctx)!!
        val ssh = File(Userland.rootfsDir(ctx, distro), "root/.ssh").apply { mkdirs() }
        keyFile = File(ssh, "id_ed25519")
        backup = File(ssh, "id_ed25519.e2e-backup")
        pubFile = File(ssh, "id_ed25519.pub")
        pubBackup = File(ssh, "id_ed25519.pub.e2e-backup")
        hadKey = keyFile!!.exists()
        if (hadKey && !backup!!.exists()) { keyFile!!.copyTo(backup!!); pubFile!!.copyTo(pubBackup!!) }
        installKey(args.getString("sshKey")!!)
        WorkspacePrefs.setAutoReconnect(ctx, true)
        service = bind()
        inst.runOnMainSync { service.reconnectTiming = AutoReconnect.Timing.DEFAULT; service.sessions.toList().forEach(service::closeSession) }
    }

    @After fun tearDown() {
        if (::service.isInitialized) inst.runOnMainSync { service.sessions.toList().forEach(service::closeSession) }
        val k = keyFile ?: return
        if (hadKey && backup!!.exists()) {
            backup!!.copyTo(k, overwrite = true); backup!!.delete()
            pubBackup!!.copyTo(pubFile!!, overwrite = true); pubBackup!!.delete()
        } else { k.delete(); pubFile!!.delete() }
    }

    private fun installKey(path: String) {
        val k = keyFile!!
        k.delete()
        File(path).copyTo(k)
        k.setReadable(false, false); k.setWritable(false, false)
        k.setReadable(true, true); k.setWritable(true, true)
        // ssh offers the key named by the .pub file, so the public half must match.
        pubFile!!.delete(); File("$path.pub").copyTo(pubFile!!)
    }

    private fun bind(): TermService = (serviceRule.bindService(Intent(ctx, TermService::class.java)) as TermService.LocalBinder).service
    private fun <T> main(block: () -> T): T { var v: T? = null; inst.runOnMainSync { v = block() }; @Suppress("UNCHECKED_CAST") return v as T }
    private fun screen(h: TermSession): String = main { h.session.emulator?.screen?.transcriptText.orEmpty() }
    private fun write(h: TermSession, t: String) = inst.runOnMainSync { h.session.write(t) }
    private fun current(tabId: String): TermSession? = main { service.sessions.firstOrNull { it.tabId == tabId } }

    private fun waitUntil(what: String, ms: Long, test: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        while (!main(test)) { assertTrue("Timed out after ${ms}ms waiting for: $what", SystemClock.elapsedRealtime() < end); Thread.sleep(50) }
    }

    /** Types [command] repeatedly (the shell may not be up yet) until [expect] is on screen. */
    private fun typeUntil(h: TermSession, command: String, expect: String, ms: Long) {
        val end = SystemClock.elapsedRealtime() + ms
        var next = 0L
        while (!screen(h).contains(expect)) {
            assertTrue("Timed out after ${ms}ms waiting for '$expect' on screen. Screen:\n${screen(h).takeLast(1500)}", SystemClock.elapsedRealtime() < end)
            if (SystemClock.elapsedRealtime() >= next) { write(h, command + "\n"); next = SystemClock.elapsedRealtime() + 2_500 }
            Thread.sleep(100)
        }
    }

    private fun open(tmux: String, name: String): TermSession {
        lateinit var h: TermSession
        inst.runOnMainSync {
            h = service.newSession(SessionMode.LINUX, connectionProfile = SshProfile(name, "10.0.2.2", user, port, tmuxSession = tmux))
            h.session.updateSize(80, 24)
        }
        return h
    }

    private val sessionCreated = "tmux display -p 'C%s' \"\\#{session_created}\""

    @Test fun case3a_dropReconnectsSameTmuxSession() {
        val old = open("e2e", "E2E")
        typeUntil(old, "printf 'R%s\\n' \$((40+2))", "R42", 90_000)
        status("remote shell up: R42")
        write(old, "export E2E_STATE=kept\n")
        Thread.sleep(300)
        typeUntil(old, "printf 'N%s\\n' \"\$(tmux display -p '#S')\"", "Ne2e-${old.tabId}", 10_000)
        write(old, "printf 'CREATED_%s_END\\n' \"\$(tmux display -p '#{session_created}')\"\n")
        waitUntil("session_created printed", 10_000) { Regex("CREATED_\\d+_END").containsMatchIn(old.session.emulator?.screen?.transcriptText.orEmpty()) }
        val created = Regex("CREATED_(\\d+)_END").find(screen(old))!!.groupValues[1]
        Thread.sleep(21_000) // The connection must have been up 20 s+ for the quick 3 s retry.
        status("dropping connection server-side")
        val t0 = SystemClock.elapsedRealtime()
        // OpenSSH 10 runs each connection as sshd-session [priv] (child of the listener) plus its user
        // process (child of [priv]); killing only the first leaves the user process holding the socket.
        // Kill both levels, all of them descendants of this test sshd's PidFile process.
        write(old, "kill -9 \$(pgrep -P \$(cat $pidFile)) \$(pgrep -P \$(pgrep -P \$(cat $pidFile)))\n")
        try { waitUntil("old tab to end", 10_000) { !old.alive.value || service.sessions.none { it.session === old.session } } } catch (e: AssertionError) { status("tab did not end in 10 s; screen: " + screen(old).takeLast(600).replace("\n", " | ")); waitUntil("old tab to end (extended)", 150_000) { !old.alive.value || service.sessions.none { it.session === old.session } }; status("tab ended only after " + (SystemClock.elapsedRealtime() - t0) + "ms"); throw e }
        val endedAt = SystemClock.elapsedRealtime() - t0
        status("tab ended after ${endedAt}ms")
        waitUntil("tab ${old.tabId} to reconnect itself", 10_000) {
            service.sessions.any { it.tabId == old.tabId && it.session !== old.session && it.alive.value && it.session.isRunning }
        }
        val backAt = SystemClock.elapsedRealtime() - t0
        status("tab back after ${backAt}ms")
        val back = checkNotNull(current(old.tabId))
        assertNotSame(old.session, back.session)
        assertEquals(old.tabId, back.tabId)
        assertTrue("reconnected within 10 s of the drop (was ${backAt}ms)", backAt <= 10_000)
        typeUntil(back, "printf 'S%s\\n' \"\$E2E_STATE\"", "Skept", 60_000)
        status("state survived: Skept")
        write(back, "printf 'CREATED2_%s_END\\n' \"\$(tmux display -p '#{session_created}')\"\n")
        waitUntil("session_created after", 10_000) { back.session.emulator?.screen?.transcriptText.orEmpty().contains("CREATED2_${created}_END") }
        typeUntil(back, "printf 'N2%s\\n' \"\$(tmux display -p '#S')\"", "N2e2e-${old.tabId}", 10_000)
        status("same tmux session e2e-${old.tabId} created=$created")
    }

    @Test fun case3b_restoredAfterServiceDestroyed() {
        val first = open("e2e", "E2E-restore")
        val tabId = first.tabId
        typeUntil(first, "printf 'R%s\\n' \$((40+2))", "R42", 90_000)
        write(first, "export E2E_STATE=kept\n")
        Thread.sleep(500)
        typeUntil(first, "printf 'N%s\\n' \"\$(tmux display -p '#S')\"", "Ne2e-$tabId", 10_000)
        // Android ending the app: the client dies, the server's tmux session stays. Close the local tab
        // (kills only ssh), then destroy the service so nothing of the old one survives.
        inst.runOnMainSync { service.sessions.toList().forEach(service::closeSession) }
        serviceRule.unbindService()
        ctx.stopService(Intent(ctx, TermService::class.java))
        val live = TermService::class.java.getDeclaredField("live").apply { isAccessible = true }
        val end = SystemClock.elapsedRealtime() + 15_000
        while (live.get(null) != null) { assertTrue("service was not destroyed", SystemClock.elapsedRealtime() < end); Thread.sleep(100) }
        Thread.sleep(1_000) // onDestroy's own (empty) snapshot write finishes first on the single writer thread.
        val profile = SshProfile("E2E-restore", "10.0.2.2", user, port, tmuxSession = "e2e")
        SessionStore.save(ctx, listOf(SessionStore.Saved(mode = SessionMode.LINUX, title = "linux", cwd = null, transcript = "",
            tabId = tabId, customName = "E2E-restore", connectionProfile = profile)))
        val loadEnd = SystemClock.elapsedRealtime() + 10_000
        while (SessionStore.load(ctx).none { it.tabId == tabId }) { assertTrue("snapshot not written", SystemClock.elapsedRealtime() < loadEnd); Thread.sleep(100) }
        status("service destroyed, snapshot holds tab $tabId; rebinding")
        service = bind()
        waitUntil("restored tab", 10_000) { service.sessions.any { it.tabId == tabId } }
        val restored = checkNotNull(current(tabId))
        assertEquals(SessionMode.LINUX, restored.mode)
        assertTrue("restored tab runs its reconnect command", main { restored.runsReconnectCommand })
        assertTrue(main { restored.session.isRunning })
        typeUntil(restored, "printf 'S%s\\n' \"\$E2E_STATE\"", "Skept", 60_000)
        typeUntil(restored, "printf 'N3%s\\n' \"\$(tmux display -p '#S')\"", "N3e2e-$tabId", 10_000)
        status("restored tab shows Skept in e2e-$tabId")
    }

    @Test fun case4_signInFailureIsNotRetried() {
        val bad = args.getString("sshBadKey")
        assumeTrue(bad != null)
        installKey(bad!!)
        val h = open("e2e-bad", "E2E-bad")
        status("bad-key tab ${h.tabId} opened at ${System.currentTimeMillis()}")
        waitUntil("sign-in failed status", 60_000) { service.reconnectStatus[h.tabId]?.phase == ReconnectStatus.Phase.SIGN_IN_FAILED }
        val st = main { service.reconnectStatus[h.tabId] }
        val text = AutoReconnect.message(st, null)
        status("bar text: $text")
        assertEquals("Sign-in failed · not retrying automatically", text)
        assertFalse(main { h.alive.value })
        status("holding 60 s; sshd log must show a single attempt")
        val firstSession = current(h.tabId)!!.session
        Thread.sleep(60_000)
        main {
            val now = service.sessions.single { it.tabId == h.tabId }
            assertSame("no new attempt was started", firstSession, now.session)
            assertFalse(now.alive.value)
            assertEquals(ReconnectStatus.Phase.SIGN_IN_FAILED, service.reconnectStatus[h.tabId]?.phase)
        }
        status("tab ${h.tabId} still paused after 60 s; ended at ${System.currentTimeMillis()}")
    }
}
