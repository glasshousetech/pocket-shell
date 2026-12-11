package network.ght.pocketshell

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * SSH tabs reconnect on their own after a dropped connection: a few seconds after the drop, then
 * every [RETRY_INTERVAL_MS] until the connection is back, at once when Android reports a usable
 * network again, and at once when the user returns to the app. When the default network changes
 * (Wi-Fi to cellular), open SSH tabs reconnect at once too, because their connections are on a dead
 * route that ssh would take 90 s to notice. A tab keeps its identity
 * (GHT_TAB_ID) across reconnects, so each attempt reattaches the same tmux session on the server.
 *
 * Only a lost connection is retried. ssh exits 255 for transport failures. Android also kills an
 * app's child processes while it is in the background (the Android 12+ phantom-process killer, low
 * memory), which ends the tab with SIGKILL or SIGTERM; the app's own close, restart and exit remove
 * the tab before its process ends, so a kill seen on a tab that is still open came from the system.
 * A clean exit (the remote shell ended, tmux was detached) is the user's own doing. Sign-in and
 * host-key failures also exit 255, but retrying cannot fix them and repeated failed sign-ins get a
 * phone's address banned by server intrusion protection (fail2ban), so those pause until the user
 * reconnects. There is no attempt cap: the tab keeps trying until it connects, is closed, or the
 * user stops it.
 */
object AutoReconnect {
    /** First retry after a connection that had been up: long enough for a network handover. */
    const val FIRST_RETRY_MS = 3_000L
    /** Cadence after a failed attempt (Connor, 2026-11-28: "every minute or 30 seconds"). */
    const val RETRY_INTERVAL_MS = 30_000L
    /**
     * Cadence once an outage has lasted [SLOW_AFTER_ATTEMPTS] failed tries (about five minutes):
     * still within "every minute", but half the wake-ups for a server that stays down for hours.
     */
    const val SLOW_RETRY_INTERVAL_MS = 60_000L
    const val SLOW_AFTER_ATTEMPTS = 10
    /** Longer than ssh's ConnectTimeout (15 s): a process that lived this long had connected. */
    const val CONNECTED_LIFETIME_MS = 20_000L
    /** Settle time after Android reports a network, so DNS and routes are ready. */
    const val NETWORK_SETTLE_MS = 1_500L
    /** Spacing between tabs reconnecting together, kept under sshd's MaxStartups throttle. */
    const val STAGGER_MS = 400L
    /** ssh's exit status for connection, transport and sign-in errors. */
    const val SSH_FAILURE_EXIT = 255

    /**
     * Exit statuses of a process the system killed: the PTY reports a signal as its negative
     * number, and a shell or proot reports a killed child as 128 + signal. SIGKILL and SIGTERM only.
     */
    private val killedBySystem = setOf(-9, 128 + 9, -15, 128 + 15)

    /**
     * Part of the line a restored tab prints between its saved history and the new process's
     * output. [TermService] writes it; [ownOutput] cuts there.
     */
    const val RESTORED_HISTORY_MARKER = "session restored (best-effort history"

    enum class Outcome { RETRY, SIGN_IN_FAILED, ENDED }

    /** ssh's own final messages for failures that a retry cannot fix. */
    private val notRetryable = listOf(
        "Permission denied (",
        "Host key verification failed",
        "REMOTE HOST IDENTIFICATION HAS CHANGED",
        "Too many authentication failures",
        "Unable to negotiate with",
        "Bad configuration option",
        "Bad owner or permissions",
    )

    /**
     * Decide what an ended SSH tab should do. [connected] says the process lived long enough to
     * have connected: a session that was up is always retried, because the remote screen (an
     * agent conversation, a nested ssh) can show any text, including sign-in errors. Only an
     * attempt that never connected is checked for ssh's own final lines (with the terminal's "Process completed" line, the last four).
     */
    fun classify(exitStatus: Int, screenTail: String, connected: Boolean): Outcome {
        if (exitStatus in killedBySystem) return Outcome.RETRY
        if (exitStatus != SSH_FAILURE_EXIT) return Outcome.ENDED
        if (connected) return Outcome.RETRY
        val lastLines = ownOutput(screenTail).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList().takeLast(4)
        val signInFailed = lastLines.any { line -> notRetryable.any { line.contains(it, ignoreCase = true) } }
        return if (signInFailed) Outcome.SIGN_IN_FAILED else Outcome.RETRY
    }

    /**
     * What this process printed: on a tab restored after Android ended the app, the saved history
     * above the restore marker is someone else's text (an agent conversation can show "Permission
     * denied (publickey)") and must not pause a tab whose first attempt only found no network.
     */
    fun ownOutput(screenTail: String): String {
        val marker = screenTail.lastIndexOf(RESTORED_HISTORY_MARKER)
        if (marker < 0) return screenTail
        val lineEnd = screenTail.indexOf('\n', marker)
        return if (lineEnd < 0) "" else screenTail.substring(lineEnd + 1)
    }

    /** The schedule. Tests shorten it; the app always uses [Timing.DEFAULT]. */
    data class Timing(
        val firstRetryMs: Long = FIRST_RETRY_MS,
        val retryIntervalMs: Long = RETRY_INTERVAL_MS,
        val connectedLifetimeMs: Long = CONNECTED_LIFETIME_MS,
        val networkSettleMs: Long = NETWORK_SETTLE_MS,
        val staggerMs: Long = STAGGER_MS,
        val slowRetryIntervalMs: Long = SLOW_RETRY_INTERVAL_MS,
        val slowAfterAttempts: Int = SLOW_AFTER_ATTEMPTS,
    ) {
        /**
         * A connection that was up retries quickly; a failed attempt waits the full interval, and
         * once [failedAttempts] reaches [slowAfterAttempts] the slower one.
         */
        fun delayAfterDrop(processLifetimeMs: Long, failedAttempts: Int = 0): Long =
            if (processLifetimeMs >= connectedLifetimeMs) firstRetryMs else retryDelay(failedAttempts)

        /** Wait before the next try after [failedAttempts] failed tries in this outage. */
        fun retryDelay(failedAttempts: Int): Long =
            if (failedAttempts >= slowAfterAttempts) maxOf(retryIntervalMs, slowRetryIntervalMs) else retryIntervalMs

        companion object { val DEFAULT = Timing() }
    }

    /** The ended-tab bar's text. [secondsLeft] counts down to the next attempt. */
    fun message(status: ReconnectStatus?, secondsLeft: Long?): String = when (status?.phase) {
        null -> "Session ended"
        ReconnectStatus.Phase.SCHEDULED -> when {
            secondsLeft == null || secondsLeft <= 0 -> "Connection lost · reconnecting…"
            status.attempts == 0 -> "Connection lost · reconnecting in ${secondsLeft}s"
            else -> "Still disconnected · ${status.attempts} ${if (status.attempts == 1) "try" else "tries"} · next in ${secondsLeft}s"
        }
        ReconnectStatus.Phase.WAITING_FOR_NETWORK -> "Connection lost · waiting for a network"
        ReconnectStatus.Phase.SIGN_IN_FAILED -> "Sign-in failed · not retrying automatically"
        ReconnectStatus.Phase.STOPPED -> "Connection lost · automatic reconnect stopped"
    }

    /** Whether an attempt can reach anything. Android returns no active network while this app is blocked (Doze, data saver). */
    fun networkAvailable(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return false
        manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)
}

/** What an ended SSH tab is doing about its lost connection. Keyed by the tab's stable identity. */
data class ReconnectStatus(
    val phase: Phase,
    /** Failed attempts since the connection dropped, automatic or by hand. */
    val attempts: Int,
    /** [android.os.SystemClock.elapsedRealtime] of the next attempt, or null when none is scheduled. */
    val nextAttemptAt: Long?,
) {
    enum class Phase { SCHEDULED, WAITING_FOR_NETWORK, SIGN_IN_FAILED, STOPPED }

    val retrying: Boolean get() = phase == Phase.SCHEDULED || phase == Phase.WAITING_FOR_NETWORK
}
