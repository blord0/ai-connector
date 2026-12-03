# Working on the world

- Do not poll `list`, `tps` or `execute if loaded` in tight loops.
- `/fill` takes at most 32768 blocks and `forceload add` at most 256 chunks. Use `Server.fill`, `Server.load` and `Server.unload`:

```python
import sys; sys.path.insert(0, r'<skill dir>/scripts')
from mc import open_server, blocks, columns
sv = open_server('<name>')
world = 'minecraft:overworld'  # or 'minecraft:the_nether', 'minecraft:the_end', 'ns:key'
boxes = sv.load(x0, z0, x1, z1, world=world)
errors = sv.fill((x0, y0, z0), (x1, y1, z1), 'minecraft:stone', world=world)
sv.unload(boxes)
```

- Many commands: use `sv.cmds([...])` (or `sv.cmds_for(uuid, [...])` when running as a player), never a loop of `sv.cmd()`. On a remote server it is about 30 times faster, and the plugin limits it so the server stays playable.
- Pause between large batches; millions of block changes at once drop TPS to under 1.
- Check the ground height and look for existing builds before placing or clearing anything.
- Do not report a build as done from the script finishing. Count failed commands, then verify blocks, preferably by reading saved chunks with `sv.chunk(cx, cz, world=...)` (or `blocks(sv, a, b, world=...)`) and `columns` after `sv.save()`. If `sv.save()` returns `False` (always on a remote server), it is not certain that everything was on disk, so say so if a check fails or matters (this costs a local server nothing; on a remote one it downloads the region file). Say what was not checked.
- Multi-world notes: `Server.fill(..., world=...)`, `Server.load(..., world=...)`, `Server.save(..., world=...)`, `RemoteServer.load(..., world=...)`, `copy_region(..., world=...)`, `chunk(cx, cz, world=...)`, `Server.region_dir(..., world=...)`, and `blocks(sv, a, b, world=...)` all take an optional `world='minecraft:overworld'` (for example `'minecraft:the_nether'`, `'minecraft:the_end'`, or a custom `'ns:key'`; `Server.save()` defaults to `world=None`, watching all dimension folders). On a remote server, never use `forceload` for builds — use `sv.load` and `sv.unload` (areas expire after 30 minutes without commands), and ask before building where another agent is working.
- Sign text: current versions take plain strings, `{front_text:{messages:["Line 1","Line 2","",""]}}`. Block and gamerule names change between versions; read error replies. Since 26.3 gamerules have new names (`minecraft:keep_inventory`) and are set per dimension: `execute in minecraft:the_nether run gamerule ...` for each one the player means.
- Before regenerating region files, back them up and confirm they hold no player builds.
