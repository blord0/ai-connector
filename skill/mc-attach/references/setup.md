# Setup: Attaching and Detaching

## Attaching

1. Find out the server folder. If `~/.claude/mc-attach/<name>/config.json` already exists, reuse it and skip step 3.
2. Ask in one question call: which in-game account (if any) belongs to the user this session (ask every session, even when a config exists; this only identifies the `[OWNER]` account, not their preferred name); whether to post to Discord (token file path and channel id). Auto-op and backups are off unless asked for.
3. `init --dir <folder> --java "<full java command>" [--trigger WORD] [--token-file P --channel ID]`.
   Get the java command from the running process (Windows: `Get-CimInstance Win32_Process -Filter "Name='java.exe'"`, Linux/macOS: `ps -eo args | grep [j]ava`) or from the user's start script. RCON must be on; if it is not, ask before editing `server.properties`.

   **Remote server** (it must run the AI Connector plugin, from https://github.com/blord0/ai-connector): `init --connection <connection.json> [--host ADDRESS]` instead. No RCON, log or folder access is needed. The user makes the file by typing `aiconnector add <name>` in the server console; it cannot be done through the connection. `connection.json` gives full console access: never print it or its token. If the certificate does not match, stop and tell the user; never work around it.
4. Always, also with an existing config: If online-mode is off, `attach` and `watch` refuse to start. Warn the user in the terminal that anyone can join as anyone (including `[OWNER]`, which carries terminal-equivalent authority, as well as OPs and bypass players), ask whether to continue, and wait. Only after a yes **in this session** add `--offline-mode-confirmed` to both. Mention that a proxy such as Velocity also shows as offline mode. Never add the flag yourself.
   Also every session, in the same message: tell the user that players with `ai.bypass` (OPs have it too) can ask you for anything, and that you will then run console commands for them without checking their other permissions, including restarts and plugin changes. Ask whether they allow that this session. Only after a yes **in this session** carry out `[BYPASS]` requests that way. Without it, check `[BYPASS]` players like everyone else using `--ignore-bypass` (`can UUID --ignore-bypass`, `rcon --for UUID --ignore-bypass`). If a command is blocked by your own permission settings anyway, tell the player and do not look for a way around it.
   Never print a connection file.
   Then `status`. Start the server with `start` only if the user wants it running.
5. Run `attach --from-now` to tell everyone in chat that you are attached and start reading from now (omit `--from-now` only if the user explicitly asks to process unread chat from an earlier session; never treat pre-attach messages as live confirmations, and confirm with the owner before acting on stale backlog requests). Do this every time you attach, once, right before the first listener (not when only restarting the listener). If it fails, you are not attached: fix that first.
   Start the listener in the background: `watch --owner <UUID from step 2/players>` (leave `--owner` out if they gave none; see the owner identification rule in `SKILL.md`). Use the same `--owner` and `--offline-mode-confirmed` every time you restart the listener this session.
   If Discord posting is set up or wanted, or if you run under an automated permission check (such as auto mode), warn the user while attaching that your client's permission settings may still block chat-triggered actions (such as Discord posts or edits outside the workspace). They can approve blocked actions in the terminal, switch modes, or add their own permission rules in their settings before they are needed.
6. Save the user's rules to memory, but not who they are in game.

## Detaching

Stop the listener, run `detach` (pass `--quiet` if you already announced detaching in chat), create `stop-autoop` / `stop-backup` in the state folder (`~/.claude/mc-attach/<name>/`, or `$MC_ATTACH_HOME/<name>/`) to end those jobs, and stop the server (`stop`) only if asked. Check that no `mc.py` processes remain, and leave other java processes (IDE, Gradle) alone. Finish with what is still running and what is unfinished.
