#!/usr/bin/env python3
"""Build, check, pack and sign ZStack feature plugin packages (.zpkg).

  build --plugin-dir DIR [--ui-dir UI] --out DIR [--platform-lib WEB-INF/lib] [--key PRIVATE_KEY_PEM] [--mvn-args ARGS]
  check --plugin-dir DIR [--ui-dir UI] --platform-lib WEB-INF/lib [--jdeps-output FILE] [--hot-list FILE]
  pack  --plugin-dir DIR [--ui-dir UI] --out DIR
  sign  --package PKG --key PRIVATE_KEY_PEM

DIR is either a plugin project made from template/ (plugin.yaml, pom.xml, target/*.jar, src/main/zpkg/)
or an unpacked package (plugin.yaml, lib/, classes/, db/, drivers/, agent/, ui/). UI is the plugin's UI
package in zstack-ui-next (dist/ built by `pnpm run build`, routes.json, menus.json, slots.json, locale/).
build runs `mvn clean package` in DIR and `pnpm run build` in UI, then check (with --platform-lib), writes
activation (R or H) to plugin.yaml, packs and signs (with --key).
"""
import argparse
import ast
import fnmatch
import glob
import hashlib
import io
import json
import os
import re
import shlex
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
MANIFEST = 'META-INF/MANIFEST.sha256'
SIGNATURE = 'META-INF/zpkg.sig'
DESCRIPTOR = 'plugin.yaml'
PACKAGE_ROOTS = ('lib/', 'classes/', 'db/', 'drivers/', 'agent/', 'ui/')
# the ui part has fixed paths so that zstack-ctl and the BFF read it without a path table (SDK spec 7.1, P4 design 5.1);
# plugin code does not run in the BFF, which all users share and which cannot unload it
UI_PATHS = {'remote': 'ui/remote/', 'routes': 'ui/routes.json', 'menus': 'ui/menus.json', 'slots': 'ui/slots.json',
            'i18n': 'ui/locale/'}
UI_LOCALES = ('zh-CN', 'en-US')
UI_SLOTS = (('detail.tab', 'Host'),)
# what the kvmagent part of a plugin may import besides the standard library; its own modules are imported
# relatively (SDK spec 5.3)
AGENT_ALLOWED_MODULES = ('zstacklib.utils.jsonobject', 'zstacklib.utils.http', 'zstacklib.utils.log', 'zstacklib.utils.shell',
                         'zstacklib.utils.bash', 'zstacklib.utils.linux', 'zstacklib.utils.lock', 'zstacklib.utils.thread',
                         'kvmagent.kvmagent', 'kvmagent.sdk')
ERROR_CODE = re.compile(r'^ORG_ZSTACK_[A-Z0-9_]+_\d{5}$')
JAR_VERSION = re.compile(r'^(.*?)-\d[\w.]*\.jar$')
ENTITY = 'Ljavax/persistence/Entity;'
REST_REQUEST = 'Lorg/zstack/header/rest/RestRequest;'
# the upgrade gate holds and the UI channel lets through only writes under /<plugin id>/
WRITE_METHODS = ('POST', 'PUT', 'PATCH', 'DELETE')
# what the platform registers only when it starts, a plugin using it is laid into the war before a start (R):
# by super class or interface ...
STARTUP_ONLY_SUPERS = {'org.zstack.header.query.APIQueryMessage': 'query API',
                         'org.zstack.header.vo.ResourceVO': 'resource',
                         'org.zstack.zwatch.namespace.AbstractNamespace': 'zwatch namespace',
                         'org.zstack.zwatch.datatype.Namespace': 'zwatch namespace'}
# ... and by annotation
STARTUP_ONLY_ANNOTATIONS = {'Lorg/zstack/header/search/Inventory;': 'inventory',
                              'Lorg/zstack/header/longjob/LongJobFor;': 'long job',
                              'Lorg/zstack/header/tag/TagDefinition;': 'system tag'}
# the platform classes hot loading is verified with, a plugin referencing others starts with the platform (R)
HOTLOAD_LIST = os.path.join(HERE, 'hotload-v2.txt')
# every host gets the agent part, plugin.yaml and agent/ as zstack-ctl packs them, in one command
AGENT_ARCHIVE_LIMIT = 10 * 1024 * 1024


def load_allowlist(path):
    allow, deny = [], []
    with open(path) as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith('#'):
                (deny if line.startswith('!') else allow).append(line.lstrip('!'))
    return allow, deny


def allowed(cls, allow, deny):
    if any(fnmatch.fnmatchcase(cls, p) for p in deny):
        return False
    return any(fnmatch.fnmatchcase(cls, p) for p in allow)


def jdeps_references(output, platform_jars):
    """Platform classes referenced in `jdeps -verbose:class` output; JDK classes carry no archive name."""
    refs = set()
    for line in output.splitlines():
        tokens = line.split()
        if len(tokens) >= 3 and tokens[0] == '->' and tokens[2] in platform_jars:
            refs.add(tokens[1])
    return refs


def _constant_pool(data):
    """The UTF-8 and class entries of a class file's constant pool, and where the pool ends."""
    count = struct.unpack('>H', data[8:10])[0]
    pos, index = 10, 1
    utf8, classes = {}, {}
    sizes = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    while index < count:
        tag = data[pos]
        if tag == 1:
            length = struct.unpack('>H', data[pos + 1:pos + 3])[0]
            utf8[index] = data[pos + 3:pos + 3 + length].decode('utf-8', 'replace')
            pos += 3 + length
        else:
            if tag == 7:
                classes[index] = struct.unpack('>H', data[pos + 1:pos + 3])[0]
            pos += 1 + sizes[tag]
        # long and double take two slots
        index += 2 if tag in (5, 6) else 1
    return utf8, classes, pos


def class_info(data):
    """The name of a class file, the strings of its constant pool, and its super class and interfaces."""
    utf8, classes, pos = _constant_pool(data)
    this_class, super_class, count = struct.unpack('>HHH', data[pos + 2:pos + 8])
    interfaces = struct.unpack('>%dH' % count, data[pos + 8:pos + 8 + 2 * count])

    def name(index):
        return utf8[classes[index]].replace('/', '.')
    return name(this_class), list(utf8.values()), [name(i) for i in (super_class,) + interfaces if i]


def rest_requests(data):
    """The (paths, method) of the @RestRequest on a class file, from its class-level RuntimeVisibleAnnotations."""
    utf8, _, pos = _constant_pool(data)

    def u2(at):
        return struct.unpack('>H', data[at:at + 2])[0]

    def skip_attributes(at):
        count = u2(at)
        at += 2
        for _ in range(count):
            at += 6 + struct.unpack('>I', data[at + 2:at + 6])[0]
        return at

    def element(at):
        tag = chr(data[at])
        if tag == 'e':
            return utf8[u2(at + 3)], at + 5
        if tag == '[':
            values, count, at = [], u2(at + 1), at + 3
            for _ in range(count):
                value, at = element(at)
                values.append(value)
            return values, at
        if tag == '@':
            return annotation(at + 1)
        return (utf8[u2(at + 1)] if tag == 's' else None), at + 3

    def annotation(at):
        type_name, count, values, at = utf8[u2(at)], u2(at + 2), {}, at + 4
        for _ in range(count):
            name = utf8[u2(at)]
            values[name], at = element(at + 2)
        return (type_name, values), at

    pos += 8 + 2 * u2(pos + 6)
    for _ in ('fields', 'methods'):
        count, pos = u2(pos), pos + 2
        for _ in range(count):
            pos = skip_attributes(pos + 6)
    found = []
    count, pos = u2(pos), pos + 2
    for _ in range(count):
        end = pos + 6 + struct.unpack('>I', data[pos + 2:pos + 6])[0]
        if utf8.get(u2(pos)) == 'RuntimeVisibleAnnotations':
            at = pos + 8
            for _ in range(u2(pos + 6)):
                (type_name, values), at = annotation(at)
                if type_name == REST_REQUEST:
                    found.append(([values['path']] + (values.get('optionalPaths') or []), values.get('method')))
        pos = end
    return found


def plugin_jars(stage):
    return sorted(glob.glob(os.path.join(stage, 'lib', '*.jar')) + glob.glob(os.path.join(stage, 'drivers', '*.jar')))


def plugin_classes(stage):
    for jar in plugin_jars(stage):
        try:
            with zipfile.ZipFile(jar) as z:
                for name in z.namelist():
                    if name.endswith('.class'):
                        data = z.read(name)
                        name, strings, supers = class_info(data)
                        yield name, strings, supers, rest_requests(data) if REST_REQUEST in strings else []
        except zipfile.BadZipfile:
            continue


def platform_entity_names(platform_lib):
    """Simple names of the platform's entity classes; a byte search spares parsing every platform class."""
    names = set()
    key = ENTITY.encode('utf-8')
    for jar in sorted(glob.glob(os.path.join(platform_lib, '*.jar'))):
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.startswith('org/zstack/') and n.endswith('.class'):
                        data = z.read(n)
                        if key in data and ENTITY in class_info(data)[1]:
                            names.add(n[:-len('.class')].rsplit('/', 1)[-1])
        except zipfile.BadZipfile:
            continue
    return names


def _unsupported_kind(name, hierarchy, seen=()):
    # through the plugin's own classes; extending a platform class off the hot list is a startup reference already
    for s in hierarchy.get(name, ()):
        if s in STARTUP_ONLY_SUPERS:
            return STARTUP_ONLY_SUPERS[s]
        if s in hierarchy and s not in seen:
            kind = _unsupported_kind(s, hierarchy, seen + (name,))
            if kind:
                return kind
    return None


def run_jdeps(stage, platform_lib):
    jdeps = os.path.join(os.environ['JAVA_HOME'], 'bin', 'jdeps') if os.environ.get('JAVA_HOME') else 'jdeps'
    out = []
    for jar in plugin_jars(stage):
        out.append(subprocess.check_output([jdeps, '-verbose:class', '-cp', os.path.join(platform_lib, '*'), jar],
                                           stderr=subprocess.DEVNULL).decode('utf-8', 'replace'))
    return '\n'.join(out)


def agent_imports(stage):
    """(file, module) of each absolute import in the kvmagent part; 'from a import b' gives a.b, relative imports
    of the plugin's own modules are left out."""
    found = []
    for dirpath, _, names in sorted(os.walk(os.path.join(stage, 'agent', 'kvmagent'))):
        for n in sorted(names):
            if not n.endswith('.py'):
                continue
            path = os.path.join(dirpath, n)
            with open(path) as f:
                tree = ast.parse(f.read(), path)
            rel = os.path.relpath(path, stage).replace(os.sep, '/')
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    found += [(rel, a.name) for a in node.names]
                elif isinstance(node, ast.ImportFrom) and not node.level:
                    found += [(rel, '%s.%s' % (node.module, a.name)) for a in node.names]
    return found


def _agent_import_allowed(module):
    # sys.stdlib_module_names needs python 3.10
    if module.split('.')[0] in sys.stdlib_module_names:
        return True
    return any(module == m or module.startswith(m + '.') for m in AGENT_ALLOWED_MODULES)


def activation_reasons(references, classes, hot):
    """Why a plugin has to start with the platform (R); none means it can be hot loaded (H).
    hot: (allow, deny) of the hot load list."""
    allow, deny = hot
    reasons = ['startup-reference: %s' % c for c in sorted(references) if not allowed(c, allow, deny)]
    hierarchy = dict((name, supers) for name, _, supers, _ in classes)
    for name, strings, _, _ in classes:
        kind = next((k for a, k in sorted(STARTUP_ONLY_ANNOTATIONS.items()) if a in strings), None) or \
            _unsupported_kind(name, hierarchy)
        if kind:
            reasons.append('startup-registration: %s (%s)' % (name, kind))
    return reasons


def check(stage, platforms, hot_list, jdeps_outputs=None):
    """platforms: platform build -> the root of its war. Returns (problems, activation, reasons)."""
    with open(os.path.join(stage, DESCRIPTOR)) as f:
        desc = yaml.safe_load(f)
    problems = []

    (build, war), = platforms.items()
    platform_lib = os.path.join(war, 'WEB-INF', 'lib')
    platform_jars = set(os.listdir(platform_lib))
    if jdeps_outputs:
        with open(jdeps_outputs[build]) as f:
            output = f.read()
    else:
        output = run_jdeps(stage, platform_lib)

    prefix = 'ORG_ZSTACK_PLUGIN_%s_' % desc['id'].upper().replace('-', '_')
    entities = set((desc.get('mn') or {}).get('entities') or [])
    classes = sorted(plugin_classes(stage))
    reasons = activation_reasons(jdeps_references(output, platform_jars), classes, load_allowlist(hot_list))
    activation = 'R' if reasons else 'H'
    # drivers are loaded by the running management node only
    if activation == 'R' and glob.glob(os.path.join(stage, 'drivers', '*')):
        problems.append('restart-with-drivers: drivers/')
    for name, strings, _, requests in classes:
        for paths, method in requests:
            if method in WRITE_METHODS:
                problems += ['write-path-prefix: %s %s %s' % (name, method, p) for p in paths
                             if p != '/' + desc['id'] and not p.startswith('/%s/' % desc['id'])]
        for s in strings:
            if ERROR_CODE.match(s) and not s.startswith(prefix):
                problems.append('error-code-prefix: %s' % s)
        if ENTITY in strings and name not in entities:
            problems.append('undeclared-entity: %s' % name)
    # JPQL names entities by their simple names
    plugin_entities = [name for name, strings, _, _ in classes if ENTITY in strings]
    if plugin_entities:
        taken = platform_entity_names(platform_lib)
        problems += ['entity-name-taken: %s' % n for n in plugin_entities if n.rsplit('.', 1)[-1] in taken]

    for path in sorted(glob.glob(os.path.join(stage, 'classes', 'globalConfig', '*.xml'))):
        for e in ET.parse(path).iter():
            if e.tag.split('}')[-1] == 'category' and (e.text or '').strip() != desc['id']:
                problems.append('config-category: %s: %s' % (os.path.basename(path), (e.text or '').strip()))

    def base(jar):
        m = JAR_VERSION.match(jar)
        return m.group(1) if m else jar[:-len('.jar')]
    platform_bases = set(base(j) for j in platform_jars if j.endswith('.jar'))
    for jar in sorted(os.path.basename(j) for j in plugin_jars(stage)):
        if base(jar) in platform_bases:
            problems.append('jar-conflict: %s' % jar)

    for f, module in agent_imports(stage):
        if not _agent_import_allowed(module):
            problems.append('disallowed-agent-import: %s in %s' % (module, f))
    size = agent_archive_size(stage)
    if size > AGENT_ARCHIVE_LIMIT:
        problems.append('agent-too-large: %.1f MB > 10 MB' % (size / 1024.0 / 1024))
    return problems + ui_problems(stage, desc), activation, reasons


def stamp_activation(stage, activation):
    """Sets the top level activation key of plugin.yaml, keeping the rest of the file as it is."""
    path = os.path.join(stage, DESCRIPTOR)
    with open(path) as f:
        lines = f.read().splitlines(True)
    line = 'activation: %s\n' % activation
    found = [i for i, l in enumerate(lines) if re.match(r'^activation\s*:', l)]
    if found:
        lines[found[0]] = line
    else:
        if lines and not lines[-1].endswith('\n'):
            lines[-1] += '\n'
        lines.append(line)
    with open(path, 'w') as f:
        f.write(''.join(lines))


def agent_archive_size(stage):
    agent = os.path.join(stage, 'agent')
    if not os.path.isdir(agent):
        return 0
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode='w:gz') as tar:
        tar.add(os.path.join(stage, DESCRIPTOR), DESCRIPTOR)
        for dirpath, _, names in sorted(os.walk(agent)):
            for n in sorted(names):
                path = os.path.join(dirpath, n)
                tar.add(path, os.path.relpath(path, agent))
    return len(buf.getvalue())


def ui_problems(stage, desc):
    """Format problems of the ui part, the same rules zstack-ctl applies before installing."""
    ui = desc.get('ui') or {}
    if not ui:
        # zstack-ctl deploys ui/ files by their path, undeclared they would skip every check below
        return ['ui-field: ui'] if os.path.isdir(os.path.join(stage, 'ui')) else []
    pid = desc['id']
    problems = ['ui-field: %s' % k for k in sorted(ui) if UI_PATHS.get(k) != ui[k]]
    if os.path.isdir(os.path.join(stage, 'ui', 'bff')):
        problems.append('ui-bff: ui/bff/')

    def load(name, default):
        path = os.path.join(stage, *name.split('/'))
        if not os.path.exists(path):
            return default
        with open(path) as f:
            return json.load(f)

    required = ['ui/remote/mf-manifest.json'] + ['ui/locale/%s.json' % l for l in UI_LOCALES]
    problems += ['ui-missing: %s' % n for n in required if not os.path.exists(os.path.join(stage, *n.split('/')))]

    routes = load('ui/routes.json', [])
    problems += ['ui-route: %s' % r['path'] for r in routes if not r['path'].startswith('/plugin/%s/' % pid)]
    paths = set(r['path'] for r in routes)
    problems += ['ui-menu: %s' % m['key'] for m in load('ui/menus.json', [])
                 if not m['key'].startswith(pid + '.') or m['route'] not in paths]
    problems += ['ui-slot: %s %s' % (s['slot'], s['resource']) for s in load('ui/slots.json', [])
                 if (s['slot'], s['resource']) not in UI_SLOTS]

    messages = [load('ui/locale/%s.json' % l, {}) for l in UI_LOCALES]
    keys = set().union(*messages)
    problems += ['ui-i18n: %s' % k for k in sorted(keys)
                 if not k.startswith(pid + '.') or any(k not in m for m in messages)]
    return problems


def staging(plugin_dir, tmp, ui_dir=None):
    """Lays a plugin project out as a package; an unpacked package is used as it is. ui_dir: the plugin's UI package
    in zstack-ui-next, already built."""
    if not os.path.exists(os.path.join(plugin_dir, 'pom.xml')):
        return plugin_dir
    stage = os.path.join(tmp, 'stage')
    zpkg = os.path.join(plugin_dir, 'src', 'main', 'zpkg')
    if os.path.isdir(zpkg):
        shutil.copytree(zpkg, stage)
    else:
        os.makedirs(stage)
    shutil.copy(os.path.join(plugin_dir, DESCRIPTOR), stage)
    jars = [j for j in glob.glob(os.path.join(plugin_dir, 'target', '*.jar'))
            if not j.endswith('-sources.jar') and not j.endswith('-tests.jar')]
    if not jars:
        raise SystemExit('no jar in %s/target, build the project first' % plugin_dir)
    with open(os.path.join(plugin_dir, DESCRIPTOR)) as f:
        drivers = (yaml.safe_load(f) or {}).get('drivers') or []
    for jar in jars:
        # a jar declared in drivers is hot loaded as a plugin driver, the others go to WEB-INF/lib
        folder = 'drivers' if 'drivers/%s' % os.path.basename(jar) in drivers else 'lib'
        os.makedirs(os.path.join(stage, folder), exist_ok=True)
        shutil.copy(jar, os.path.join(stage, folder))
    if ui_dir:
        # the paths plugin.yaml's ui part names (SDK spec 7.1)
        shutil.copytree(os.path.join(ui_dir, 'dist'), os.path.join(stage, 'ui', 'remote'))
        for name in ('routes.json', 'menus.json', 'slots.json'):
            if os.path.exists(os.path.join(ui_dir, name)):
                shutil.copy(os.path.join(ui_dir, name), os.path.join(stage, 'ui'))
        shutil.copytree(os.path.join(ui_dir, 'locale'), os.path.join(stage, 'ui', 'locale'))
    return stage


def package_files(stage):
    files = [DESCRIPTOR]
    for root in PACKAGE_ROOTS:
        for dirpath, _, names in os.walk(os.path.join(stage, root)):
            for n in names:
                files.append(os.path.relpath(os.path.join(dirpath, n), stage).replace(os.sep, '/'))
    return sorted(files)


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def pack(stage, out):
    with open(os.path.join(stage, DESCRIPTOR)) as f:
        desc = yaml.safe_load(f)
    files = package_files(stage)
    # the same rule as zstack-ctl uses to verify: every file except the manifest and its signature, sorted
    manifest = ''.join('%s  %s\n' % (sha256_of(os.path.join(stage, n)), n) for n in files).encode('utf-8')
    path = os.path.join(out, '%s-%s.zpkg' % (desc['id'], desc['version']))
    with tarfile.open(path, 'w:gz') as tar:
        for n in files:
            tar.add(os.path.join(stage, n), arcname=n)
        _add_bytes(tar, MANIFEST, manifest)
    return path


def _add_bytes(tar, name, data):
    info = tarfile.TarInfo(name)
    info.size = len(data)
    info.mode = 0o644
    tar.addfile(info, io.BytesIO(data))


def sign(package, key):
    tmp = tempfile.mkdtemp()
    try:
        with tarfile.open(package, 'r:gz') as tar:
            entries = [(m, tar.extractfile(m).read()) for m in tar.getmembers() if m.isfile() and m.name != SIGNATURE]
        manifest = os.path.join(tmp, 'manifest')
        with open(manifest, 'wb') as f:
            f.write(dict((m.name, d) for m, d in entries)[MANIFEST])
        signature = os.path.join(tmp, 'signature')
        subprocess.check_call(['openssl', 'dgst', '-sha256', '-sign', key, '-out', signature, manifest])
        with open(signature, 'rb') as f:
            sig = f.read()
        with tarfile.open(package, 'w:gz') as tar:
            for m, d in entries:
                _add_bytes(tar, m.name, d)
            _add_bytes(tar, SIGNATURE, sig)
    finally:
        shutil.rmtree(tmp)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest='command')
    b = sub.add_parser('build')
    b.add_argument('--plugin-dir', required=True)
    b.add_argument('--ui-dir')
    b.add_argument('--out', required=True)
    b.add_argument('--platform-lib', help='WEB-INF/lib of the platform the plugin is built for; no check without it')
    b.add_argument('--key', help='private key to sign the package with; unsigned without it')
    b.add_argument('--mvn-args', default='', help='more arguments of mvn, e.g. "-o -Dmaven.repo.local=DIR"')
    c = sub.add_parser('check')
    c.add_argument('--plugin-dir', required=True)
    c.add_argument('--ui-dir')
    c.add_argument('--platform-lib', required=True, help='WEB-INF/lib of the platform the plugin is built for')
    c.add_argument('--jdeps-output', help='use this jdeps -verbose:class output instead of running jdeps')
    c.add_argument('--hot-list', default=HOTLOAD_LIST, help='platform classes hot loading is verified with')
    p = sub.add_parser('pack')
    p.add_argument('--plugin-dir', required=True)
    p.add_argument('--ui-dir')
    p.add_argument('--out', required=True)
    s = sub.add_parser('sign')
    s.add_argument('--package', required=True)
    s.add_argument('--key', required=True)
    args = parser.parse_args()

    if args.command == 'sign':
        sign(args.package, args.key)
        return
    if args.command not in ('build', 'check', 'pack'):
        parser.print_help()
        return
    if args.command == 'build':
        subprocess.check_call(['mvn', '-B', '-q'] + shlex.split(args.mvn_args) + ['clean', 'package'], cwd=args.plugin_dir)
        if args.ui_dir:
            subprocess.check_call(['pnpm', 'run', 'build'], cwd=args.ui_dir)
    tmp = tempfile.mkdtemp()
    try:
        stage = staging(args.plugin_dir, tmp, args.ui_dir)
        if args.command == 'check' or (args.command == 'build' and args.platform_lib):
            jdeps = getattr(args, 'jdeps_output', None)
            problems, activation, reasons = check(stage, {'': os.path.dirname(os.path.dirname(args.platform_lib))},
                                                  getattr(args, 'hot_list', None) or HOTLOAD_LIST,
                                                  {'': jdeps} if jdeps else None)
            print('activation: %s' % activation)
            for reason in reasons:
                print('  %s' % reason)
            for problem in problems:
                print(problem)
            if problems or args.command == 'check':
                sys.exit(1 if problems else 0)
            stamp_activation(stage, activation)
        package = pack(stage, args.out)
        if args.command == 'build' and args.key:
            sign(package, args.key)
        print(package)
    finally:
        shutil.rmtree(tmp)


if __name__ == '__main__':
    main()
