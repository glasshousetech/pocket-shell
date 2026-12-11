package network.ght.pocketshell

import network.ght.pocketshell.AutoReconnect.Outcome
import network.ght.pocketshell.ReconnectStatus.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoReconnectTest {
    @Test fun droppedConnectionsRetry() {
        // The final messages OpenSSH prints when a live connection is lost or cannot be reached.
        listOf(
            "Timeout, server agent.ght.network not responding.",
            "client_loop: send disconnect: Broken pipe",
            "Connection to agent.ght.network closed by remote host.\nConnection to agent.ght.network closed.",
            "ssh: connect to host agent.ght.network port 22: Network is unreachable",
            "ssh: Could not resolve hostname agent.ght.network: Try again",
            "ssh: connect to host agent.ght.network port 22: Connection timed out",
            "kex_exchange_identification: read: Connection reset by peer",
            "",
        ).forEach {
            assertEquals(it, Outcome.RETRY, AutoReconnect.classify(255, it, connected = true))
            assertEquals(it, Outcome.RETRY, AutoReconnect.classify(255, it, connected = false))
        }
    }

    @Test fun systemKillsRetryButUserExitsDoNot() {
        listOf(-9, 137, -15, 143).forEach { assertEquals("exit $it", Outcome.RETRY, AutoReconnect.classify(it, "", connected = true)) }
        // exit in the remote shell, tmux detach, Ctrl-C at a prompt, an ordinary failing command.
        listOf(0, 1, 2, 23, 130, -2, 127).forEach { assertEquals("exit $it", Outcome.ENDED, AutoReconnect.classify(it, "", connected = true)) }
    }

    @Test fun signInAndHostKeyFailuresAreNotRetried() {
        listOf(
            "connor@agent.ght.network: Permission denied (publickey).",
            "Host key verification failed.",
            "@    WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED!     @\nHost key verification failed.",
            "Received disconnect from 1.2.3.4 port 22:2: Too many authentication failures",
            "Unable to negotiate with 1.2.3.4 port 22: no matching host key type found.",
            "/root/.ssh/config: line 3: Bad configuration option: foo",
            "Bad owner or permissions on /root/.ssh/config",
        ).forEach { assertEquals(it, Outcome.SIGN_IN_FAILED, AutoReconnect.classify(255, it, connected = false)) }
    }

    @Test fun aSessionThatWasUpAlwaysRetriesWhateverItsScreenShows() {
        // An agent conversation (or a nested ssh) on the remote screen can show ssh's sign-in errors.
        val screen = "connor@other: Permission denied (publickey).\nHost key verification failed.\nclient_loop: send disconnect: Broken pipe"
        assertEquals(Outcome.RETRY, AutoReconnect.classify(255, screen, connected = true))
    }

    @Test fun onlyTheLastLinesDecide() {
        // An old sign-in error far up the screen does not stop a later dropped connection from retrying.
        val screen = (listOf("connor@host: Permission denied (publickey).") + (1..12).map { "line $it" } +
            "client_loop: send disconnect: Broken pipe").joinToString("\n")
        assertEquals(Outcome.RETRY, AutoReconnect.classify(255, screen, connected = false))
        // History restored above a failed attempt is older than the last four lines.
        val restored = "connor@host: Permission denied (publickey).\nold line\nssh: connect to host h port 22: Network is unreachable\n\n"
        assertEquals(Outcome.RETRY, AutoReconnect.classify(255, restored + "a\nb\nc", connected = false))
        // A remote command's own "Permission denied" is not ssh's sign-in failure.
        assertEquals(Outcome.RETRY, AutoReconnect.classify(255, "cat: /root/x: Permission denied\nBroken pipe", connected = false))
    }

    @Test fun restoredHistoryDoesNotPauseARestoredTab() {
        // After Android ended the app, a restored tab shows its saved history, the restore marker
        // and a notice above the new ssh's output. An agent conversation's last saved line can read
        // like ssh's sign-in failure; only what the new process printed decides. When ssh exits 255
        // without a message, that saved line is within the last four and used to pause the tab.
        val restored = "Claude: the deploy key was rejected: git@github.com: Permission denied (publickey).\n" +
            "── ${AutoReconnect.RESTORED_HISTORY_MARKER} — not a live process) ──\n\n" +
            "Reconnecting this SSH tab; output above is historical.\n"
        val silent = "\n[Process completed (code 255) - press Enter]"
        assertEquals(Outcome.RETRY, AutoReconnect.classify(255, restored + silent, connected = false))
        val noNetwork = "ssh: connect to host agent.ght.network port 22: Network is unreachable\n\n[Process completed (code 255) - press Enter]"
        assertEquals(Outcome.RETRY, AutoReconnect.classify(255, restored + noNetwork, connected = false))
        // A real sign-in failure from the new process still pauses the restored tab.
        val rejected = "connor@agent.ght.network: Permission denied (publickey).\n\n[Process completed (code 255) - press Enter]"
        assertEquals(Outcome.SIGN_IN_FAILED, AutoReconnect.classify(255, restored + rejected, connected = false))
    }

    @Test fun ownOutputKeepsOnlyTextAfterTheLastRestoreMarker() {
        val marker = "── ${AutoReconnect.RESTORED_HISTORY_MARKER} — not a live process) ──"
        assertEquals("no marker\nhere", AutoReconnect.ownOutput("no marker\nhere"))
        assertEquals("new\n", AutoReconnect.ownOutput("old\n$marker\nnew\n"))
        assertEquals("newest", AutoReconnect.ownOutput("a\n$marker\nb\n$marker\nnewest"))
        assertEquals("", AutoReconnect.ownOutput("old\n$marker"))
    }

    @Test fun scheduleRetriesQuicklyAfterAnUpConnectionThenEveryThirtySeconds() {
        val timing = AutoReconnect.Timing.DEFAULT
        assertEquals(3_000L, timing.delayAfterDrop(10 * 60_000L))
        assertEquals(3_000L, timing.delayAfterDrop(20_000L))
        assertEquals(30_000L, timing.delayAfterDrop(19_999L))
        assertEquals(30_000L, timing.delayAfterDrop(0L))
        assertTrue("ConnectTimeout (15 s) is shorter than the connected threshold", timing.connectedLifetimeMs > 15_000L)
    }

    @Test fun aLongOutageSlowsToOnceAMinute() {
        val timing = AutoReconnect.Timing.DEFAULT
        (0..9).forEach { assertEquals("after $it tries", 30_000L, timing.delayAfterDrop(0L, failedAttempts = it)) }
        listOf(10, 11, 500).forEach { assertEquals("after $it tries", 60_000L, timing.delayAfterDrop(0L, failedAttempts = it)) }
        // A drop from a working connection always starts quickly, however long the last outage was.
        assertEquals(3_000L, timing.delayAfterDrop(10 * 60_000L, failedAttempts = 50))
        assertEquals(60_000L, timing.retryDelay(10))
        // A test schedule with a long base interval is never shortened by the slow cadence.
        assertEquals(90_000L, AutoReconnect.Timing(retryIntervalMs = 90_000L).retryDelay(20))
    }

    @Test fun barTextSaysWhatIsHappening() {
        assertEquals("Session ended", AutoReconnect.message(null, null))
        assertEquals("Connection lost · reconnecting in 3s", AutoReconnect.message(ReconnectStatus(Phase.SCHEDULED, 0, 1L), 3))
        assertEquals("Connection lost · reconnecting…", AutoReconnect.message(ReconnectStatus(Phase.SCHEDULED, 0, 1L), 0))
        assertEquals("Still disconnected · 1 try · next in 30s", AutoReconnect.message(ReconnectStatus(Phase.SCHEDULED, 1, 1L), 30))
        assertEquals("Still disconnected · 4 tries · next in 9s", AutoReconnect.message(ReconnectStatus(Phase.SCHEDULED, 4, 1L), 9))
        assertEquals("Connection lost · waiting for a network", AutoReconnect.message(ReconnectStatus(Phase.WAITING_FOR_NETWORK, 2, null), null))
        assertEquals("Sign-in failed · not retrying automatically", AutoReconnect.message(ReconnectStatus(Phase.SIGN_IN_FAILED, 0, null), null))
        assertEquals("Connection lost · automatic reconnect stopped", AutoReconnect.message(ReconnectStatus(Phase.STOPPED, 3, null), null))
    }

    @Test fun onlyScheduledAndWaitingTabsCountAsRetrying() {
        assertTrue(ReconnectStatus(Phase.SCHEDULED, 0, 1L).retrying)
        assertTrue(ReconnectStatus(Phase.WAITING_FOR_NETWORK, 0, null).retrying)
        assertFalse(ReconnectStatus(Phase.SIGN_IN_FAILED, 0, null).retrying)
        assertFalse(ReconnectStatus(Phase.STOPPED, 0, null).retrying)
    }
}
