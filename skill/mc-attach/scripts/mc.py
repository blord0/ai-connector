"""Attach to a Minecraft server: a local one over RCON and its log, or a remote one that runs the AI Connector plugin.

Usage: python -I mc.py <name> <command> [args]      (python3 on Linux/macOS)
  init --dir DIR [--java "full java command"] [--trigger WORD]
       [--token-file PATH --channel ID]
  init --connection connection.json [--host ADDRESS]      remote server; its wake-up phrase is set in the server console
  attach [--from-now]         tells everyone in chat who is attached and what to say
  detach [--quiet]            tells everyone in chat you detached and marks you inactive on the server
  status
  rcon [--for UUID] [--ignore-bypass] "cmd" ["cmd" ...]     --for: only runs what that player could run themselves
  can UUID [--node NODE ...] [--command "cmd" ...] [--ignore-bypass]   exit code 0 = yes to everything, 3 = no, 5 = only as the player
  say "text" [--to PLAYER]   prints "sent", or NOT SENT and exit code 1
  broadcast "text" [--to AGENT]   tell other attached AIs important info (elevated remote only)
  block X Y Z [X2 Y2 Z2]      what block is there (overworld, as of a save it makes first); a box gives counts
  discord "text"
  players                     who is online, with their UUIDs (remote only)
  watch [--owner UUID ...] [--offline-mode-confirmed]   waits for a chat message with the trigger word, prints it, exits
                              --owner is never saved: the user names themselves in the terminal each session
  start | stop | restart [--reason TEXT]
  autoop                      ops every joiner; only on explicit request in the terminal
  backup X0 Z0 X1 Z1 [--every MINUTES] [--keep N]
  ls [PATH]                   list files in the server directory
  read PATH [--out FILE]      read a server file (prints to stdout, or saves to --out)
  write PATH LOCAL_FILE       write a config/data file on the server (no jars)
  upload-plugin LOCAL_JAR [--name NAME]   update an installed plugin through plugins/update/

Per-server config and state live in ~/.claude/mc-attach/<name>/ (override with MC_ATTACH_HOME).
The RCON password is read from server.properties and the Discord token from its file; neither is printed.

Build scripts can reuse the helpers:  sys.path.insert(0, <this folder>); from mc import open_server, columns
"""
import argparse, hashlib, hmac, http.client, json, os, re, socket, ssl, struct, sys, time

HOME = os.environ.get('MC_ATTACH_HOME') or os.path.join(os.path.expanduser('~'), '.claude', 'mc-attach')
CHAT = re.compile(r'^\[(\d\d:\d\d:\d\d)\] \[Async Chat Thread[^\]]*\]: (?:\[Not Secure\] )?<([^<>]{1,32})> (.*)$')
STARTED = re.compile(rb'(?m)^\[\d\d:\d\d:\d\d\] \[Server thread/INFO\]: Starting minecraft server version')
OFFLINE = re.compile(rb'(?m)^\[\d\d:\d\d:\d\d\] \[Server thread/WARN\]: \*\*\*\* SERVER IS RUNNING IN OFFLINE/INSECURE MODE')
CHAT_THREAD = re.compile(r'^\[\d\d:\d\d:\d\d\] \[Async Chat Thread[^\]]*\]: ')
NAME = re.compile(r'^[^\s@"\'\\<>,]{1,32}$')          # Bedrock names can have dots and more
UUID = re.compile(r'^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$', re.I)
_PROP_ESCAPES = {'t': '\t', 'n': '\n', 'r': '\r', 'f': '\f'}


def _unescape_prop(s):
    def sub(m):
        c = m.group(1)
        if c in _PROP_ESCAPES:
            return _PROP_ESCAPES[c]
        if c.startswith('u') and len(c) == 5:
            try:
                return chr(int(c[1:], 16))
            except ValueError:
                return c
        return c
    return re.sub(r'\\(u[0-9a-fA-F]{4}|.)', sub, s)


def write_json(path, value):
    tmp = f'{path}.{os.getpid()}.tmp'
    try:
        # only for this user, because connection.json has the token
        with open(tmp, 'w', encoding='utf-8', opener=lambda p, flags: os.open(p, flags, 0o600)) as f:
            json.dump(value, f, indent=2)
        for i in range(5):
            try:
                os.replace(tmp, path)
                return
            except PermissionError:                       # Windows: someone is reading it
                time.sleep(0.2)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def read_json(path):
    """The saved value, or None. A broken file is reported, because messages may have been missed."""
    if not os.path.exists(path):
        return None
    try:
        with open(path, encoding='utf-8') as f:
            value = json.load(f)
        if isinstance(value, dict):
            return value
    except ValueError:
        pass
    print(f'WARNING: {os.path.basename(path)} was broken, starting from now. Messages may have been missed.')
    return None


# ---------------------------------------------------------------- RCON
def _send(sock, rid, typ, body):
    data = struct.pack('<ii', rid, typ) + body.encode('utf-8') + b'\x00\x00'
    sock.sendall(struct.pack('<i', len(data)) + data)


def _recv(sock):
    def rd(n):
        b = b''
        while len(b) < n:
            c = sock.recv(n - len(b))
            if not c:
                raise EOFError('rcon closed')
            b += c
        return b
    d = rd(struct.unpack('<i', rd(4))[0])
    rid, typ = struct.unpack('<ii', d[:8])
    return rid, typ, d[8:-2].decode('utf-8', 'replace')


def _validate_world(world):
    if not (isinstance(world, str) and re.fullmatch(r'[a-z0-9_.-]+:[a-z0-9_/.-]+', world)):
        raise ValueError(f'invalid world: {world!r}')
    _, _, key = world.partition(':')
    if any(seg in ('', '.', '..') for seg in key.split('/')):
        raise ValueError(f'invalid world: {world!r}')
    return world


MAX_FILE_WRITE = 100 * 1024 * 1024

_WRITABLE_ROOT_FILES = {
    'bukkit.yml', 'spigot.yml', 'paper.yml', 'purpur.yml', 'pufferfish.yml',
    'commands.yml', 'permissions.yml', 'help.yml',
}


def _parse_relpath(raw, allow_empty=False):
    if not raw:
        if allow_empty:
            return []
        raise ValueError('missing path')
    if any(c in raw for c in '\0\\:\u2028\u2029') or any(ord(c) < 32 or 127 <= ord(c) < 160 for c in raw):
        raise ValueError(f'invalid path: {raw!r}')
    if raw.startswith('/'):
        raise ValueError('path must be relative')
    trimmed = raw[:-1] if allow_empty and raw.endswith('/') else raw
    if not trimmed:
        if allow_empty:
            return []
        raise ValueError(f'invalid path: {raw!r}')
    parts = trimmed.split('/')
    # Windows drops trailing dots and spaces, so "update." would be "update"
    if any(p == '' or p.endswith(('.', ' ')) for p in parts):
        raise ValueError(f'invalid path: {raw!r}')
    return parts


def _is_blocked_relpath(parts):
    if len(parts) == 1 and parts[0].lower() == 'server.properties':
        return True
    return len(parts) >= 2 and parts[0].lower() == 'plugins' and parts[1].lower() == 'aiconnector'


def _is_writable_relpath(parts):
    # case sensitive, since a differently cased name is another file on Linux
    if not parts:
        return False
    top = parts[0]
    if len(parts) == 1:
        return top in _WRITABLE_ROOT_FILES or (top.startswith('paper-') and top.endswith('.yml') and len(top) > len('paper-.yml'))
    jar = parts[-1].lower().endswith('.jar')
    if top == 'config':
        return not jar
    if top != 'plugins' or len(parts) < 3:
        return False
    sub = parts[1]
    if sub.startswith('.') or sub.lower() == 'aiconnector':
        return False
    if sub.lower() == 'update':
        return sub == 'update' and len(parts) == 3 and parts[2].endswith('.jar') and len(parts[2]) > 4
    return not jar


class RconError(OSError):
    """RCON is disabled or authentication failed."""


class Server:
    def __init__(self, name, cfg=None):
        if not re.fullmatch(r'[A-Za-z0-9_-]+', name):
            raise SystemExit('server name: letters, digits, - and _ only')
        self.name = name
        self.state = os.path.join(HOME, name)
        if cfg is None:
            path = os.path.join(self.state, 'config.json')
            if not os.path.exists(path):
                raise SystemExit(f'no config for "{name}", run: mc.py {name} init --dir <server folder>')
            with open(path, encoding='utf-8') as f:
                cfg = json.load(f)
        self.cfg = cfg
        self.dir = self.cfg.get('dir')
        self.log = os.path.join(self.dir, 'logs', 'latest.log') if self.dir else None
        self.owners = set()
        self.offline_confirmed = False
        self._kept = []
        self._sock = None
        self._id = 10

    def online_mode(self):
        if self.props().get('online-mode') != 'true':
            return False
        import gzip, zlib
        # the file may have been changed after the start, so look at what the running server said
        for path in [self.log, *rolled_logs(self)]:
            try:
                with (gzip.open if path.endswith('.gz') else open)(path, 'rb') as f:
                    data = f.read()
            except (OSError, EOFError, zlib.error):
                continue
            if OFFLINE.search(data):
                return False
            if STARTED.search(data):
                break                                 # the whole run has been looked at
        return True

    def check_online_mode(self, online=None):
        """Stops, unless names can be trusted or the user said in the terminal that it is fine."""
        if not (self.online_mode() if online is None else online) and not self.offline_confirmed:
            print('NOT LISTENING: online-mode is off, so anyone can join as anyone, including the owner and OPs. '
                  'Warn the user in the terminal, and only continue after they confirm (--offline-mode-confirmed).')
            sys.exit(4)

    def props(self):
        with open(os.path.join(self.dir, 'server.properties'), encoding='latin-1') as f:
            lines = f.read().splitlines()
        out, i = {}, 0
        while i < len(lines):
            line = lines[i].lstrip(' \t\f')
            i += 1
            if not line or line[0] in '#!':
                continue
            while i < len(lines):
                slashes = len(line) - len(line.rstrip('\\'))
                if slashes % 2 == 0:
                    break
                line = line[:-1] + lines[i].lstrip(' \t\f')
                i += 1
            m = re.match(r'^((?:\\.|[^=:\s])+)\s*(?:[=:]\s*|\s+)(.*)$', line)
            if m:
                out[_unescape_prop(m.group(1))] = _unescape_prop(m.group(2))
            else:
                m2 = re.match(r'^((?:\\.|[^=:\s])+)\s*[=:]?\s*$', line)
                if m2:
                    out[_unescape_prop(m2.group(1))] = ''
        return out

    def connect(self, timeout=60):
        p = self.props()
        if p.get('enable-rcon') != 'true' or not p.get('rcon.password'):
            raise RconError('RCON is off: set enable-rcon=true and rcon.password in server.properties, then restart')
        s = socket.create_connection(('127.0.0.1', int(p.get('rcon.port') or 25575)), timeout=timeout)
        try:
            _send(s, 1, 3, p['rcon.password'])
            if _recv(s)[0] == -1:
                raise RconError('RCON auth failed')
        except BaseException:
            s.close()
            raise
        self._sock = s

    def close(self):
        if self._sock:
            self._sock.close()
            self._sock = None

    def cmd(self, command, timeout=60):
        if len(command.encode()) > 1400:
            raise ValueError('command too long for RCON (1400 bytes at most)')
        if not self._sock:
            self.connect(timeout)
        try:
            return re.sub('\u00a7.', '', self._reply(command))
        except BaseException:
            self.close()                              # a late answer must not be taken for the next one
            raise

    def _reply(self, command):
        self._id += 1
        rid = self._id
        _send(self._sock, rid, 2, command)
        got, _, text = _recv(self._sock)
        if got != rid:
            raise OSError('RCON answered a different command')
        if len(text.encode('utf-16-le', 'replace')) // 2 < 4096:      # counted the way the server does
            return text
        # long answers come in pieces; the answer to a second packet marks the end
        self._id += 1
        _send(self._sock, self._id, 100, '')
        while True:
            got, _, more = _recv(self._sock)
            if got == self._id:
                return text
            if got != rid:
                raise OSError('RCON answered a different command')
            text += more

    def cmds(self, commands):
        """Runs many commands and returns their replies. Much faster than cmd() on a remote server."""
        out = []
        commands = list(commands)
        for i, c in enumerate(commands):
            try:
                out.append(self.cmd(c))
            except RconError as e:
                raise RconError(f'{e} ({len(out)} of {len(commands)} commands ran, the next one may have)' if out else str(e)) from e
            except (OSError, EOFError, SystemExit) as e:
                raise OSError(f'{e} ({len(out)} of {len(commands)} commands ran, the next one may have)') from e
            if i % 40 == 39:
                time.sleep(0.5)
        return out

    def agent(self):
        """The name shown in chat. On a remote server it is the name of the token, so agents can be told apart."""
        return 'Claude'

    def trigger(self):
        return (self.cfg.get('trigger') or self.agent()).lower()

    def asked(self, text):
        """Whether the trigger is said as its own word: "bob" is not in "bobby" or "bob-2"."""
        return re.search(r'(?<!\w)(?<!\w-)' + re.escape(self.trigger()) + r'(?!\w|-\w)', text.lower()) is not None

    def say(self, text, to='@a', color='white'):
        parts = [{'text': f'[{self.agent()}] ', 'color': 'aqua'}, {'text': text, 'color': color}]
        if UUID.fullmatch(to):
            # tellraw only takes player selectors, and a UUID counts as any entity, so it would be refused.
            # execute as an offline UUID silently does nothing, so check first
            if not self.cmd(f'execute if entity {to}').startswith('Test passed'):
                return 'that player is not online'
            return self.cmd(f'execute as {to} run minecraft:tellraw @s {json.dumps(parts, ensure_ascii=False)}')
        if not (re.fullmatch(r'@(?:a|p|r|s)', to) or NAME.fullmatch(to)):
            raise ValueError(f'invalid say target: {to!r}')
        return self.cmd(f'minecraft:tellraw {to} {json.dumps(parts, ensure_ascii=False)}')

    # fills: 32768 blocks per command; forceload: 256 chunks per call
    def fill(self, a, b, block, replace=None, world='minecraft:overworld'):
        """Fills the box a..b, split into legal pieces. Returns the replies that were errors."""
        _validate_world(world)
        lo = [min(i, j) for i, j in zip(a, b)]
        hi = [max(i, j) for i, j in zip(a, b)]
        wx, wy = hi[0] - lo[0] + 1, hi[1] - lo[1] + 1
        if wx * wy > 32768:                           # one slice is already too big, so cut the longer side
            k = 0 if wx >= wy else 1
            mid = (lo[k] + hi[k]) // 2
            first, second = list(hi), list(lo)
            first[k], second[k] = mid, mid + 1
            return self.fill(lo, first, block, replace, world=world) + self.fill(second, hi, block, replace, world=world)
        step = 32768 // (wx * wy)
        extra = f' replace {replace}' if replace else ''
        prefix = f'execute in {world} run ' if world != 'minecraft:overworld' else ''
        replies = self.cmds([f'{prefix}fill {lo[0]} {lo[1]} {z} {hi[0]} {hi[1]} {min(z + step - 1, hi[2])} {block}{extra}'
                             for z in range(lo[2], hi[2] + 1, step)])
        return [r for r in replies if 'Successfully' not in r and 'No blocks' not in r]

    def load(self, x0, z0, x1, z1, wait=120, world='minecraft:overworld'):
        """Force-loads the block area in legal boxes and waits for it. Returns the boxes for unload()."""
        _validate_world(world)
        prefix = f'execute in {world} run ' if world != 'minecraft:overworld' else ''
        x0, x1, z0, z1 = min(x0, x1), max(x0, x1), min(z0, z1), max(z0, z1)
        chunks = lambda box: {(x, z) for x in range(box[0] >> 4, (box[2] >> 4) + 1) for z in range(box[1] >> 4, (box[3] >> 4) + 1)}
        now = {(int(a), int(b)) for a, b in re.findall(r'\[(-?\d+), (-?\d+)\]', self.cmd(f'{prefix}forceload query'))}
        ours = set().union(*(chunks(b) for (w, b), _ in self._kept if w == world))
        before = (now - ours).union(*(kept for (w, _), kept in self._kept if w == world))      # not loaded by us
        boxes = [(x, z, min(x + 191, x1), min(z + 191, z1))
                 for x in range(x0, x1 + 1, 192) for z in range(z0, z1 + 1, 192)]
        tokens = boxes if world == 'minecraft:overworld' else [(world, b) for b in boxes]
        for b in boxes:
            self._kept.append(((world, b), before & chunks(b)))
        try:
            for b in boxes:
                self.cmd(f'{prefix}forceload add %d %d %d %d' % b)
            end = time.time() + wait
            if_loaded = f'execute in {world} if loaded' if world != 'minecraft:overworld' else 'execute if loaded'
            tests = [f'{if_loaded} {x} 0 {z}' for a, b, c, d in boxes
                     for x, z in ((a, b), (c, d), ((a + c) // 2, (b + d) // 2))]
            while time.time() < end:
                if all('passed' in r for r in self.cmds(tests)):
                    return tokens
                time.sleep(2)
            raise SystemExit('chunks did not load, nothing was built')
        except BaseException:
            try:
                self.unload(tokens)
            except (OSError, EOFError):
                print('WARNING: could not release the loaded area', tokens, file=sys.stderr)
            raise

    def save(self, wait=120, world=None):
        """Saves, and waits until the region files stop changing. Returns whether that is certain."""
        import glob
        if 'Saved' not in self.cmd('save-all'):
            raise OSError('the server did not confirm that it saved')
        if world is not None and not os.path.isdir(self.region_dir(world=world)):
            raise ValueError(f'saved, but there is no region folder for world {world!r}')
        kinds = ('region', 'entities', 'poi')
        def watch_dirs():
            if world is not None:
                return [self.region_dir(k, world=world) for k in kinds]
            seen, out = set(), []
            def add(d):
                if d not in seen and os.path.isdir(d):
                    seen.add(d)
                    out.append(d)
            wroot = self.world()
            for k in kinds:
                add(self.region_dir(k))
                for dim in ('DIM-1', 'DIM1'):
                    add(os.path.join(wroot, dim, k))
                add(os.path.join(wroot + '_nether', 'DIM-1', k))
                add(os.path.join(wroot + '_the_end', 'DIM1', k))
            dims_root = os.path.join(wroot, 'dimensions')
            if os.path.isdir(dims_root):
                for dirpath, dirnames, _ in os.walk(dims_root):
                    for k in kinds:
                        if k in dirnames:
                            add(os.path.join(dirpath, k))
                    dirnames[:] = [d for d in dirnames if d not in kinds]
            return out
        def newest():
            files = [p for d in watch_dirs() for p in glob.glob(os.path.join(glob.escape(d), '*.mc*'))]
            return max((os.stat(p).st_mtime_ns for p in files), default=0), len(files)
        end, last, calm = time.time() + wait, newest(), 0
        while time.time() < end:
            time.sleep(2)
            now = newest()
            calm = calm + 1 if now == last else 0
            last = now
            if calm >= 5:                             # nothing was written for 10 seconds
                return True
        return False

    def unload(self, boxes):
        for item in boxes:
            if len(item) == 2 and isinstance(item[0], str):
                world, b = item
                _validate_world(world)
            else:
                world, b = 'minecraft:overworld', item
            prefix = f'execute in {world} run ' if world != 'minecraft:overworld' else ''
            mine = next((k for k in self._kept if k[0] == (world, b)), None)
            if mine:
                self._kept.remove(mine)
            self.cmd(f'{prefix}forceload remove %d %d %d %d' % b)
            for cx, cz in mine[1] if mine else ():             # these were loaded before we came
                self.cmd(f'{prefix}forceload add {cx * 16} {cz * 16}')
            for (ow, o), _ in self._kept:                      # and these are still needed by another area of ours
                if ow == world and b[0] >> 4 <= o[2] >> 4 and o[0] >> 4 <= b[2] >> 4 and b[1] >> 4 <= o[3] >> 4 and o[1] >> 4 <= b[3] >> 4:
                    self.cmd(f'{prefix}forceload add %d %d %d %d' % o)

    # ------------------------------------------------------------ process
    def port_open(self):
        port = int(self.props().get('rcon.port') or 25575)
        try:
            socket.create_connection(('127.0.0.1', port), timeout=3).close()
            return True
        except OSError:
            return False

    def world(self):
        return os.path.join(self.dir, self.props().get('level-name') or 'world')

    def running(self):
        if self.port_open():
            return True
        lock = os.path.join(self.world(), 'session.lock')
        if not os.path.exists(lock):
            return False
        try:
            with open(lock, 'rb') as f:
                if os.name == 'nt':
                    f.read(1)                 # Windows refuses to read a locked file
                else:
                    import fcntl              # java locks it with fcntl, so a shared lock on it fails while it runs
                    fcntl.lockf(f.fileno(), fcntl.LOCK_SH | fcntl.LOCK_NB)
            return False
        except OSError:
            return True                       # still held by the java process

    def region_dir(self, kind='region', world='minecraft:overworld'):
        _validate_world(world)
        ns, _, key = world.partition(':')
        dim = os.path.join(self.world(), 'dimensions', ns, *key.split('/'), kind)
        if os.path.isdir(dim):
            return dim
        if (ns, key) == ('minecraft', 'overworld'):
            return os.path.join(self.world(), kind)
        if (ns, key) == ('minecraft', 'the_nether'):
            for candidate in (os.path.join(self.world(), 'DIM-1', kind),
                              os.path.join(self.world() + '_nether', 'DIM-1', kind)):
                if os.path.isdir(candidate):
                    return candidate
            return os.path.join(self.world(), 'DIM-1', kind)
        if (ns, key) == ('minecraft', 'the_end'):
            for candidate in (os.path.join(self.world(), 'DIM1', kind),
                              os.path.join(self.world() + '_the_end', 'DIM1', kind)):
                if os.path.isdir(candidate):
                    return candidate
            return os.path.join(self.world(), 'DIM1', kind)
        return dim

    def chunk(self, cx, cz, world='minecraft:overworld'):
        """A saved chunk, or None. Run save-all first."""
        return read_chunk(self.region_dir(world=world), cx, cz)

    def copy_region(self, kind, rx, rz, folder, world='minecraft:overworld'):
        """Copies a region file and its oversized chunks. Returns False if there is no such region."""
        import shutil
        src = os.path.join(self.region_dir(kind, world=world), f'r.{rx}.{rz}.mca')
        if not os.path.exists(src):
            return False
        look = lambda p: (os.stat(p).st_size, os.stat(p).st_mtime_ns)
        problem = 'the server keeps writing to it'
        for attempt in range(6):
            if attempt:
                time.sleep(3)
            try:
                before = look(src)
                dst = shutil.copy2(src, folder)
                for cx, cz in big_chunks(dst, rx, rz):
                    big = os.path.join(self.region_dir(kind, world=world), f'c.{cx}.{cz}.mcc')
                    for _ in range(6):
                        size = look(big)
                        shutil.copy2(big, folder)
                        if look(big) == size:
                            break
                        time.sleep(0.2)
                    else:
                        raise OSError(f'c.{cx}.{cz}.mcc keeps changing')
                if look(src) == before:
                    check_region(dst, rx, rz)
                    return True
            except (OSError, ValueError) as e:
                problem = e
        raise OSError(f'could not copy r.{rx}.{rz}.mca ({kind}): {problem}')

    def can(self, player, nodes=(), commands=(), ignore_bypass=False):
        print('NO: permissions cannot be checked without the AI Connector plugin')
        sys.exit(3)

    def cmd_for(self, player, command, ignore_bypass=False):
        print('NO: permissions cannot be checked without the AI Connector plugin')
        sys.exit(3)

    def cmds_for(self, player, commands, ignore_bypass=False):
        return [self.cmd_for(player, c, ignore_bypass=ignore_bypass) for c in commands]

    def start(self, wait=400):
        if self.running():
            raise SystemExit('already running')
        if not self.cfg.get('java'):
            raise SystemExit('no java command configured, re-run init with --java')
        import subprocess
        if os.name == 'nt':
            subprocess.Popen(self.cfg['java'], cwd=self.dir, creationflags=subprocess.CREATE_NEW_CONSOLE, shell=False)
        else:
            # no console window to open: run it on its own, so it outlives this script (its log is logs/latest.log)
            import shlex
            subprocess.Popen(shlex.split(self.cfg['java']), cwd=self.dir, start_new_session=True,
                             stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        end = time.time() + wait
        while time.time() < end:
            if self.port_open():
                return
            time.sleep(3)
        raise SystemExit('server did not come up, check its console and logs/latest.log')

    def stop(self, wait=180):
        if 'Saved' not in self.cmd('save-all'):
            print('WARNING: the server did not confirm that it saved')
        try:
            self.cmd('stop')
        except EOFError:
            pass
        except ConnectionError:
            pass
        self.close()
        end = time.time() + wait
        while time.time() < end:
            if not self.running():
                return 'server stopped'
            time.sleep(2)
        raise SystemExit('server did not stop; not forcing it')

    def discord(self, text):
        token_file, channel = self.cfg.get('token_file'), self.cfg.get('channel')
        if not token_file or not channel:
            return False
        import urllib.error, urllib.request
        with open(token_file, encoding='utf-8') as f:
            token = f.readline().strip()
        req = urllib.request.Request(
            f'https://discord.com/api/v10/channels/{channel}/messages',
            data=json.dumps({'content': text[:2000], 'allowed_mentions': {'parse': []}}).encode(),
            headers={'Authorization': 'Bot ' + token, 'Content-Type': 'application/json',
                     'User-Agent': 'DiscordBot (https://discord.com, 1.0)'}, method='POST')
        try:
            urllib.request.urlopen(req, timeout=20).close()
            return True
        except (urllib.error.URLError, OSError):
            return False

    def _check_real(self, path):
        """Where a path really is. Raises if that is outside the server or blocked."""
        root = os.path.realpath(self.dir)
        real = os.path.realpath(path)
        nroot, nreal = os.path.normcase(root), os.path.normcase(real)
        if nreal != nroot and not nreal.startswith(os.path.join(nroot, '')):
            raise ValueError('path is blocked')
        plugin = os.path.realpath(os.path.join(root, 'plugins', 'AIConnector'))
        props = os.path.join(root, 'server.properties')
        # lower() since macOS ignores case too, which normcase does not know
        low, blocked = real.lower(), plugin.lower()
        if low == blocked or low.startswith(os.path.join(blocked, '')) or low == props.lower() \
                or (os.path.exists(props) and os.path.exists(real) and os.path.samefile(real, props)):
            raise ValueError('path is blocked')
        return real

    def _local_path(self, relpath, allow_empty=False, write=False):
        parts = _parse_relpath(relpath, allow_empty=allow_empty)
        if _is_blocked_relpath(parts):
            raise ValueError('path is blocked')
        if write and not _is_writable_relpath(parts):
            raise ValueError('writing to this path is not allowed')
        root = os.path.realpath(self.dir)
        target = os.path.join(root, *parts) if parts else root
        if write:
            if os.path.islink(target):
                raise ValueError('cannot write to a symbolic link')
            # a link must not lead a write somewhere that could not be asked for directly
            real = self._check_real(target)
            if not _is_writable_relpath(os.path.relpath(real, root).split(os.sep)):
                raise ValueError('writing to this path is not allowed')
            return '/'.join(parts), real
        if not os.path.exists(target):
            raise ValueError(f'no such {"directory" if allow_empty else "file"}: {relpath}')
        return '/'.join(parts), self._check_real(target)

    def list_files(self, path=''):
        rel, real_dir = self._local_path(path, allow_empty=True)
        if not os.path.isdir(real_dir):
            raise ValueError(f'not a directory: {path}')
        prefix = rel.split('/') if rel else []
        entries = []
        for name in os.listdir(real_dir):
            if _is_blocked_relpath(prefix + [name]):
                continue
            try:
                real = self._check_real(os.path.join(real_dir, name))
                st = os.stat(real)
            except (OSError, ValueError):
                continue
            is_dir = os.path.isdir(real)
            entries.append({'name': name, 'dir': is_dir, 'size': 0 if is_dir else st.st_size, 'modified': int(st.st_mtime * 1000)})
        entries.sort(key=lambda e: (not e['dir'], e['name'].lower()))
        return entries

    def read_file(self, path):
        _, real_file = self._local_path(path, allow_empty=False)
        if not os.path.isfile(real_file):
            raise ValueError(f'not a regular file: {path}')
        look = lambda: (os.stat(real_file).st_size, os.stat(real_file).st_mtime_ns)
        for attempt in range(4):
            if attempt:
                time.sleep(0.3)
            before = look()
            with open(real_file, 'rb') as f:
                data = f.read()
            if look() == before and len(data) == before[0]:
                return data
        if real_file.lower().endswith('.log'):   # logs only grow, so part of one is fine
            return data
        raise ValueError(f'the server keeps writing to this file: {path}')

    def write_file(self, path, data):
        import shutil, uuid
        if isinstance(data, str):
            data = data.encode('utf-8')
        rel, target = self._local_path(path, allow_empty=False, write=True)
        if os.path.isdir(target):
            raise ValueError(f'target is a directory: {path}')
        os.makedirs(os.path.dirname(target), exist_ok=True)
        tmp = os.path.join(os.path.dirname(target), f'.aiconnector-{uuid.uuid4().hex}.tmp')
        try:
            with open(tmp, 'xb') as f:
                f.write(data)
            if os.path.exists(target):
                shutil.copymode(target, tmp)
            os.replace(tmp, target)
        except BaseException:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise
        return {'path': rel, 'size': len(data), 'sha256': hashlib.sha256(data).hexdigest()}

    def upload_plugin(self, local_jar, name=None):
        import zipfile
        if not os.path.isfile(local_jar):
            raise ValueError(f'local file not found: {local_jar}')
        jar_name = name or os.path.basename(local_jar)
        if '/' in jar_name or '\\' in jar_name or ':' in jar_name:
            raise ValueError(f'invalid plugin jar name: {jar_name!r}')
        # Paper skips a plugin whose file ends in .JAR
        if not jar_name.endswith('.jar') or len(jar_name) <= 4:
            raise ValueError(f'plugin file must end with .jar (lowercase): {jar_name!r}')
        try:
            with zipfile.ZipFile(local_jar) as z:
                if not {'plugin.yml', 'paper-plugin.yml'} & set(z.namelist()):
                    raise ValueError(f'not a plugin jar (no plugin.yml): {local_jar}')
        except zipfile.BadZipFile:
            raise ValueError(f'not a jar file: {local_jar}') from None
        with open(local_jar, 'rb') as f:
            data = f.read()
        return self.write_file(f'plugins/update/{jar_name}', data)


class ConnectorError(OSError):
    """The connector answered, but with an error."""


class AuthError(Exception):
    """Fatal authentication, certificate, or permission refusal from the connector."""


class DisabledError(Exception):
    """The agent was temporarily turned off in the server console."""


class RemoteServer(Server):
    """A server on another machine, through the AI Connector plugin."""

    def __init__(self, name, cfg=None):
        super().__init__(name, cfg)
        with open(os.path.join(self.state, 'connection.json'), encoding='utf-8') as f:
            c = json.load(f)
        self.host, self.port = c['host'], int(c['port'])
        self._token, self._fingerprint = str(c['token']), str(c['fingerprint']).lower()
        if not re.fullmatch(r'[A-Za-z0-9_-]+', self._token) or not re.fullmatch(r'[0-9a-f]{64}', self._fingerprint):
            raise SystemExit('the saved connection file is damaged, run init again')
        self._agent = self._phrase = self._online_mode = None
        self._fetched = {}                               # (world, rx, rz): when it was downloaded
        self._cache = None
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE                  # the certificate is checked by its fingerprint instead
        ctx.minimum_version = ssl.TLSVersion.TLSv1_3
        self._ssl_ctx = ctx

    def connect(self, timeout=60):
        conn = http.client.HTTPSConnection(self.host, self.port, timeout=timeout, context=self._ssl_ctx)
        conn.connect()
        try:
            try:
                conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            seen = hashlib.sha256(conn.sock.getpeercert(True)).hexdigest()
            if not hmac.compare_digest(seen, self._fingerprint):
                raise AuthError('certificate does not match connection.json, so the token was not sent')
            conn.auto_open = 0
        except BaseException:
            conn.close()
            raise
        return conn

    def close(self):
        self._fetched.clear()
        if self._cache is not None:
            self._cache.cleanup()
            self._cache = None

    def request(self, method, path, body=None, timeout=90, headers=None, raw_body=None):
        conn = self.connect(timeout)
        try:
            if raw_body is not None:
                data = raw_body
            else:
                data = json.dumps(body).encode() if body is not None else None
            req_headers = {'Authorization': 'Bearer ' + self._token}
            if headers:
                req_headers.update(headers)
            conn.request(method, path, data, req_headers)
            r = conn.getresponse()
            data = r.read()
            want = r.getheader('X-SHA256')
            if want and hashlib.sha256(data).hexdigest() != want:
                raise OSError('download is damaged')
            return r.status, data
        except http.client.HTTPException as e:
            raise OSError(f'connection broke: {type(e).__name__}') from e
        finally:
            conn.close()

    def _auth_error(self, code, error):
        if code == 429:
            return ConnectorError(f'connector rate limited: {error}')
        if code == 403 and error and 'turned off in the server console' in error:
            return DisabledError(f'connector refused: {error}')
        return AuthError(f'connector refused: {error}')

    def call(self, method, path, body=None, timeout=90, none_on=None):
        """Returns None if the server answers with the code none_on."""
        code, data = self.request(method, path, body, timeout)
        if code == none_on:
            return None
        try:
            value = json.loads(data)
        except ValueError:
            raise ConnectorError(f'bad answer from the server (HTTP {code})') from None
        if code in (401, 403, 429):
            raise self._auth_error(code, value.get('error'))
        if code != 200:
            raise ConnectorError(f'connector error {code}: {value.get("error")}')
        return value

    def cmd(self, command, timeout=90):
        if 'save-all' in command:
            self._fetched.clear()
        out = self.call('POST', '/v1/command', {'command': command}, timeout)['output']
        return re.sub('\u00a7.', '', out)

    def _batch_cmds(self, commands, extra=None, map_item=None):
        commands, out = list(commands), []
        if any('save-all' in c for c in commands):
            self._fetched.clear()
        empty = 0
        while len(out) < len(commands):
            group, size = [], 0
            for c in commands[len(out):len(out) + 500]:
                size += len(json.dumps(c)) + 2
                if group and size > 500_000:
                    break
                group.append(c)
            body = {'commands': group}
            if extra:
                body.update(extra)
            try:
                r = self.call('POST', '/v1/command', body, 120)['outputs']
            except DisabledError as e:
                raise DisabledError(f'{e} ({len(out)} of {len(commands)} commands ran)') from e
            except AuthError as e:
                raise AuthError(f'{e} ({len(out)} of {len(commands)} commands surely ran, up to {len(group)} more may have)') from e
            except OSError as e:
                raise ConnectorError(f'{e} ({len(out)} of {len(commands)} commands surely ran, up to {len(group)} more may have)') from e
            empty = 0 if r else empty + 1
            if empty >= 3:
                raise OSError(f'server is too busy; {len(out)} of {len(commands)} commands ran')
            out.extend(map_item(x) for x in r) if map_item else out.extend(re.sub('\u00a7.', '', x) for x in r)
            if extra and any(x is None for x in r):          # refused: the server ran nothing after it
                break
        return out

    def cmds(self, commands):
        return self._batch_cmds(commands)

    def cmds_for(self, player, commands, ignore_bypass=False):
        self._need_strict_for()
        def map_item(x):
            if x is None:
                return None
            text = re.sub('\u00a7.', '', x)
            return 'AS PLAYER: ' + text if text.startswith(('Ran as the player,', 'Asked the player to confirm')) else text
        extra = {'for': player}
        if ignore_bypass:
            extra['ignoreBypass'] = True
        return self._batch_cmds(commands, extra=extra, map_item=map_item)

    def say(self, text, to='@a', color='white'):
        """Lets the plugin show the message. Older plugins and other targets get it as a tellraw command."""
        player = UUID.fullmatch(to)
        if to != '@a' and not player:
            return super().say(text, to, color)
        body = {'text': text, 'color': color}
        if player:
            body['to'] = to
        code, data = self.request('POST', '/v1/say', body)
        if code == 200:
            return ''
        try:
            error = json.loads(data).get('error')
        except (ValueError, AttributeError):
            error = None
        if code == 404 and error == 'no such route':
            return super().say(text, to, color)
        if code == 404 and error:
            return error
        if code in (401, 403, 429):
            raise self._auth_error(code, error)
        raise ConnectorError(f'connector error {code}: {error}')

    def broadcast(self, text, to=None):
        body = {'text': text}
        if to:
            body['to'] = to
        code, data = self.request('POST', '/v1/broadcast', body)
        if code == 200:
            try:
                return json.loads(data)
            except ValueError:
                raise ConnectorError(f'bad answer from the server (HTTP {code})') from None
        try:
            error = json.loads(data).get('error')
        except (ValueError, AttributeError):
            error = None
        if code == 404 and error == 'no such route':
            raise ConnectorError('the AI Connector plugin on the server is too old for broadcast: update it')
        if code in (401, 403, 429):
            raise self._auth_error(code, error)
        raise ConnectorError(f'connector error {code}: {error}')

    def color(self, color):
        self.call('POST', '/v1/color', {'color': color})

    def detach(self):
        code, data = self.request('POST', '/v1/detach')
        if code == 200:
            return
        try:
            error = json.loads(data).get('error')
        except (ValueError, AttributeError):
            error = None
        if code == 404 and error == 'no such route':
            return
        if code in (401, 403, 429):
            raise self._auth_error(code, error)
        raise ConnectorError(f'connector error {code}: {error}')

    def _need_strict_for(self):
        """Older plugins silently ignore ignoreBypass and run a whole batch after a refusal."""
        if not self.status().get('strictFor'):
            raise ValueError('NO: nothing ran, the AI Connector plugin on the server is too old for this: update it')

    def cmd_for(self, player, command, ignore_bypass=False):
        """Runs a command only if the player could run it themselves. Returns None if they may not."""
        if 'save-all' in command:
            self._fetched.clear()
        body = {'command': command, 'for': player}
        if ignore_bypass:
            self._need_strict_for()
            body['ignoreBypass'] = True
        value = self.call('POST', '/v1/command', body, none_on=422)
        if value is None:
            return None
        text = re.sub('\u00a7.', '', value['output'])
        return 'AS PLAYER: ' + text if value['asPlayer'] else text

    def can(self, player, nodes=(), commands=(), ignore_bypass=False):
        """{'op': bool, 'nodes': {...}, 'commands': {...}}, or None if the player is not online."""
        body = {'player': player, 'nodes': list(nodes), 'commands': list(commands)}
        if ignore_bypass:
            self._need_strict_for()
            body['ignoreBypass'] = True
        return self.call('POST', '/v1/can', body, none_on=404)

    def events(self, after, session, wait=25, addressed=False):
        q = f'/v1/events?after={after}&wait={wait}' + (f'&session={session}' if session else '') + ('&addressed=1' if addressed else '')
        r = self.call('GET', q, timeout=wait + 20)
        if 'you' in r:
            self._agent = r['you']
        if 'phrase' in r:
            self._phrase = r['phrase']
        if 'onlineMode' in r:
            self._online_mode = r['onlineMode']
        return r

    def agent(self):
        if not self._agent:
            self._agent = self.status()['you']
        return self._agent

    def trigger(self):
        """Set for this token in the server console, and sent with every answer."""
        if not self._phrase:
            self._phrase = self.status()['phrase']
        return self._phrase.lower()

    def save(self, wait=15, world=None):
        """Saves and waits a while. It cannot be seen from here whether everything is on disk, so this returns False."""
        if 'Saved' not in self.cmd('save-all'):
            raise OSError('the server did not confirm that it saved')
        time.sleep(wait)
        self._fetched.clear()
        return False

    # areas are loaded by the plugin, so agents cannot unload each other's
    def load(self, x0, z0, x1, z1, wait=120, world='minecraft:overworld'):
        _validate_world(world)
        body = {'x0': x0, 'z0': z0, 'x1': x1, 'z1': z1}
        if world != 'minecraft:overworld':
            body['world'] = world
        area = self.call('POST', '/v1/load', body)['id']
        try:
            end = time.time() + wait
            while time.time() < end:
                p = self.call('POST', '/v1/loaded', {'id': area})
                if p['failed']:
                    break
                if p['loaded'] == p['total']:
                    time.sleep(0.2)                   # a few ticks until blocks can be changed
                    return [area]
                time.sleep(0.5)
            raise SystemExit('chunks did not load, nothing was built')
        except BaseException:
            try:
                self.unload([area])
            except OSError:
                pass                                  # the plugin releases it by itself later
            raise

    def unload(self, areas):
        for area in areas:
            self.call('POST', '/v1/unload', {'id': area})

    def online_mode(self):
        if self._online_mode is None:
            self._online_mode = self.status()['onlineMode']
        return self._online_mode

    def status(self):
        s = self.call('GET', '/v1/status')
        if 'you' in s:
            self._agent = s['you']
        if 'phrase' in s:
            self._phrase = s['phrase']
        if 'onlineMode' in s:
            self._online_mode = s['onlineMode']
        return s

    def port_open(self):
        try:
            self.status()
            return True
        except OSError:
            return False

    def running(self):
        """True unless the port is closed. A timeout or an error does not mean it is off."""
        try:
            self.status()
        except ConnectionRefusedError:
            return False
        except OSError:
            pass
        return True

    def stop(self, wait=180):
        if 'Saved' not in self.cmd('save-all'):
            print('WARNING: the server did not confirm that it saved')
        try:
            self.cmd('stop')
        except ConnectorError:
            raise
        except OSError:
            pass                                      # it went down while answering
        end, gone = time.time() + wait, 0
        while time.time() < end:
            try:
                self.status()
                gone = 0
            except ConnectionRefusedError:
                break
            except (ConnectorError, TimeoutError):
                gone = 0                              # still there, only busy
            except OSError:
                gone += 1                             # an SSH tunnel stays open, but nobody answers behind it
                if gone >= 8:
                    return 'the connector does not answer anymore. The server is most likely off or saving, but this cannot be seen from here'
            time.sleep(2)
        else:
            raise SystemExit('server did not stop; not forcing it')
        return 'the connector is off, so the server is shutting down. It may still be saving; this cannot be seen from here'

    def props(self):
        raise SystemExit('server.properties cannot be read on a remote server')

    def region_dir(self, kind='region', world='minecraft:overworld'):
        if self._cache is None:
            import tempfile
            self._cache = tempfile.TemporaryDirectory(prefix='mc-attach-')
        safe_world = re.sub(r'[^A-Za-z0-9_.-]+', '_', world)
        safe_world = f'{safe_world}_{hashlib.sha256(world.encode()).hexdigest()[:8]}'
        return os.path.join(self._cache.name, safe_world, kind)

    def _download(self, query, path):
        code, data = self.request('GET', '/v1/region?' + query, timeout=300)
        if code == 404:
            return False
        if code in (401, 403, 429):
            try:
                error = json.loads(data).get('error')
            except (ValueError, AttributeError):
                error = f'HTTP {code}'
            if code == 403 and error == 'not allowed':
                raise OSError(f'region download refused ({code}: {error})')
            raise self._auth_error(code, error)
        if code != 200:
            raise OSError(f'region download refused ({code})')
        tmp = path + '.tmp'
        with open(tmp, 'wb') as f:
            f.write(data)
        os.replace(tmp, path)
        return True

    def copy_region(self, kind, rx, rz, folder, world='minecraft:overworld'):
        _validate_world(world)
        from urllib.parse import quote
        os.makedirs(folder, exist_ok=True)
        path = os.path.join(folder, f'r.{rx}.{rz}.mca')
        wq = f'&world={quote(world, safe="")}' if world != 'minecraft:overworld' else ''
        if not self._download(f'kind={kind}&x={rx}&z={rz}{wq}', path):
            return False
        for cx, cz in big_chunks(path, rx, rz):
            if not self._download(f'kind={kind}&x={cx}&z={cz}&big=1{wq}', os.path.join(folder, f'c.{cx}.{cz}.mcc')):
                raise OSError(f'chunk {cx},{cz} is missing on the server')
        try:
            check_region(path, rx, rz)
        except ValueError as e:
            raise OSError(f'the download is damaged: {e}') from e
        return True

    def chunk(self, cx, cz, world='minecraft:overworld'):
        r = (world, cx >> 5, cz >> 5)
        # downloaded again after save-all, and at least once a minute
        if time.time() - self._fetched.get(r, 0) > 60:
            if not self.copy_region('region', r[1], r[2], self.region_dir(world=world), world=world):
                return None
            self._fetched[r] = time.time()
        return read_chunk(self.region_dir(world=world), cx, cz)

    def start(self, wait=400):
        raise SystemExit('a remote server cannot be started from here; start it on its own machine')

    def _file_error(self, code, data):
        try:
            error = json.loads(data).get('error')
        except (ValueError, AttributeError):
            error = f'HTTP {code}'
        if code in (401, 429):
            return self._auth_error(code, error)
        if code == 403 and error and ('turned off in the server console' in error or error == 'address not allowed'):
            return self._auth_error(code, error)
        return ConnectorError(f'connector error {code}: {error}')

    def list_files(self, path=''):
        from urllib.parse import quote
        q = f'/v1/files?path={quote(path, safe="")}' if path else '/v1/files'
        code, data = self.request('GET', q, timeout=90)
        if code != 200:
            raise self._file_error(code, data)
        try:
            return json.loads(data)['entries']
        except (ValueError, KeyError):
            raise ConnectorError(f'bad answer from the server (HTTP {code})') from None

    def read_file(self, path):
        from urllib.parse import quote
        code, data = self.request('GET', f'/v1/file?path={quote(path, safe="")}', timeout=180)
        if code != 200:
            raise self._file_error(code, data)
        return data

    def write_file(self, path, data):
        from urllib.parse import quote
        if isinstance(data, str):
            data = data.encode('utf-8')
        if len(data) > MAX_FILE_WRITE:
            raise ValueError(f'file too big ({len(data)} bytes, the limit is {MAX_FILE_WRITE})')
        digest = hashlib.sha256(data).hexdigest()
        code, resp = self.request(
            'PUT',
            f'/v1/file?path={quote(path, safe="")}',
            timeout=300,
            headers={'Content-Type': 'application/octet-stream', 'X-SHA256': digest},
            raw_body=data,
        )
        if code != 200:
            raise self._file_error(code, resp)
        try:
            return json.loads(resp)
        except ValueError:
            raise ConnectorError(f'bad answer from the server (HTTP {code})') from None


def blocks(server, a, b=None, world='minecraft:overworld'):
    """{(x, y, z): name} for one block or a box (at most 32768), from saved chunks of the world.
    'unknown' where the chunk was never generated."""
    b = b or a
    lo = [min(a[i], b[i]) for i in range(3)]
    hi = [max(a[i], b[i]) for i in range(3)]
    if (hi[0] - lo[0] + 1) * (hi[1] - lo[1] + 1) * (hi[2] - lo[2] + 1) > 32768:
        raise SystemExit('too big: at most 32768 blocks at once')
    out = {}
    for cx in range(lo[0] >> 4, (hi[0] >> 4) + 1):
        for cz in range(lo[2] >> 4, (hi[2] >> 4) + 1):
            chunk = server.chunk(cx, cz, world=world)
            cols = columns(chunk) if chunk else None
            for x in range(max(lo[0], cx * 16), min(hi[0], cx * 16 + 15) + 1):
                for z in range(max(lo[2], cz * 16), min(hi[2], cz * 16 + 15) + 1):
                    for y in range(lo[1], hi[1] + 1):
                        if cols is None:
                            out[(x, y, z)] = 'unknown'
                        else:
                            section = cols.get(y >> 4)
                            out[(x, y, z)] = section[(y & 15) * 256 + (z & 15) * 16 + (x & 15)] if section else 'air'
    return out


def open_server(name):
    sv = Server(name)
    return RemoteServer(name, sv.cfg) if sv.cfg.get('remote') else sv


# ---------------------------------------------------------------- saved chunks (read without touching the server)
class _Nbt:
    def __init__(self, b):
        self.b, self.i = b, 0

    def r(self, f):
        v = struct.unpack_from('>' + f, self.b, self.i)[0]
        self.i += struct.calcsize('>' + f)
        return v

    def s(self):
        n = self.r('H')
        v = self.b[self.i:self.i + n].decode('utf-8', 'replace')
        self.i += n
        return v

    def p(self, t):
        if 1 <= t <= 6:
            return self.r('bhiqfd'[t - 1])
        if t == 7:
            n = self.r('i')
            self.i += n
            return self.b[self.i - n:self.i]
        if t == 8:
            return self.s()
        if t == 9:
            e, n = self.r('b'), self.r('i')
            return [self.p(e) for _ in range(n)]
        if t == 10:
            d = {}
            while True:
                e = self.r('b')
                if e == 0:
                    return d
                k = self.s()
                d[k] = self.p(e)
        n = self.r('i')
        f = 'i' if t == 11 else 'q'
        v = struct.unpack_from(f'>{n}{f}', self.b, self.i)
        self.i += n * (4 if t == 11 else 8)
        return v


def big_chunks(path, rx, rz):
    """Chunks that are stored in their own c.X.Z.mcc file, because they are too big for the region."""
    found = []
    with open(path, 'rb') as f:
        header = f.read(4096)
        for i in range(len(header) // 4):
            offset = int.from_bytes(header[4 * i:4 * i + 3], 'big') * 4096
            if offset:
                f.seek(offset + 4)
                kind = f.read(1)
                if kind and kind[0] & 0x80:
                    found.append((rx * 32 + i % 32, rz * 32 + i // 32))
    return found


def lz4_block(src, size):
    out, i = bytearray(), 0
    while i < len(src):
        token = src[i]
        i += 1
        n = token >> 4
        if n == 15:
            while True:
                n += src[i]
                i += 1
                if src[i - 1] != 255:
                    break
        out += src[i:i + n]
        i += n
        if i >= len(src):
            break                                     # the last part has no copy
        back = src[i] | src[i + 1] << 8
        i += 2
        n = (token & 15) + 4
        if n == 19:
            while True:
                n += src[i]
                i += 1
                if src[i - 1] != 255:
                    break
        start = len(out) - back
        if back == 0 or start < 0:
            raise ValueError('broken LZ4 data')
        piece = bytes(out[start:start + n])
        out += (piece * (n // len(piece) + 1))[:n]      # copies may overlap themselves
    if len(out) != size:
        raise ValueError('broken LZ4 data')
    return bytes(out)


def lz4_stream(data):
    """The block format that Minecraft (lz4-java) writes: a 21 byte header before each block."""
    out, i = bytearray(), 0
    while i < len(data):
        if i + 21 > len(data):
            raise ValueError('broken LZ4 header')
        magic, token, packed, size, _ = struct.unpack_from('<8sBIII', data, i)
        if magic != b'LZ4Block':
            raise ValueError('broken LZ4 data')
        i += 21
        if size == 0:
            break
        method = token & 0xf0
        if method not in (0x10, 0x20):
            raise ValueError('broken LZ4 data')
        if i + packed > len(data):
            raise ValueError('broken LZ4 block')
        if method == 0x10 and packed != size:
            raise ValueError('broken LZ4 data')
        block = data[i:i + packed]
        out += block if method == 0x10 else lz4_block(block, size)
        i += packed
    return bytes(out)


def check_region(path, rx, rz):
    """Raises ValueError if any chunk in the file cannot be read."""
    import zlib
    size = os.path.getsize(path)
    if size == 0:
        return                                        # empty regions exist
    if size < 8192:
        raise ValueError('region header is cut off')
    for cx in range(rx * 32, rx * 32 + 32):
        for cz in range(rz * 32, rz * 32 + 32):
            try:
                read_chunk(os.path.dirname(path), cx, cz, parse=False)
            except (OSError, EOFError, ValueError, IndexError, struct.error, zlib.error) as e:
                raise ValueError(f'chunk {cx},{cz} cannot be read ({e})') from e


def read_chunk(region_dir, cx, cz, parse=True):
    path = os.path.join(region_dir, f'r.{cx >> 5}.{cz >> 5}.mca')
    if not os.path.exists(path):
        return None
    with open(path, 'rb') as f:
        f.seek(4 * ((cx & 31) + 32 * (cz & 31)))
        offset = int.from_bytes(f.read(4)[:3], 'big') * 4096
        if not offset:
            return None
        f.seek(offset)
        length, kind = struct.unpack('>IB', f.read(5))
        if length < 1:
            raise ValueError(f'chunk {cx},{cz} has invalid length {length}')
        data = f.read(length - 1)
        if len(data) != length - 1:
            raise ValueError(f'chunk {cx},{cz} is cut off')
    if kind & 0x80:
        with open(os.path.join(region_dir, f'c.{cx}.{cz}.mcc'), 'rb') as f:
            data = f.read()
    kind &= 0x7f
    if kind == 1:
        import gzip
        data = gzip.decompress(data)
    elif kind == 2:
        import zlib
        data = zlib.decompress(data)
    elif kind == 4:
        try:
            data = lz4_stream(data)
        except (struct.error, IndexError, ValueError):
            raise ValueError(f'chunk {cx},{cz} has broken LZ4 data') from None
    elif kind != 3:
        raise ValueError(f'chunk {cx},{cz} uses a compression this script cannot read ({kind})')
    if not parse:
        return True
    n = _Nbt(data)
    n.r('b')
    n.s()
    return n.p(10)


def columns(chunk):
    """{section y: 4096 block names}, index (y&15)*256 + (z&15)*16 + (x&15)."""
    if 'sections' not in chunk:
        raise ValueError('chunk has no sections')
    out = {}
    for s in chunk['sections']:
        states = s.get('block_states')
        if not states:
            continue
        pal_raw = states.get('palette')
        if not pal_raw:
            raise ValueError(f'section {s.get("Y")} has no palette')
        pal = [(p if isinstance(p, str) else p.get('Name') or p.get('id') or str(p)).replace('minecraft:', '')
               for p in pal_raw]
        if not states.get('data'):
            out[s['Y']] = [pal[0]] * 4096
            continue
        width = max(4, (len(pal) - 1).bit_length())
        blocks = []
        for v in states['data']:
            v &= (1 << 64) - 1
            for _ in range(64 // width):
                blocks.append(pal[v & ((1 << width) - 1)])
                v >>= width
        out[s['Y']] = blocks[:4096]
    return out


# ---------------------------------------------------------------- commands
def single_instance(server, what):
    """Refuses a second watcher/autoop/backup for the same server. The lock frees itself when the process ends."""
    f = open(os.path.join(server.state, what + '.lock'), 'a+')
    try:
        if os.name == 'nt':
            import msvcrt
            f.seek(0)
            msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        f.close()
        raise SystemExit(f'a {what} for "{server.name}" is already running')
    return f


def log_size(server):
    try:
        return os.path.getsize(server.log)
    except OSError:
        return 0


def report(server, found):
    """Prints messages (owners first) and tells the players they were seen."""
    def label(m):
        # only by UUID: the name in a log is what is shown, and can be a nickname
        return 'OWNER' if m[4] and m[4].lower() in server.owners else 'BYPASS' if m[3] else 'player'
    found.sort(key=lambda m: ('OWNER', 'BYPASS', 'player').index(label(m)))
    for m in found:
        text = ''.join(c if c.isprintable() else '?' for c in m[2])      # no fake lines or labels
        name = ''.join(c if c.isprintable() else '?' for c in m[1])
        print(f'{m[0]} [{label(m)}] <{name}>{" " + m[4] if m[4] else ""} {text}')
    sys.stdout.flush()


def acknowledge(server, found):
    names = ', '.join(sorted({m[1] for m in found}))
    try:
        server.say(f'Got it, {names}. Working on it...', color='gray')
        if server.cfg.get('token_file') and server.cfg.get('channel'):
            import subprocess
            msg = 'Request from chat:\n' + '\n'.join(
                '> ' + ''.join(c if c.isprintable() else '?' for c in f'<{w}> {x}') for _, w, x, *_ in found)
            kw = {'creationflags': subprocess.CREATE_NO_WINDOW | subprocess.DETACHED_PROCESS} if os.name == 'nt' else {'start_new_session': True}
            subprocess.Popen([sys.executable, '-I', os.path.abspath(__file__), server.name, 'discord', msg[:2000]],
                             stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             close_fds=True, **kw)
    except (OSError, EOFError, SystemExit, ValueError, DisabledError, AuthError):
        pass


def start_point(server, from_now):
    """Remembers where to start reading chat. Only done when attaching, so listeners never skip anything."""
    if isinstance(server, RemoteServer):
        path = os.path.join(server.state, 'events.json')
        if from_now or read_json(path) is None:
            r = server.events(-1, None, 0)
            write_json(path, {'last': r['last'], 'session': r['session']})
    else:
        path = os.path.join(server.state, 'offset.json')
        if from_now or read_json(path) is None:
            write_json(path, log_state(server.log))


def watch_remote(server):
    lock = single_instance(server, 'watch')
    path = os.path.join(server.state, 'events.json')
    old = read_json(path) or {}
    after, session = old.get('last', -1), old.get('session')
    off = bool(old.get('disabled', False))
    last_saved = (old.get('last'), old.get('session'), off)
    began = time.time()
    end = began + 3300
    down = False
    while time.time() < end:
        first = after < 0
        try:
            # if the first try failed, read everything and keep what was said since this started
            r = server.events(0 if first and down else after, session, 0 if first else 25, addressed=True)
        except OSError:
            down = True
            time.sleep(10)
            continue
        server._phrase = r['phrase']                     # it may have been changed
        server._agent = r['you']
        now_off = bool(r.get('disabled', False))
        if now_off != off:
            off = now_off
            print('WARNING: you were turned off in the server console. You get no chat and commands are refused until it is turned on again.'
                  if off else 'You were turned on again in the server console. Chat from while you were off is not sent.', flush=True)
            if (after, session, off) != last_saved:
                write_json(path, {'last': after, 'session': session, 'disabled': off})
            if not r.get('stopping'):                   # else say that too before ending
                return
        server.check_online_mode(r['onlineMode'])        # every time, it may have changed in a restart
        events = r['events']
        if first and down:
            oldest = r['now'] - (time.time() - began) * 1000
            events = [e for e in events if e['time'] >= oldest]
            if r['lostChat']:
                print('WARNING: too many messages, some may have been lost.', flush=True)
        elif not first:
            if session and r['session'] != session:
                print('WARNING: the server restarted. Messages sent just before that may be missing.', flush=True)
                after = 0
            if r['lostChat'] > after:
                print('WARNING: too many messages, some were lost.', flush=True)
        down = False
        after, session = r['last'], r['session']
        found = [(time.strftime('%H:%M:%S', time.localtime(e['time'] / 1000)), e['player'], e['text'], e.get('bypass') is True, e['uuid'])
                 for e in events if e['type'] == 'chat' and e.get('to') == server.agent()]
        broadcasts = [
            (
                time.strftime('%H:%M:%S', time.localtime(e['time'] / 1000)),
                ''.join(c if c.isprintable() else '?' for c in (e.get('from') or '')),
                ''.join(c if c.isprintable() else '?' for c in (e.get('text') or '')),
            )
            for e in events
            if e['type'] == 'broadcast'
            and e.get('from') != server.agent()
            and (e.get('to') is None or e.get('to') == server.agent())
        ]
        # chat the player did not type: only the plugin can tell, and it sends no text for it
        forced = sorted({(e['uuid'], ''.join(c if c.isprintable() else '?' for c in e['player']))
                         for e in events if e['type'] == 'forced' and e.get('to') == server.agent()})
        for uuid, name in forced:
            print(f'WARNING: a command or plugin made <{name}> {uuid} send a message to you. They did not type it, so it was ignored.', flush=True)
        for ts, sender, text in broadcasts:
            print(f'{ts} [BROADCAST from {sender}] {text}', flush=True)
        if found:
            report(server, found)
        state = (after, session, off)
        if state != last_saved:
            write_json(path, {'last': after, 'session': session, 'disabled': off})
            last_saved = state
        stopping = r.get('stopping', False)
        if stopping:
            print('WARNING: the server is shutting down. It has to be started again on its own machine.', flush=True)
        if found and not stopping:
            acknowledge(server, found)
        if found or forced or broadcasts or stopping:
            return
    print('TIMEOUT no messages' + (' (server not reachable)' if down else ''), flush=True)


def watch(server):
    if isinstance(server, RemoteServer):
        return watch_remote(server)
    server.check_online_mode()
    lock = single_instance(server, 'watch')
    path = os.path.join(server.state, 'offset.json')
    saved = read_json(path)
    if saved is not None and not (isinstance(saved.get('offset'), int) and isinstance(saved.get('mark'), list) and len(saved['mark']) == 2):
        print('WARNING: offset.json was broken, starting from now. Messages may have been missed.')
        saved = None
    last_saved = None if saved is None else (saved['offset'], list(saved['mark']))
    if saved is None:
        saved = log_state(server.log)
    end = time.time() + 3300
    warned = False
    while time.time() < end:
        data = new = b''
        try:
            size = os.stat(server.log).st_size
        except OSError:
            size = None
        if size is None or saved['mark'][0] < 1024 or size != saved['offset']:
            try:
                with open(server.log, 'rb') as f:              # everything from the same open file
                    start = f.read(1024)
                    n, digest = saved['mark']
                    if n == 0 and start:
                        saved = {'offset': 0, 'mark': mark_of(start)}     # there was no log before
                    elif len(start) < n or mark_of(start[:n])[1] != digest:
                        # the server restarted: finish the old log first, then start on the new one
                        server.check_online_mode()
                        rest = rest_of_old_log(server, saved)
                        if rest is None:
                            print('WARNING: the server restarted and its old log was not found. Messages may be missing.')
                        data = rest or b''
                        saved = {'offset': 0, 'mark': mark_of(start)}
                    elif len(start) > n:
                        saved['mark'] = mark_of(start)
                    f.seek(saved['offset'])
                    new = f.read()
            except OSError:
                pass
        cut = new.rfind(b'\n') + 1                      # only whole lines
        data += new[:cut]
        saved['offset'] += cut
        found = []
        for line in data.split(b'\n'):                 # not splitlines(): players can type other line breaks
            text = line.decode('utf-8', 'replace').rstrip('\r')
            m = CHAT.match(text)
            if m and server.asked(m[3]):
                found.append((m[1], m[2], m[3], False, ''))
            elif not m and not warned and CHAT_THREAD.match(text) and server.asked(text):
                warned = True
                print('WARNING: chat on this server has its own format, so messages cannot be read from the log. Use the AI Connector plugin.')
        if found:
            report(server, found)
        state = (saved['offset'], list(saved['mark']))
        if state != last_saved:
            write_json(path, saved)
            last_saved = state
        if found:
            acknowledge(server, found)
            return
        time.sleep(0.2)
    print('TIMEOUT no messages')


def mark_of(start):
    """Recognises a log by its first bytes."""
    return [len(start), hashlib.sha256(start).hexdigest()]


def log_state(path):
    try:
        with open(path, 'rb') as f:
            start = f.read(1024)
            return {'offset': f.seek(0, 2), 'mark': mark_of(start)}
    except OSError:
        return {'offset': 0, 'mark': mark_of(b'')}


def rolled_logs(server):
    """Older logs, newest first."""
    import glob
    logs = glob.glob(os.path.join(glob.escape(server.dir), 'logs', '*.log.gz')) + glob.glob(os.path.join(glob.escape(server.dir), 'logs', '*-*.log'))
    return sorted(logs, key=os.path.getmtime, reverse=True)[:100]


def rest_of_old_log(server, saved):
    """Everything logged between what we last read and the start of latest.log, or None if it cannot be found."""
    import gzip, zlib
    for _ in range(5):                                # it is compressed shortly after the start
        newer = []                                    # logs that came after the one we were reading
        for p in rolled_logs(server):
            try:
                with (gzip.open if p.endswith('.gz') else open)(p, 'rb') as f:
                    data = f.read()
            except (OSError, EOFError, zlib.error):
                break                                 # still being written: try again
            n, digest = saved['mark']
            if n and hashlib.sha256(data[:n]).hexdigest() == digest:
                parts = [data[saved['offset']:], *reversed(newer)]
                return b''.join(x if x.endswith(b'\n') or not x else x + b'\n' for x in parts)
            newer.append(data)
        time.sleep(2)
    return None


def autoop(server):
    lock = single_instance(server, 'autoop')
    stop = os.path.join(server.state, 'stop-autoop')
    if os.path.exists(stop):
        os.remove(stop)
    if isinstance(server, RemoteServer):
        after, session = -1, None
        while not os.path.exists(stop):
            try:
                if after < 0:
                    r = server.events(-1, None, 0)
                    for name in (p['name'] for p in server.status()['players']):
                        if NAME.match(name):
                            print(server.cmd('minecraft:op ' + name), flush=True)
                    after, session = r['last'], r['session']
                r = server.events(after, session, 20)
                if r['session'] != session:
                    after = -1                        # the server restarted: op everyone online again
                    continue
                for e in r['events']:
                    if e['type'] == 'join' and NAME.match(e['player']):
                        print(server.cmd('minecraft:op ' + e['player']), flush=True)
                    after = e['id']                   # only once it worked, so nobody is skipped
                after = max(after, r['last'])
            except AuthError as e:
                print('AUTOOP STOPPED:', e, flush=True)
                return
            except (OSError, EOFError, DisabledError) as e:
                print('autoop:', e, flush=True)
                time.sleep(10)
        return
    offset, last = 0, 0.0
    while not os.path.exists(stop):
        size = log_size(server)
        if size < offset:
            offset = 0
        new = b''
        if size > offset:
            try:
                with open(server.log, 'rb') as f:
                    f.seek(offset)
                    new = f.read(size - offset)
                offset = size
            except OSError:
                pass
        if b'joined the game' in new or time.time() - last > 120:
            last = time.time()
            try:
                reply = server.cmd('list')
                with open(os.path.join(server.dir, 'ops.json'), encoding='utf-8') as f:
                    ops = {e['name'].lower() for e in json.load(f)}
                for n in (x.strip() for x in reply.partition(':')[2].split(',')):
                    if NAME.match(n) and n.lower() not in ops:
                        print(server.cmd('minecraft:op ' + n), flush=True)
            except (OSError, EOFError, ValueError, DisabledError):
                server.close()
        time.sleep(3)


def backup(server, x0, z0, x1, z1, every, keep):
    import glob, shutil
    lock = single_instance(server, 'backup')
    stop = os.path.join(server.state, 'stop-backup')
    if os.path.exists(stop):
        os.remove(stop)
    # each area has its own folder, so they cannot push each other out
    root = os.path.join(server.state, 'backups', f'{min(x0, x1)}_{min(z0, z1)}_{max(x0, x1)}_{max(z0, z1)}')
    while not os.path.exists(stop):
        target = os.path.join(root, time.strftime('%Y%m%d-%H%M%S'))
        unfinished = target + '.partial'
        try:
            sure = True
            if server.running():
                sure = server.save()
                server.close()
            count = 0
            for kind in ('region', 'entities', 'poi'):
                os.makedirs(os.path.join(unfinished, kind), exist_ok=True)
                for rx in range(min(x0, x1) >> 9, (max(x0, x1) >> 9) + 1):
                    for rz in range(min(z0, z1) >> 9, (max(z0, z1) >> 9) + 1):
                        if server.copy_region(kind, rx, rz, os.path.join(unfinished, kind)) and kind == 'region':
                            count += 1
            if not count:
                raise OSError('there are no region files in that area')
            os.rename(unfinished, target)
            print(time.strftime('%H:%M'), f'backup of {count} region(s)', target,
                  '' if sure else '(the very last changes may be missing)', flush=True)
        except AuthError as e:
            server.close()
            if os.path.isdir(unfinished):
                shutil.rmtree(unfinished, ignore_errors=True)
            print('BACKUP STOPPED:', e, flush=True)
            return
        except (OSError, EOFError, DisabledError) as e:
            server.close()
            print('BACKUP FAILED, older ones are kept:', e, flush=True)
            if os.path.isdir(unfinished):
                shutil.rmtree(unfinished, ignore_errors=True)
        else:
            # only complete backups are counted, and only deleted after a new one worked
            old = sorted(d for d in glob.glob(os.path.join(glob.escape(root), '*'))
                         if re.fullmatch(r'\d{8}-\d{6}', os.path.basename(d)))
            for d in old[:-max(keep, 1)]:
                try:
                    os.rename(d, d + '.deleting')     # so a half-deleted one does not look complete
                except OSError as e:
                    print('could not delete an old backup:', e, flush=True)
            for d in glob.glob(os.path.join(glob.escape(root), '*.deleting')):
                shutil.rmtree(d, ignore_errors=True)
        for _ in range(every * 6):
            if os.path.exists(stop):
                break
            time.sleep(10)


def main():
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    ap = argparse.ArgumentParser()
    ap.add_argument('name')
    sub = ap.add_subparsers(dest='command', required=True)
    i = sub.add_parser('init')
    i.add_argument('--dir')
    i.add_argument('--connection')
    i.add_argument('--host')
    i.add_argument('--java')
    i.add_argument('--trigger')
    i.add_argument('--token-file')
    i.add_argument('--channel')
    sub.add_parser('status')
    at = sub.add_parser('attach')
    at.add_argument('--offline-mode-confirmed', action='store_true')
    at.add_argument('--from-now', action='store_true')
    dt = sub.add_parser('detach')
    dt.add_argument('--quiet', action='store_true')
    sub.add_parser('players')
    rc = sub.add_parser('rcon')
    rc.add_argument('--for', dest='player')
    rc.add_argument('--ignore-bypass', action='store_true')
    rc.add_argument('commands', nargs='+')
    cn = sub.add_parser('can')
    cn.add_argument('player')
    cn.add_argument('--node', action='append', default=[])
    cn.add_argument('--command', dest='lines', action='append', default=[])
    cn.add_argument('--ignore-bypass', action='store_true')
    bl = sub.add_parser('block')
    for n in ('x', 'y', 'z'):
        bl.add_argument(n, type=int)
    bl.add_argument('to', type=int, nargs='*')
    s = sub.add_parser('say')
    s.add_argument('text')
    s.add_argument('--to', default='@a')
    bc = sub.add_parser('broadcast')
    bc.add_argument('text')
    bc.add_argument('--to')
    sub.add_parser('color').add_argument('color', help='gold, "#rrggbb" or "#rrggbb-#rrggbb" (with quotes), remote servers only')
    sub.add_parser('discord').add_argument('text')
    w = sub.add_parser('watch')
    w.add_argument('--owner', action='append', default=[])
    w.add_argument('--offline-mode-confirmed', action='store_true')
    sub.add_parser('start')
    sub.add_parser('stop')
    sub.add_parser('restart').add_argument('--reason', default='Restarting the server')
    sub.add_parser('autoop')
    b = sub.add_parser('backup')
    for n in ('x0', 'z0', 'x1', 'z1'):
        b.add_argument(n, type=int)
    b.add_argument('--every', type=int, default=30)
    b.add_argument('--keep', type=int, default=12)
    ls_p = sub.add_parser('ls')
    ls_p.add_argument('path', nargs='?', default='')
    rd_p = sub.add_parser('read')
    rd_p.add_argument('path')
    rd_p.add_argument('--out')
    wr_p = sub.add_parser('write')
    wr_p.add_argument('path')
    wr_p.add_argument('local_file')
    up_p = sub.add_parser('upload-plugin')
    up_p.add_argument('local_jar')
    up_p.add_argument('--name', dest='jar_name')  # name is the server
    a = ap.parse_args()

    try:
        if a.command == 'init':
            if bool(a.dir) == bool(a.connection):
                raise SystemExit('give either --dir (local) or --connection (remote)')
            if a.connection and a.trigger:
                raise SystemExit('the phrase of a remote server is set in its console: aiconnector phrase <name> <phrase>')
            if a.dir and not os.path.exists(os.path.join(a.dir, 'server.properties')):
                raise SystemExit('that folder has no server.properties')
            if not re.fullmatch(r'[A-Za-z0-9_-]+', a.name):
                raise SystemExit('server name: letters, digits, - and _ only')
            state = os.path.join(HOME, a.name)
            cfg = {'dir': os.path.abspath(a.dir) if a.dir else None, 'remote': bool(a.connection), 'java': a.java,
                   'trigger': a.trigger, 'token_file': a.token_file, 'channel': a.channel}
            c = None
            if a.connection:
                try:
                    with open(a.connection, encoding='utf-8') as f:
                        c = json.load(f)
                    c['host'] = a.host or c.get('host')
                    c['port'] = int(c['port'])
                except (OSError, ValueError, KeyError, TypeError):
                    raise SystemExit('that connection.json could not be read') from None
                if not c['host'] or not c.get('token') or not c.get('fingerprint'):
                    raise SystemExit('connection.json is missing something; pass --host if it has no host')
            os.makedirs(state, exist_ok=True)
            if os.name == 'posix':
                os.chmod(state, 0o700)
            if c:
                write_json(os.path.join(state, 'connection.json'), c)
            write_json(os.path.join(state, 'config.json'), cfg)
            if c:
                print('saved', state)
                try:
                    s = RemoteServer(a.name, cfg).status()
                except OSError as e:
                    raise SystemExit(f'saved, but the server could not be reached: {e}') from None
                print(f'you are "{s["you"]}", and players wake you up with "{s["phrase"]}"')
                print('mode:', s.get('mode', 'elevated') + (' (restricted: only commands a normal player could run, for a player who asked)'
                      if s.get('mode') == 'restricted' else ''))
                print('connected:', s['version'], '| online-mode:', s['onlineMode'], '| players:', len(s['players']))
                if not s['onlineMode']:
                    print('WARNING: online-mode is off, anyone can join under any name, so owner names and permissions can be faked')
                return
            sv = Server(a.name, cfg)
            p = sv.props()
            print('saved', state)
            print('rcon enabled:', p.get('enable-rcon'), '| password set:', bool(p.get('rcon.password')),
                  '| online-mode:', p.get('online-mode'))
            if p.get('online-mode') != 'true':
                print('WARNING: online-mode is off, anyone can join under any name, so owner names and permissions can be faked')
            return

        sv = open_server(a.name)
        if a.command == 'status' and isinstance(sv, RemoteServer):
            try:
                print(json.dumps(sv.status()))
            except OSError as e:
                print('not reachable:', e)
        elif a.command == 'status':
            print('running:', sv.running(), '| rcon reachable:', sv.port_open(), '| dir:', sv.dir)
        elif a.command == 'attach':
            try:
                sv.offline_confirmed = a.offline_mode_confirmed
                sv.check_online_mode()
                start_point(sv, a.from_now)
                sv.say(f'{sv.agent()} is now attached to this server. Say "{sv.trigger()}" in chat to talk to me.')
            except (OSError, EOFError) as e:
                raise SystemExit(f'not attached, the server could not be reached: {e}') from None
            print('attached, and said so in chat')
        elif a.command == 'detach':
            if not a.quiet:
                try:
                    sv.say(f'{sv.agent()} is now detached from this server.')
                except (OSError, EOFError, ConnectorError):
                    pass
            if isinstance(sv, RemoteServer):
                try:
                    sv.detach()
                except (OSError, EOFError) as e:
                    raise SystemExit(f'could not tell the server we detached: {e}') from None
            print('detached')
        elif a.command == 'rcon':
            if a.player is None:
                if a.ignore_bypass:
                    raise SystemExit('NO: --ignore-bypass only works with --for UUID')
                print('\n'.join(sv.cmds(a.commands)))
            else:
                if not UUID.match(a.player):
                    raise SystemExit('NO: give the UUID, not a name')
                outs = ([sv.cmd_for(a.player, a.commands[0], ignore_bypass=a.ignore_bypass)]
                        if len(a.commands) == 1
                        else sv.cmds_for(a.player, a.commands, ignore_bypass=a.ignore_bypass))
                refused = False
                for c, out in zip(a.commands, outs):
                    if out is None:
                        print(f'NO: {a.player} is not online or may not run: {c}')
                        refused = True
                    else:
                        print(out)
                if refused or len(outs) < len(a.commands):
                    sys.exit(3)
        elif a.command == 'players':
            if not isinstance(sv, RemoteServer):
                raise SystemExit('UUIDs are only known through the AI Connector plugin')
            for p in sv.status()['players']:
                print(p['uuid'], ''.join(c if c.isprintable() else '?' for c in p['name']))
        elif a.command == 'can':
            if not UUID.match(a.player):
                raise SystemExit('NO: give the UUID, not a name')
            if not a.node and not a.lines:
                raise SystemExit('say what to check with --node or --command')
            r = sv.can(a.player, a.node, a.lines, ignore_bypass=a.ignore_bypass)
            if r is None:
                print(f'NO: {a.player} is not online, so their permissions are unknown')
                sys.exit(3)
            for what, yes in r['nodes'].items():
                print('yes' if yes else 'NO ', 'node', what)
            for what, answer in r['commands'].items():
                print({'yes': 'yes', 'no': 'NO ', 'as-player': 'AS PLAYER'}[answer], 'command', what)
            print('op:', r['op'], '| bypass:', r.get('bypass', False))
            if not all(r['nodes'].values()) or 'no' in r['commands'].values():
                sys.exit(3)
            sys.exit(5 if 'as-player' in r['commands'].values() else 0)
        elif a.command == 'block':
            if a.to and len(a.to) != 3:
                raise SystemExit('give the other corner as X2 Y2 Z2')
            if sv.running():
                sv.save(wait=3) if isinstance(sv, RemoteServer) else sv.save(wait=30)
            found = blocks(sv, (a.x, a.y, a.z), tuple(a.to) if a.to else None)
            if len(found) == 1:
                print(f'{a.x} {a.y} {a.z}:', next(iter(found.values())))
            else:
                counts = {}
                for name in found.values():
                    counts[name] = counts.get(name, 0) + 1
                print(', '.join(f'{n} {c}' for n, c in sorted(counts.items(), key=lambda kv: -kv[1])))
        elif a.command == 'say':
            reply = sv.say(a.text, to=a.to)
            if reply and reply.strip():
                sys.exit(f'NOT SENT: {reply.strip()}')       # tellraw is silent when it works
            print('sent')
        elif a.command == 'broadcast':
            if not isinstance(sv, RemoteServer):
                raise SystemExit('broadcast only works through the AI Connector plugin')
            if not a.text.strip():
                raise SystemExit('broadcast text cannot be empty')
            res = sv.broadcast(a.text, to=a.to)
            recipients = res.get('recipients') or []
            if recipients:
                print('broadcast sent to:', ', '.join(recipients))
            elif a.to:
                print(f'broadcast sent ({a.to} is not currently active)')
            else:
                print('broadcast sent (no other active agents right now)')
        elif a.command == 'color':
            if not isinstance(sv, RemoteServer):
                raise SystemExit('only remote servers have name colors')
            sv.color(a.color)
            print('changed')
        elif a.command == 'discord':
            print('sent' if sv.discord(a.text) else 'not sent (not configured or failed)')
        elif a.command == 'watch':
            sv.offline_confirmed = a.offline_mode_confirmed
            if a.owner and not isinstance(sv, RemoteServer):
                raise SystemExit('a log only has shown names, which can be faked. To have an owner, use the AI Connector plugin')
            if any(not UUID.match(o) for o in a.owner):
                raise SystemExit('give the owner as a UUID, see: players')
            sv.owners = {o.lower() for o in a.owner}
            watch(sv)
        elif a.command == 'start':
            sv.start()
            sv.discord('# Server is up')
            print('server is up')
        elif a.command == 'stop':
            print(sv.stop())
        elif a.command == 'restart':
            if isinstance(sv, RemoteServer):
                raise SystemExit('restart a remote server on its own machine')
            if sv.running():
                sv.say(a.reason + '. Back shortly.', color='yellow')
                time.sleep(10)
                sv.stop()
            sv.start()
            sv.discord('# Server is up')
            print('server is back up')
        elif a.command == 'autoop':
            autoop(sv)
        elif a.command == 'backup':
            backup(sv, a.x0, a.z0, a.x1, a.z1, max(a.every, 1), a.keep)
        elif a.command == 'ls':
            for e in sv.list_files(a.path):
                stamp = time.strftime('%Y-%m-%d %H:%M', time.localtime(e['modified'] / 1000))
                if e['dir']:
                    print(f'd {"-":>10}  {stamp}  {e["name"]}/')
                else:
                    print(f'f {e["size"]:>10}  {stamp}  {e["name"]}')
        elif a.command == 'read':
            data = sv.read_file(a.path)
            if a.out:
                out_dir = os.path.dirname(os.path.abspath(a.out))
                if out_dir:
                    os.makedirs(out_dir, exist_ok=True)
                tmp = f'{a.out}.{os.getpid()}.tmp'
                try:
                    with open(tmp, 'wb') as f:
                        f.write(data)
                    os.replace(tmp, a.out)
                except BaseException:
                    try:
                        os.unlink(tmp)
                    except OSError:
                        pass
                    raise
                print(f'saved {a.out} ({len(data)} bytes)')
            else:
                try:
                    if b'\0' in data:
                        raise ValueError
                    data.decode('utf-8')
                except ValueError:
                    raise SystemExit(f'{a.path} is not UTF-8 text, save it with --out FILE') from None
                sys.stdout.flush()
                sys.stdout.buffer.write(data)  # as it is, without changing line endings
        elif a.command == 'write':
            if not os.path.isfile(a.local_file):
                raise SystemExit(f'local file not found: {a.local_file}')
            with open(a.local_file, 'rb') as f:
                data = f.read()
            res = sv.write_file(a.path, data)
            print(f'wrote {res["path"]} ({res["size"]} bytes, sha256={res["sha256"][:12]})')
        elif a.command == 'upload-plugin':
            res = sv.upload_plugin(a.local_jar, name=a.jar_name)
            print(f'uploaded {res["path"]} ({res["size"]} bytes, sha256={res["sha256"][:12]})')
            if res.get('installed'):
                print(f'{res["plugin"]} gets replaced on the next restart')
            elif 'installed' in res:
                print(f'WARNING: no loaded plugin is called {res["plugin"]}. Paper only updates installed plugins '
                      'from plugins/update/, so a new one will not load')
            else:
                print('not checked: Paper uses it on the next restart only if a plugin with the same name is installed '
                      'and settings.update-folder in bukkit.yml is "update"')
    except (AuthError, DisabledError, RconError, ConnectorError, ValueError) as e:
        raise SystemExit(str(e)) from None
    except OSError as e:
        if a.command not in ('ls', 'read', 'write', 'upload-plugin'):
            raise
        raise SystemExit(f'{a.command} failed: {e}') from None


if __name__ == '__main__':
    main()
