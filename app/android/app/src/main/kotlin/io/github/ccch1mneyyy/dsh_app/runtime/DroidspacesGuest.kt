package io.github.ccch1mneyyy.dsh_app.runtime

/** Fixed guest programs passed to /usr/bin/python3 -I, always as the requested guest account.
 * They never run on Android. The passwd home is an identity fact, not a Dart/guest-env argument.
 */
internal object DroidspacesGuest {
    val scope = """
import os, sys, pwd, stat, re, json, tempfile, signal
from pathlib import Path

def need(ok, message):
    if not ok: raise SystemExit(message)

app, container, user, hostnet, hostuser = sys.argv[1:6]
args = sys.argv[6:]
need(hostnet and os.readlink('/proc/self/ns/net') == hostnet, 'host network required')
# A UID in a remapped user namespace is not the Android UID seen by SO_PEERCRED.
need(hostuser and os.readlink('/proc/self/ns/user') == hostuser, 'guest UID namespace mismatch')
account = pwd.getpwnam(user)
uid = os.geteuid()
need(account.pw_uid == uid, 'guest UID mismatch')
home = Path(account.pw_dir)
# These paths are also embedded in the packaged sh, YAML and JS. Reject a non-literal home.
need(re.fullmatch(r'/(?:[A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+', str(home)) and '..' not in home.parts, 'unsupported passwd home')
for p in (*reversed(home.parents), home):
    s = p.lstat()
    protected = not s.st_mode & 0o022 or (p != home and s.st_uid == 0 and s.st_mode & stat.S_ISVTX)
    need(stat.S_ISDIR(s.st_mode) and s.st_uid in (0, uid) and protected, 'untrusted home ancestry')
need(home.stat().st_uid == uid, 'guest does not own its home')
os.umask(0o077)
base = home / ('.dsh-go-' + app + '-' + container)
data = base / 'data'
owner = ['dsh-go-droidspaces-1', app, container, uid]

def private_dir(p, create=False):
    if create: p.mkdir(mode=0o700, exist_ok=True)
    s = p.lstat()
    need(stat.S_ISDIR(s.st_mode) and s.st_uid == uid and not s.st_mode & 0o077, 'unowned private directory')

def regular(p):
    s = p.lstat()
    need(stat.S_ISREG(s.st_mode) and s.st_uid == uid and s.st_nlink == 1, 'unowned regular file')

def stamp(p):
    regular(p)
    need(p.stat().st_size <= 8192, 'invalid deployment marker')
    return json.loads(p.read_bytes())

def mark(p, value):
    with p.open('x') as f: json.dump(value, f)

def publish_new(source, dest):
    import ctypes, errno
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.renameat2(-100, os.fsencode(source), -100, os.fsencode(dest), 1) == 0: return True
    if ctypes.get_errno() == errno.EEXIST: return False
    raise OSError(ctypes.get_errno(), 'publish private directory')

def scope(create=False):
    if create and not os.path.lexists(base):
        # Publish the marker with its directory. A foreign directory is never adopted, even if empty.
        with tempfile.TemporaryDirectory(prefix='.dsh-go-init-', dir=home) as staging:
            fresh = Path(staging) / 'new'
            fresh.mkdir(0o700)
            mark(fresh / '.owner', owner)
            try:
                publish_new(fresh, base)
            except (AttributeError, OSError):
                # Some container kernels do not expose renameat2; mkdir is still an exclusive claim.
                try: os.mkdir(base, 0o700)
                except FileExistsError: pass
                else:
                    for item in fresh.iterdir(): os.replace(item, base / item.name)
    private_dir(base)
    need(stamp(base / '.owner') == owner, 'deployment owner mismatch')

def release(name):
    need(re.fullmatch(r'engine-[a-z0-9_]+', name), 'invalid engine pointer')
    p = base / name
    private_dir(p)
    info = stamp(p / '.release')
    need(info[:2] == [owner, name] and len(info) == 3, 'unowned engine')
    return p, info[2]

def current():
    link = base / 'current'
    need(link.is_symlink() and link.lstat().st_uid == uid, 'unowned current pointer')
    return release(os.readlink(link))

def run_record(run):
    p = base / ('run-' + run)
    private_dir(p)
    record = stamp(p / '.run')
    need(record[:2] == [owner, run] and len(record) == 4, 'unowned launch')
    return p, release(record[2])[0], record[3]

def identity(run): return 'droidspaces:' + app + ':' + container + ':' + run
""".trimIndent()

    val probe = """
# Test the kernel/user capability before advertising a launch that cannot subsequently be signalled.
fd = os.pidfd_open(os.getpid())
try: signal.pidfd_send_signal(fd, 0)
finally: os.close(fd)
version = None
if os.path.lexists(base):
    scope()
    if os.path.lexists(base / 'current'):
        p, version = current()
        files = ('bin/dsh', 'bin/node', 'bin/pnpm', 'opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js',
                 'opt/dsh-go/boot-cache.mjs', 'opt/dsh-go/dsh-go-bridge/lib/index.js',
                 'etc/dsh-app/dsh-web.patch.yml', 'usr/local/lib/node_modules/pnpm/bin/pnpm.mjs')
        # A damaged owned release may be repaired by staging a new one; never adopt a foreign pointer.
        if not all((p/f).is_file() and (p/f).resolve().is_relative_to(p) for f in files): version = None
print(json.dumps(dict(uid=uid, version=version)))
""".trimIndent()

    /** The tar producer emits a digest/EOF frame only on exit 0. No guest tar runs as installer root. */
    val archive = """
import hashlib, io, struct, tarfile, shutil, time

def stage(name):
    # Fixed progress markers only: they locate a failure without echoing paths or file contents.
    print('dsh-deploy-stage:' + name, file=sys.stderr, flush=True)

def before_deadline():
    # su/Droidspaces may outlive the Android client after a timeout. Never publish a late result.
    need(time.time() < float(args[-1]), 'deployment deadline expired')

class Frames(io.RawIOBase):
    def __init__(self): self.left, self.done, self.hash = 0, False, hashlib.sha256()
    def readable(self): return True
    def exact(self, n):
        b = sys.stdin.buffer.read(n)
        need(len(b) == n, 'incomplete transfer')
        return b
    def readinto(self, dst):
        if self.done: return 0
        if not self.left:
            self.left = struct.unpack('>I', self.exact(4))[0]
            if self.left == 0:
                need(self.exact(32) == self.hash.digest(), 'transfer digest mismatch')
                self.done = True
                return 0
            need(self.left <= 65536, 'invalid transfer frame')
        b = self.exact(min(self.left, len(dst)))
        dst[:len(b)] = b
        self.left -= len(b)
        self.hash.update(b)
        return len(b)

def unpack(stage, entries, trees=()):
    # Fresh private directory; create links LAST so no tar member can write through a link.
    seen, dirs, links = set(), {stage}, []
    def directory(p):
        if p not in dirs:
            directory(p.parent)
            p.mkdir(0o700)
            dirs.add(p)
    stream = io.BufferedReader(Frames(), 65536)
    with tarfile.open(mode='r|', fileobj=stream) as tar:
        for m in tar:
            name = m.name.rstrip('/')
            need(all(s not in ('', '.', '..') for s in name.split('/')) and name not in seen, 'invalid archive member')
            need(name in entries or any(name.startswith(t + '/') for t in trees), 'unexpected archive member')
            seen.add(name)
            p = stage / name
            directory(p.parent)
            if m.isdir(): directory(p)
            elif m.isreg():
                with p.open('xb') as out:
                    shutil.copyfileobj(tar.extractfile(m), out, 65536)
                    os.fchmod(out.fileno(), 0o700 if m.mode & 0o111 else 0o600)
            else:
                need(trees and (m.issym() or m.islnk()) and not os.path.isabs(m.linkname), 'unsupported archive link')
                links.append((p, m.linkname, m.issym()))
    while stream.read(65536): pass
    need(set(entries) <= seen, 'incomplete archive')
    for p, target, symbolic in links:
        if symbolic: p.symlink_to(target)
        else:
            src = stage / target
            need('..' not in Path(target).parts and src.resolve().is_relative_to(stage) and src.is_file() and not src.is_symlink(), 'invalid hard link')
            os.link(src, p, follow_symlinks=False)
    for p, _, _ in links:
        need(p.resolve().is_relative_to(stage), 'archive link outside deployment')

# Only packaging-owned text files enter this mapping, never conversation content, bridge JSON, or CLI secrets.
core_paths = ('/opt/node', '/opt/dsh', '/opt/dsh-go', '/etc/dsh-app', '/usr/local/lib/node_modules/pnpm', '/usr/local/bin/dsh')
def relocate(text, engine, run=None):
    roots = {s: str(engine) + s for s in core_paths}
    roots.update({'/usr/local/bin/' + name: str(engine / 'bin' / name) for name in ('node','npm','npx','pnpm','pnpx','pn','pnx')})
    roots['/root/.dsh'] = str(data)
    if run:
        for s in ('/opt/dsh-app', '/var/lib/dsh-app'): roots[s] = str(run) + s
    pattern = '|'.join(re.escape(k) for k in sorted(roots, key=len, reverse=True))
    return re.sub('(?:' + pattern + r')(?![A-Za-z0-9_.-])', lambda m: roots[m[0]], text)

def replace_text(p, text):
    regular(p)
    p.write_text(text, encoding='utf-8')

def check_patches(engine, stage, final, patches):
    if not patches: return
    import subprocess
    # Parse with DSH's own js-yaml; !!js is parsed as inert text, never evaluated by the installer.
    js = '''const fs=require('node:fs'), {createRequire}=require('node:module');
const yaml=createRequire(process.argv[1])('js-yaml');
const schema=yaml.DEFAULT_SCHEMA.extend([new yaml.Type('tag:yaml.org,2002:js',{kind:'scalar'})]);
const refs=[]; function visit(x){ if(typeof x==='string' && x.startsWith('/')) refs.push(x);
  else if(x && typeof x==='object') Object.values(x).forEach(visit); }
for(const p of process.argv.slice(2)){const rows=yaml.load(fs.readFileSync(p,'utf8'),{schema});
  if(!Array.isArray(rows)||!rows.length) throw Error('invalid overlay'); visit(rows);}
process.stdout.write(JSON.stringify(refs));'''
    cli = engine / 'opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js'
    result = subprocess.run([engine/'opt/node/bin/node', '-e', js, cli, *patches], cwd=stage,
        env={'PATH':'/usr/bin:/bin','HOME':str(stage)}, stdin=subprocess.DEVNULL, capture_output=True, check=True, timeout=15)
    for ref in map(Path, json.loads(result.stdout)):
        if ref == data/'session-search.sqlite': continue
        if ref.is_relative_to(final): target = stage / ref.relative_to(final)
        elif ref.is_relative_to(engine): target = ref
        else: raise SystemExit('overlay references shared path')
        need(target.is_file() and (target.resolve().is_relative_to(stage) or target.resolve().is_relative_to(engine)), 'missing overlay target')
""".trimIndent()

    val engine = """
import subprocess
version, entries = args[0], json.loads(args[1])
stage('scope')
scope(create=True)
if os.path.lexists(base / 'current'): current()
engine = Path(tempfile.mkdtemp(prefix='engine-', dir=base))
link = base / ('.switch-' + engine.name)
try:
    stage('transfer')
    unpack(engine, entries, ('opt/node', 'opt/dsh', 'opt/dsh-go/dsh-go-bridge', 'usr/local/lib/node_modules/pnpm'))
    stage('verify')
    def file(rel):
        p = engine / rel
        regular(p)
        return p
    info = json.loads(file('etc/dsh-app/runtime.json').read_bytes())
    need(info['runtimeVersion'] == version, 'runtime manifest version mismatch')
    node = file('opt/node/bin/node')
    main = file('opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js')
    boot = file('opt/dsh-go/boot-cache.mjs')
    patch = file('etc/dsh-app/dsh-web.patch.yml')
    bridge = file('opt/dsh-go/dsh-go-bridge/lib/index.js')
    shim = file('usr/local/bin/dsh')
    for p in (boot, patch, shim): replace_text(p, relocate(p.read_text(), engine))
    need(all(str(p) in shim.read_text() for p in (node, main, boot)), 'unsupported packaged launcher')
    need(str(bridge) in patch.read_text(), 'missing packaged bridge')
    npmrc = file('opt/node/etc/npmrc')
    replace_text(npmrc, npmrc.read_text().replace('prefix=/usr/local\n', 'prefix=' + str(base / 'npm-global') + '\n'))
    bin = engine / 'bin'
    bin.mkdir(0o700)
    # The stable current/bin/dsh also selects private state/tools from an ordinary guest shell.
    wrapper = bin / 'dsh'
    wrapper.write_text('#!/bin/sh\nexport HOME='+str(base/'home')+' DSH_HOME='+str(data)+' npm_config_prefix='+str(base/'npm-global')+
                       '\nexport PATH='+str(bin)+':'+str(engine/'opt/node/bin')+':/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\nexec '+str(shim)+' "${'$'}@"\n')
    wrapper.chmod(0o700)
    (bin / 'node').symlink_to('../opt/node/bin/node')
    for name in ('npm', 'npx', 'corepack'):
        if (engine / 'opt/node/bin' / name).is_file(): (bin / name).symlink_to('../opt/node/bin/' + name)
    for name, cli in [('pnpm','pnpm'), ('pn','pnpm'), ('pnpx','pnpx'), ('pnx','pnpx')]:
        target = file('usr/local/lib/node_modules/pnpm/bin/' + cli + '.mjs')
        entry = bin / name
        entry.write_text('#!/bin/sh\nexec ' + str(node) + ' ' + str(target) + ' "${'$'}@"\n')
        entry.chmod(0o700)
    # Smoke the actual private executables in a disposable HOME before the atomic pointer switch.
    stage('smoke')
    with tempfile.TemporaryDirectory(dir=engine) as scratch:
        env = dict(HOME=scratch, DSH_HOME=scratch+'/.dsh', PATH=str(bin)+':/usr/bin:/bin', NO_COLOR='1')
        subprocess.run(['/bin/sh', '-n', wrapper], env=env, cwd=scratch, check=True)
        for exe in (node, shim, bin / 'pnpm'):
            subprocess.run([exe, '--version'], cwd=scratch, env=env, stdin=subprocess.DEVNULL,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=30)
        subprocess.run([node, '--import='+boot.as_uri(), '--input-type=module', '-e',
                        'const b=await import(process.argv[1]); if(b.name!=="dsh-go-bridge") process.exit(1)', bridge.as_uri()],
                       env=env, cwd=scratch, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, check=True, timeout=15)
    check_patches(engine, engine, engine, [patch])
    stage('publish')
    for path in (data, base/'home', base/'npm-global'): private_dir(path, True)
    mark(engine / '.release', [owner, engine.name, version])
    link.symlink_to(engine.name)
    if os.path.lexists(base / 'current'): current()
    before_deadline()
    os.replace(link, base / 'current')
except BaseException:
    if link.is_symlink(): link.unlink()
    active = base / 'current'
    if not active.is_symlink() or os.readlink(active) != engine.name: shutil.rmtree(engine)
    raise
""".trimIndent()

    val overlay = """
import subprocess
run, entries, storage = args[0], json.loads(args[1]), args[2] == 'true'
need(uid == int(args[3]), 'bridge UID no longer matches guest')
scope()
engine, _ = current()
private_dir(data, True)
private_dir(base / 'home', True)
final = base / ('run-' + run)
need(not os.path.lexists(final), 'launch id already used')
with tempfile.TemporaryDirectory(prefix='.overlay-', dir=base) as tmp:
    stage = Path(tmp) / 'new'
    stage.mkdir(0o700)
    if entries: unpack(stage, entries)
    patches = []
    for rel in entries:
        p = stage / rel
        regular(p)
        if rel == 'var/lib/dsh-app/phone/bridge.json':
            cfg = json.loads(p.read_bytes())
            need(isinstance(cfg.get('token'), str) and cfg['token'] and (cfg.get('abstract') or cfg.get('tcpPort')), 'missing phone endpoint')
            continue
        text = relocate(p.read_text(), engine, final)
        replace_text(p, text)
        if rel.endswith('.yml'): patches.append('/' + rel)
        if rel.endswith(('.mjs','.cjs')):
            subprocess.run([engine / 'bin/node', '--check', p], env={'HOME':str(stage),'PATH':'/usr/bin:/bin'},
                           stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=15)
    check_patches(engine, stage, final, [stage / rel.lstrip('/') for rel in patches])
    # No writes to the account's existing home or chosen workspace.
    shortcut = base / 'home/手机存储'
    targets = ('/storage/emulated/0', '/sdcard')
    if storage:
        target = next((t for t in targets if Path(t).is_dir()), None)
        need(target, 'phone storage is not mounted in guest')
        if not os.path.lexists(shortcut): shortcut.symlink_to(target)
    elif shortcut.is_symlink() and os.readlink(shortcut) in targets: shortcut.unlink()
    mark(stage / '.run', [owner, run, engine.name, patches])
    before_deadline()
    need(publish_new(stage, final), 'launch id already used')
""".trimIndent()

    val launch = """
run, workdir, port = args[:3]
requested = json.loads(args[3])
raw_env = sys.stdin.buffer.read(128 * 1024 + 1)
need(len(raw_env) <= 128 * 1024, 'invalid launch environment length')
env = json.loads(raw_env)
need(isinstance(env, dict) and all(isinstance(k, str) and isinstance(v, str) for k, v in env.items()), 'invalid launch environment')
scope()
p, engine, installed = run_record(run)
need(set(installed) == set(requested), 'launch overlay set mismatch')
private_dir(data)
private_dir(base / 'home')
env.update(HOME=str(base/'home'), USER=user, LOGNAME=user, DSH_HOME=str(data), TMPDIR='/tmp',
           DSH_GO_RUNTIME_ROOT=identity(run), PATH=str(engine/'bin')+':'+str(engine/'opt/node/bin')+':/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin')
env['npm_config_prefix'] = str(base/'npm-global')
# Like AGY, make the selected initial working directory usable on first launch.
# Existing projects are left intact; a non-directory or inaccessible path remains an error.
Path(workdir).mkdir(parents=True, exist_ok=True)
os.chdir(workdir)
cli = engine / 'bin/dsh'
argv = [str(cli), 'web', '--patch', str(engine/'etc/dsh-app/dsh-web.patch.yml')]
for patch in requested: argv += ['--patch', str(p / patch.lstrip('/'))]
os.execve(cli, argv + ['--host', '127.0.0.1', '--port', port, '--no-open'], env)
""".trimIndent()

    /** File destinations are selected by operation, never an absolute path or mode from a caller. */
    val writeData = """
import uuid
scope()
private_dir(data)
operation, *params = args
payload = sys.stdin.buffer.read()

def parent_fd(root, parts, exclusive=False):
    flags = os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY
    fd = os.open(root, flags)
    try:
        for i, part in enumerate(parts):
            need(re.fullmatch(r'[A-Za-z0-9_-][A-Za-z0-9._-]*', part), 'invalid data path')
            try: os.mkdir(part, mode=0o700, dir_fd=fd)
            except FileExistsError:
                if exclusive and i == len(parts)-1: raise SystemExit(42)
            nxt = os.open(part, flags, dir_fd=fd)
            os.close(fd)
            fd = nxt
            s = os.fstat(fd)
            need(s.st_uid == uid and not s.st_mode & 0o022, 'untrusted data directory')
        return fd
    except BaseException:
        os.close(fd)
        raise

def old(fd, name, limit):
    try: handle = os.open(name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=fd)
    except FileNotFoundError: return None
    with os.fdopen(handle, 'rb') as f:
        s = os.fstat(f.fileno())
        need(stat.S_ISREG(s.st_mode) and s.st_uid == uid and s.st_nlink == 1, 'untrusted data file')
        return f.read(limit)

def put(fd, name, value):
    need(re.fullmatch(r'[A-Za-z0-9_-][A-Za-z0-9._-]*', name), 'invalid file name')
    temp = '.dsh-go-' + uuid.uuid4().hex
    handle = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=fd)
    try:
        with os.fdopen(handle, 'wb') as f: f.write(value)
        os.replace(temp, name, src_dir_fd=fd, dst_dir_fd=fd)
    finally:
        try: os.unlink(temp, dir_fd=fd)
        except FileNotFoundError: pass

if operation == 'phone-config':
    run, _, patches = run_record(params[0])
    need('/opt/dsh-app/phone/phone.patch.yml' in patches, 'phone not mounted')
    fd = parent_fd(run, ['var','lib','dsh-app','phone'])
    try:
        need(old(fd, 'bridge.json', 0) is not None, 'missing run endpoint')
        put(fd, 'bridge.json', payload)
    finally: os.close(fd)
elif operation == 'agents':
    fd = parent_fd(data, [])
    try:
        previous = old(fd, 'AGENTS.md', 128)
        if previous is None or previous.startswith(b'<!-- dsh-app:managed'):
            payload = payload.replace('`/root/手机存储`'.encode(), ('`' + str(base/'home/手机存储') + '`').encode())
            put(fd, 'AGENTS.md', payload)
    finally: os.close(fd)
elif operation == 'diagnostic':
    fd = parent_fd(data, ['dsh-app'])
    name = 'diagnostics-manual.md' if params[0] == 'true' else 'diagnostics.md'
    try: put(fd, name, payload)
    finally: os.close(fd)
    print(str(data / 'dsh-app' / name))
elif operation == 'phone-skill':
    fd = parent_fd(data, ['skills', params[0]], exclusive=True)
    try: put(fd, 'SKILL.md', payload)
    finally: os.close(fd)
elif operation == 'managed-skill':
    files = json.loads(payload)
    def managed(text):
        fm = re.match(r'^---\r?\n([\s\S]*?)\r?\n---', text)
        return fm and any(line.lstrip().startswith('# dsh-go:managed') for line in fm[1].splitlines())
    need(managed(files['SKILL.md']), 'invalid managed skill')
    root = ['skills', params[0]]
    fd = parent_fd(data, root)
    try: previous = old(fd, 'SKILL.md', 524289)
    finally: os.close(fd)
    if previous is not None and not managed(previous.decode('utf-8-sig', errors='replace')):
        print('userOwned'); sys.exit(0)
    changed = False
    for rel in sorted(files, key=lambda name: name == 'SKILL.md'):
        *dirs, name = rel.split('/')
        fd = parent_fd(data, root + dirs)
        try:
            value = files[rel].encode()
            if old(fd, name, len(value)+1) != value:
                put(fd, name, value)
                changed = True
        finally: os.close(fd)
    print('installed' if previous is None else ('updated' if changed else 'unchanged'))
else: raise SystemExit('unknown data operation')
""".trimIndent()

    val signalOwned = """
run, sig = args
scope()
run_dir, _, _ = run_record(run)
marker = ('DSH_GO_RUNTIME_ROOT=' + identity(run)).encode()
sig = {'TERM':signal.SIGTERM, 'KILL':signal.SIGKILL}[sig]
import time
deadline = time.monotonic() + 2
while True:
    unverified, sent = False, False
    for path in Path('/proc').iterdir():
        if not path.name.isdecimal() or int(path.name) in (1, os.getpid()): continue
        fd = None
        try:
            if path.stat().st_uid != uid: continue
            # Pin the process before reading its environment. PID reuse cannot retarget this fd.
            fd = os.pidfd_open(int(path.name))
            if marker in (path/'environ').read_bytes().split(b'\0'):
                signal.pidfd_send_signal(fd, sig)
                sent = True
        except (FileNotFoundError, ProcessLookupError): pass
        except PermissionError: unverified = True
        finally:
            if fd is not None: os.close(fd)
    need(not unverified, 'incomplete process observation')
    if sig == signal.SIGTERM or not sent: break
    need(time.monotonic() < deadline, 'process still running')
    time.sleep(0.025)
if sig == signal.SIGKILL:
    parent = run_dir
    for component in ('var', 'lib', 'dsh-app', 'phone'):
        parent = parent / component
        if not os.path.lexists(parent): break
        private_dir(parent)
    else:
        endpoint = parent / 'bridge.json'
        if os.path.lexists(endpoint):
            regular(endpoint)
            endpoint.unlink()
""".trimIndent()
}
