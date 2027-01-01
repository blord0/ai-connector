# AI Connector
Hello, I wanted an AI to be able to mess with Minecraft servers that aren't on my PC. This is a Paper plugin that opens a port, so an AI can run commands and read chat on any server. I made it for claude with a skill called `mc-attach`, but any AI should work if it has something that can send the [requests](#requests) below

It's made for Paper 26.3 and needs Java 25. Other versions aren't tested

## Setup

The skill is in [`skill/mc-attach`](skill/mc-attach), copy that folder into `~/.claude/skills/` to use it. It works on Windows, Linux and Mac (it needs Python 3, `python3` instead of `python` on Linux/Mac). Keep it the same version as the plugin, since they change together

To set it up, put the jar in `plugins` and start the server. Then type `aiconnector add <name>` in the server console, which makes a `<name>.json` and tells you where it is. Move that to the PC the AI runs on (privately) and delete it from the server. With `mc-attach` you then use it with `python -I mc.py <server> init --connection <name>.json`. `mc-attach` asks who you are in game each time, so nobody else can pretend to be you, and warns you if `online-mode` is off. Other AIs have to do that themselves

It only listens on the server's own machine by default, so use an SSH tunnel to reach it (`ssh -L 25580:127.0.0.1:25580 you@server`). If you'd rather open it up, set `bind` to `0.0.0.0` and `public-host` to your server's address in `config.yml` before adding people, then open the port (`port`, default `25580`) in your firewall

If another plugin also uses `jdk.httpserver` and loads first, add `-Dsun.net.httpserver.maxReqTime=120 -Djdk.httpserver.maxConnections=128 -Dsun.net.httpserver.nodelay=true` to your JVM flags so those HTTP server settings apply

## Security

**Anyone with one of those files can do whatever that AI can (with `elevated`, any command on your server), so treat it like a password.** Give everyone their own, so if one leaks you can just do `aiconnector remove <name>` and the rest keep working. `aiconnector list` shows who has one (players with `ai.list`, RCON, and elevated AIs can run `/aiconnector list` too). All other `aiconnector` commands only work if you type them in the actual console, so players, RCON, other plugins and people who are connected can't make more. Tokens are only saved as hashes, but the `.json` has the real one, so don't leave it on the server

If an AI is acting up, `aiconnector disable <name>` turns it off without deleting its token. It stops getting chat and its commands get refused, until you do `aiconnector enable <name>` or restart the server. Chat from while it was off isn't sent to it later. Tab complete only shows the AIs that are connected right now

`aiconnector edit <name> color <color>` changes the color of its name in chat (`gold`, `dark_red`, `#ff8800`, or `#ff8800-#8800ff` for a gradient, it's `aqua` to start with, but `chat`, `claude` and `gemini` start with their own colors), and `aiconnector edit <name> name <new name>` renames it without making a new token. AIs can also change their own color, but not anyone else's

Every AI is `restricted` by default, so it can only do what a normal player could (non OP and only default permissions). It can chat, and run commands for a player who asked it, (Needs confirmation via a `[Run]` button in chat). So talking to the AI isn't a yes for whatever it wants to do as you, and it can't `/tp` or `/give` even for an OP. It also can't run console commands, read files, download regions or keep chunks loaded

Plugin commands are a bit of a guess, since a plugin can check whatever it wants once it runs. So it only says yes when every permission that fits the command is one everyone has, and never for OPs. Minecraft's own commands are a no if any part of them has a check of its own (like `random reset`). That means some commands normal players can use still get refused, but that's better than the other way round. See [Permissions.java](src/main/java/xyz/blord/connector/Permissions.java) if you want to change how

Each AI can only have one question open per player at a time, so it can't flood their chat. Bedrock players can't click `[Run]` though, so a restricted AI can't run anything for them

`aiconnector edit <name> mode elevated` gives it full access again (everything below), and `aiconnector edit <name> mode restricted` takes it away. It's saved as `mode` in `tokens.json` and works straight away, so anything it was still doing that it's not allowed to anymore (like an upload or loaded chunks) gets stopped

`aiconnector reload` reloads `tokens.json` and `config.yml` from disk without dropping connected AIs (if a file is broken, it reports the error and keeps the current settings). Changes to `bind`, `port`, or TLS certificates still need a full server restart. Requests that are already running (like an upload) finish with the old settings

All of that is kept in `plugins/AIConnector`, with the `.json`s in `connections`. So anyone who can upload files to your server can add themselves, but they could also just upload a plugin that gives them OP. The key for the encryption is in there too, so someone who can only read your files (like from a backup) could copy a `.json` you left there, or pretend to be your server if they can get in between

Everything sent is encrypted. The `.json` has the server's fingerprint, so the AI's side can check it's talking to the right server before sending the token (`mc-attach` does). Wrong tokens get logged. Every command gets put in the server log, with whose token it was and the address it came from

You can also pick who's allowed to connect with `allowed-ips`. If the port is open to the internet, someone could still fill up all the connections so the AI can't get in, so block everyone else in your firewall if you can

## Permissions

`ai.talk` is for who can talk to the AI, anyone without it gets ignored. Everyone has it by default, unless you have a permission manager (LuckPerms, etc), then you have to give it out yourself

`ai.bypass` lets people ask for anything without their permissions being checked, including restarting the server or changing its plugins. The AI should still say no to stupid stuff, like a billion tnt minecarts, but that's up to the AI. With `mc-attach`, if it was started in a plugin's folder they can also ask for changes to that plugin.

`ai.list` lets players run `/aiconnector list` to see the configured AIs, their wakeup phrases, modes, and active status. OPs have all of these (`ai.*`) unless you set one to `false` for them, a permission has `default: false`, or LuckPerms has `enable-ops: false`, so be careful who you OP

With `mc-attach`, the AI asks you at the start of each session if it's allowed to do stuff for `ai.bypass` players. If you run claude in auto mode, that can still get blocked sometimes (opping people mostly), since auto mode decides by itself. If you want it to always work, add an allow rule for `mc.py` on your server (like `Bash(python -I "<skill dir>/scripts/mc.py" myserver *)`) and run in normal mode, or in `dontAsk` mode so it can only do what you allowed. Don't use `--dangerously-skip-permissions`, anyone in chat could then try to trick it into running stuff on your PC

Without `ai.bypass`, the AI shouldn't do anything for someone that they couldn't do themselves. So if someone asks for the seed and doesn't have `minecraft.command.seed` (or OP), it should say no. The AI asks the plugin to check, using their UUID, so Bedrock players work too. Plugin commands can't really be checked from outside, so with `elevated` those just run as the player (unless they have `ai.bypass`) and the plugin checks them like normal. The AI can't see what it replied though, and it only does that for someone who talked to it in the last 10 minutes. See [Permissions.java](src/main/java/xyz/blord/connector/Permissions.java) if you want to change how

When a plugin replaces one of Minecraft's commands (Essentials does this with `/give`, `/tp`, `/time` and loads more), having the permission for either one is enough, so `essentials.give` or `minecraft.command.give` both work. The AI also uses the `minecraft:` ones (`minecraft:give`) since some of the replaced ones are broken on 26.3

## What else it does

The AI can download region files for backups and to check what it built. Set `allow-region-download` to `false` if you don't want that. See [ConnectorPlugin.java](src/main/java/xyz/blord/connector/ConnectorPlugin.java) for where it looks for them

Set `public-replies` to `true` to have everyone see every message from an AI, also ones it meant for one player. Run/Cancel questions for restricted AIs still only go to the player they're for.

It can also list and read server files, edit plugin and server configs (`plugins/<plugin>/...`, `config/...` and the usual server `.yml`s, see [ServerFiles.java](src/main/java/xyz/blord/connector/ServerFiles.java) for the full list), and update plugins by putting the new `.jar` in `plugins/update/`, so Paper swaps it in on the next restart (it can't add new plugins that way). It can't touch `plugins/AIConnector` or `server.properties` (if yours has another name with `--config`, that one isn't blocked), or write `.jar`s anywhere else. Still, it can read other plugins' secrets and an uploaded jar can do anything, so set `allow-file-access` to `false` in `config.yml` if you don't want that. If you're updating from an older version it stays off until you add `allow-file-access: true`

Uploads have to finish within 2 minutes, so a really big jar on slow internet won't make it

Chat that a player didn't actually type, like from `/sudo`, gets caught and the AI only gets told that it happened, so nobody can be made to ask it for stuff. A plugin that really wants to fake chat could still get around this

Chat sent while the AI isn't listening is kept (the last 2000 messages), so it can catch up later. It's lost if the server restarts though, but the AI's side can tell that something might be missing

You can have multiple AIs attached at once, just give each one its own token. Each one has its own wakeup phrase, so you can say "claude do this" to one and "chat do that" to another. Set it with `aiconnector add <name> <phrase>` or change it later with `aiconnector phrase <name> <phrase>` (it's the name if you don't pick one). If a message has more than one phrase it goes to whoever's came first, so "claude, tell me in chat when you're done" only goes to claude

They take turns running commands and share the same 30ms per tick, so more AIs doesn't mean more lag. Elevated AIs can also broadcast important notices (like an upcoming restart or maintenance) to all other elevated and restricted AIs, or to one named AI, without putting it in player chat. Otherwise they don't coordinate builds on their own, so don't let two build in the same spot

It can stop the server but not start it, since the plugin isn't running when the server is off. `/restart` should work if you set `restart-script` in `spigot.yml`, but I haven't tested that

If you use a server host, whether it comes back after a `/stop` depends on their panel, since the panel only knows for sure what you want if you use its own stop/restart buttons. Some start it again whenever it goes off, others (like Pterodactyl by default) leave it off unless it crashed. `/restart` often doesn't work properly there, since it starts a new server that the panel doesn't know about. So try a `/stop` once while you can get to the panel, before letting the AI do it

## Making your own client

<details id="requests">
  <summary>Requests, if you want to use another AI or make your own client</summary>

Send `Authorization: Bearer <token>` with all of them. Handled in [ConnectorServer.java](src/main/java/xyz/blord/connector/ConnectorServer.java)

| Request | What it does |
|---|---|
| `GET /v1/status` | Version, TPS, who's online and your token's `mode` |
| `POST /v1/command` with `{"command": "..."}` | Runs a command and sends back what it said |
| `POST /v1/command` with `{"command": "...", "for": "uuid"}` | Same, but only if that player could run it themselves (or has `ai.bypass`, unless `"ignoreBypass": true`). `asPlayer` says if it was run as them. A restricted token only asks the player (`Asked the player to confirm...`), and it runs if they click `[Run]` |
| `POST /v1/command` with `{"commands": ["...", "..."]}` | Runs a lot of commands at once, which is way faster (also supports `"for": "uuid"` and `"ignoreBypass": true`; then it stops at the first refused command, which answers `null`). If you get less answers than commands, the rest didn't run |
| `POST /v1/say` with `{"text": "...", "to": "uuid", "color": "gray"}` | Shows a chat message with your token's name in front. Leave out `to` to tell everyone |
| `POST /v1/broadcast` with `{"text": "...", "to": "agent"}` | Elevated only. Sends an info notice to all other attached AIs (elevated and restricted), or one token if `to` is set, and returns who is currently active in `recipients` |
| `POST /v1/color` with `{"color": "#ff8800-#8800ff"}` | Changes the color of your own name in chat, to the same colors as `aiconnector edit` takes |
| `POST /v1/can` with `{"player": "uuid", "nodes": [], "commands": []}` | Checks what a player is allowed to do (up to 200 things; optional `"ignoreBypass": true`). Commands are `yes`, `no` or `as-player` |
| `POST /v1/load` with `{"x0": 0, "z0": 0, "x1": 99, "z1": 99}` | Keeps an area loaded (up to 4096 chunks per token; optional `"world"`, default `minecraft:overworld`) and sends back its `id`. Let go after 30 minutes without commands |
| `POST /v1/loaded` with `{"id": "..."}` | How much of that area is loaded so far |
| `POST /v1/unload` with `{"id": "..."}` | Lets go of that area |
| `POST /v1/detach` | Marks your token inactive right away and wakes any waiting `/v1/events` poll |
| `GET /v1/events?after=0&session=...&wait=25` | Chat, broadcasts, joins and leaves after that id (`-1` for only new ones; optional `addressed=1` to wait only for events addressed to you or broadcasts for you). `forced` is chat that a command or plugin made a player say, which comes without its text. `broadcast` is an info notice from an elevated AI (`from` is its token name; `to` is `null` for all other agents or one token name). `to` is the name of the token that the message is for. `disabled` says if you were turned off in the console (everything else then gets a 403). `stopping` says the server is shutting down, which is also sent to ones that are turned off |
| `GET /v1/region?kind=region&x=0&z=0` | Downloads a `region`, `entities` or `poi` file. `world` picks the world, and `big=1` gets a chunk that was too big for its region (`.mcc`) |
| `GET /v1/files?path=...` | Lists a directory inside the server folder (omit `path` for the root). `plugins/AIConnector` and `server.properties` are omitted |
| `GET /v1/file?path=...` | Downloads a file (up to 50 MB, with `X-SHA256`). `plugins/AIConnector` and `server.properties` are blocked, and so are `.mca`/`.mcc` files if `allow-region-download` is off |
| `PUT /v1/file?path=...` | Writes a config/data file, or a plugin jar to `plugins/update/<name>.jar` (up to 100 MB, optional `X-SHA256` check). For a jar it sends back its `plugin` name and whether that one is `installed` |

Restricted tokens get a 403 for `load`, `region`, `files`, `file` and `broadcast`, and `command` without `for` is refused

</details>

## Building

To build it yourself, run `./gradlew build` and the jar will be in `build/libs`

## License

Licensed under [GPL v3](LICENSE)
