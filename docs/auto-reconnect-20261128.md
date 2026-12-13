# Automatic reconnect and agent resume (0.7.3, 2026-11-28)

Connor, 2026-11-28: "I navigated away from the Pocket Shell app for a few minutes and when I came back every one of my sessions had been disconnected… I want each session to automatically attempt to reconnect, periodically, every minute or 30 seconds." And: "when you hit reconnect it only opens back up the SSH session to the server; it does not resume where you left off in an agent conversation."

## What happened that day

gh-cloud-01 is LXC container 310 on agent-01. agent-01 ran out of memory at 16:07 UTC, hung in the global OOM killer and was reset (its `last` shows `crash`, as it did on Nov 22, 24 and 27). gh-cloud-01 restarted at 16:12 UTC with a fresh tmux server, so every `agents-<tab>` session and the Claude/Codex conversations inside them were gone. Reconnecting attached each tab to a new, empty tmux session: a bare shell. Two separate fixes follow, plus the host problem, which needs its own change on agent-01.

## App: tabs reconnect on their own (`AutoReconnect`, `TermService`)

| Event | What the tab does |
|---|---|
| ssh exits 255 (lost connection, timeout, server gone) | Reconnects 3 s later if the connection had been up, then every 30 s, and every 60 s once 10 tries have failed (about 5 min); no attempt cap |
| Android kills the process in the background (SIGKILL/SIGTERM: phantom-process killer, low memory) | Same as a lost connection |
| No usable network at the time | "Waiting for a network"; reconnects when Android reports one (1.5 s settle), 30 s backstop |
| Default network changes (Wi-Fi ↔ cellular, new VPN tunnel) | Open SSH tabs reconnect at once instead of waiting 90 s for ServerAlive |
| User returns to the app | Every waiting tab tries at once |
| Android ended the whole app | SSH tabs come back by reconnecting (same tab identity) instead of as local shells |
| Clean exit (shell `exit`, tmux detach), tab closed, Restart, Exit | Nothing automatic |
| Sign-in or host-key failure (`Permission denied (`, `Host key verification failed`, …) | Paused: retrying cannot fix it and repeated failures trip fail2ban |

Each reconnect keeps `GHT_TAB_ID`, so `tmux new-session -A -s agents-<tab>` reattaches the same server session when it still exists. A tab reconnecting in the background starts its process at once (at its last size), not when it is next shown. Tabs reconnecting together are 400 ms apart (sshd MaxStartups). A reconnecting tab holds the CPU wake lock like a live one while a network is available, under the existing "Keep CPU awake" setting.

The ended-tab bar shows the state: `Connection lost · reconnecting in 3s`, `Still disconnected · 2 tries · next in 27s`, `Connection lost · waiting for a network`, `Sign-in failed · not retrying automatically`, `Connection lost · automatic reconnect stopped`, with **Reconnect now** and **Stop**. Below 520 dp it stacks so the countdown is never cut off. The notification adds `· N reconnecting`. Settings › Sessions & privacy › "Reconnect dropped SSH tabs automatically" (on by default) turns it off and cancels pending attempts.

Diagnostics (`DiagnosticLog`, component `session`): `auto_reconnect_scheduled`, `auto_reconnect_attempt`, `auto_reconnect_waiting_network`, `auto_reconnect_paused` (SignInFailed), `auto_reconnect_stopped`, `auto_reconnect_app_opened`, `auto_reconnect_network_returned`, `auto_reconnect_network_switched`, `network_switch_reconnect_failed`, `network_watch_failed`.

## Server: the tab's agent conversation resumes (`scripts/server/`)

Reattaching cannot bring back a process that died with the server. `ght-tab-resume` does:

- `record --loop` (user service `ght-tab-resume.service`, every 5 s) writes `~/.local/state/ght-tab-resume/tabs/<tab>.json`: agent, conversation id, cwd, name. Claude Code ids come from `~/.claude/sessions/<pid>.json`; Codex thread ids from the pane title matched in `~/.codex/session_index.jsonl` (a new Codex thread without a name cannot be identified yet). When the session exists but the agent has exited, the record becomes `exited`. A lost session leaves the record as it was.
- `claim`, from the `~/.bashrc` snippet, runs only in the first pane of an `agents-<GHT_TAB_ID>` session tmux created in the last 60 s. If the record says the agent was running and the conversation is not open anywhere else, it marks it `resuming` and the shell runs `claude --resume <id>` or `codex resume <id>` in the recorded folder. Exiting the agent leaves a normal shell.
- Claude Code asks whether to trust the home folder every time it starts there ("Yes lasts for this session only"); the banner says to choose Yes. This prompt is not bypassed.
- Logs: `~/.local/state/ght-tab-resume/events.log` and the journal (`ght-tab-resume`). No conversation text, prompts or arguments are recorded.

Install on a server: `install -m755 scripts/server/ght-tab-resume ~/.local/bin/`, append `bashrc-snippet.sh` to `~/.bashrc`, install the unit to `~/.config/systemd/user/` and `systemctl --user enable --now ght-tab-resume`. Machine hops (`hop-<machine>-<tab>`) are not covered: the agent runs on the far machine without tmux there.

## Evidence

- JVM: `AutoReconnectTest` (7) — classification, schedule, bar text.
- Emulator (API 34, 320×640, CI size): `AutoReconnectUiTest` (8) — background tab reconnects with its identity while another is on screen; system-killed tab reconnects; failed tries count and keep the interval; clean exit, sign-in failure and closed tab do not reconnect; the setting cancels and resumes; airplane mode → waiting → reconnect when the network returns; airplane mode on, then off (a new default network) restarts SSH tabs but not local shells; the bar's countdown, Stop and Reconnect now.
- gh-cloud-01, throwaway tabs: a Claude conversation and a Codex thread each recorded, their tmux session killed, the tab reopened with Pocket Shell's exact command → the same conversation id resumed; a second window does not resume; a conversation the user exited is not resumed.

## Deployment (2026-11-28)

- PR #23 merged as `2ad854c`; PR CI 46174703134: 86 instrumented tests passed. Tag `v0.7.3`; signed release run 46177811045 passed (upgrade from the live 0.7.2 APK, signed runtime smoke on a real Linux tab).
- APK sha256 `583f1f01c60138c2ca2be0be82892f73df2923cfa6f9344a85ef6e25506decb6`, signer `CE:EE:0B:98…DC:14:20`, versionCode 37. Live at `https://dl.ght.network/apps/pocketshell/0.7.3-583f1f01c601/pocketshell-0.7.3.apk` (exact-path exception in gh-cloud-01 `/etc/caddy/Caddyfile`), `pocketshell-latest.json` and the GitHub release (Latest) updated; `scripts/verify-deploy.sh v0.7.3` reports the live download matches the release.
- `ght-tab-resume` installed on gh-cloud-01: `~/.local/bin/ght-tab-resume`, `ght-tab-resume.service` (user, enabled), the `~/.bashrc` block; pre-change copy `~/.bashrc.before-tab-resume-20261128`.

## Extended QA over real SSH (agent-prod emulator, after deploy)

`AutoReconnectRealSshTest` (opt-in; skips without `-e sshPort -e sshUser -e sshKey -e sshPidFile`, `-e sshBadKey` for the sign-in case) runs a real Alpine guest against a throwaway unprivileged sshd on the host (`127.0.0.1:2299`, reached as `10.0.2.2`, its own host key, AuthorizedKeysFile, `AcceptEnv GHT_TAB_ID`, `SetEnv TMUX_TMPDIR`).

| Case | Result |
|---|---|
| Server-side drop | Tab ended 51 ms after the drop, back by itself 3.07 s later, same tab id; same tmux session (`#S` and `session_created` unchanged, state variable kept) |
| Restore after the service is destroyed | Restored tab ran ssh and reattached the original tmux session |
| Sign-in failure (key the server rejects) | "Sign-in failed · not retrying automatically"; one connection in the sshd log over 60 s |
| ci.yml class list | Passed (the two SFTP-fixture classes need `scripts/test-sftp-server.py` running, as in CI) |

On OpenSSH 10.2, killing the listener's direct children only kills the `sshd-session [priv]` monitor; the user process keeps the socket. Dropping a connection needs both levels: `kill -9 $(pgrep -P $P) $(pgrep -P $(pgrep -P $P))` with `P` = the test sshd's pid.

## Follow-up review (2026-12-11)

Three gaps found in a review of 0.7.3's reconnect code, fixed together:

- **Long outages kept the phone awake every 30 s forever.** A scheduled retry holds the CPU wake lock, so a server down overnight meant a wake-up every 30 s all night. After 10 failed tries in one outage the interval is now 60 s (`AutoReconnect.SLOW_RETRY_INTERVAL_MS`, `SLOW_AFTER_ATTEMPTS`), still within "every minute or 30 seconds". A drop from a working connection still retries after 3 s.
- **A restarted live tab inherited the last outage's try count.** The count is kept after a successful reconnect and only reset by the next drop of a working connection. Restarting a live tab (Restart, or the automatic restart after a network switch) whose new process then failed showed "Still disconnected · 6 tries" for its first failure. `restartSession` now clears the count when the tab was live.
- **Restored history could pause a restored tab as a sign-in failure.** On a tab restored after Android ended the app, the saved history sits above the `session restored (best-effort history …)` marker. If the first attempt's ssh exited 255 without printing anything, the last saved line was within the last four lines that classification reads, so an agent conversation showing `Permission denied (publickey)` paused the tab. Classification now reads only the text below the last restore marker (`AutoReconnect.ownOutput`).

Evidence: `AutoReconnectTest` 11 tests (3 new) pass on the JVM; the restored-history test fails against the old classification. `AutoReconnectUiTest.aLongOutageSlowsDownAndARestartedLiveTabCountsAfresh` is new and runs in CI's emulator suite.

## Deployment of 0.7.4 (2026-12-13)

- PR #24 merged as `188842f`; version bump `44d7a98` (versionCode 38), tag `v0.7.4`; signed release run 49060826614 passed, including the signed upgrade from the live 0.7.3 APK.
- APK sha256 `de732b3fdcd6a45a4279ea109fa6a14f23fa1551b6a6528487a46cf9cc86509a`, signer `CE:EE:0B:98…DC:14:20`. Live at `https://dl.ght.network/apps/pocketshell/0.7.4-de732b3fdcd6/pocketshell-0.7.4.apk` (exact-path exception in gh-cloud-01 `/etc/caddy/Caddyfile`, pre-change copy `Caddyfile.before-pocketshell-0.7.4-*`), `pocketshell-latest.json`, `/pocketshell.apk` and the GitHub release (Latest) updated; `scripts/verify-deploy.sh v0.7.4` reports the live download matches the release.
- Not run: the extended real-SSH pass on the agent-prod emulator that 0.7.3 had. The three fixes are covered by `AutoReconnectTest` and `AutoReconnectUiTest` in CI.
