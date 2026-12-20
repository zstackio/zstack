#!/usr/bin/env python3
"""Module packages: the platform's files each module owns, and packages built from them.

A module package replaces the files of one module of the platform with those of a newer build of the same branch:
the module's jars and configuration in the war, its files in the war's kvmagent package, its UI apps, its BFF files
and its own database migrations. build/modules/modules.yaml says which sources each module owns; the ownership
table generated from it ships in the war (WEB-INF/classes/modules/ownership.json).

  module_tool.py ownership --modules <modules.yaml> --workspace <dir> --war <unpacked war>
  module_tool.py pack --modules <modules.yaml> --workspace <dir> --platform <unpacked war of the base build>
                      --war <unpacked war of the new build> --ui <UI package of the new build>
                      --module <name> [--module <name> ...] --seq <n> --out <dir> [--key <private key>]
  module_tool.py register --registry <delivered.yaml> --package <zpkg> --customer <name>
  module_tool.py release-check --registry <delivered.yaml> --workspace <dir> --refs zstack=HEAD,premium=HEAD,...
                               --out <unpacked war>/WEB-INF/classes/modules/included.json
"""
import argparse
import datetime
import fnmatch
import glob
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile

import yaml

import zpkg_tool

RELEASE_ONLY = 'release-only'
UI_SHARED = 'ui-shared'

UI_APPS = 'zstack-ui-next/packages/products/cloud/apps/'
BFF_SRC = 'zstack-ui-next/packages/products/cloud/bff/src/'
KVMAGENT = 'zstack-utility/kvmagent/'
DB_MODULES = 'zstack/conf/db/modules/'
# the uninstall checks and cleanup of a module, beside its migrations
UNINSTALL = 'uninstall.yaml'
CONF_ROOTS = ('zstack/conf/', 'zstack/premium/conf/')
OWNERSHIP = 'WEB-INF/classes/modules/ownership.json'
KVMAGENT_PACKAGE = 'WEB-INF/classes/ansible/kvm/kvmagent-*.tar.gz'
# the four repositories of a platform build and where they are in the workspace
REPO_DIRS = {'zstack': 'zstack', 'premium': 'zstack/premium', 'zstack-utility': 'zstack-utility',
             'zstack-ui-next': 'zstack-ui-next'}


class ModuleError(Exception):
    pass


def load_modules(path):
    with open(path) as f:
        return yaml.safe_load(f)


def _maven_jar(workspace, module_dir):
    """<artifactId>-<version>.jar of the Maven module, the version inherited from the parent when the pom has none."""
    root = ET.parse(os.path.join(workspace, module_dir, 'pom.xml')).getroot()

    def child(node, name):
        for c in list(node) if node is not None else []:
            if c.tag.split('}')[-1] == name:
                return c
        return None

    artifact = child(root, 'artifactId')
    version = child(root, 'version')
    if version is None:
        version = child(child(root, 'parent'), 'version')
    if artifact is None or version is None:
        raise ModuleError('cannot read the artifact of %s/pom.xml' % module_dir)
    return '%s-%s.jar' % (artifact.text.strip(), version.text.strip())


def _conf_target(path):
    for root in CONF_ROOTS:
        if path.startswith(root):
            return 'WEB-INF/classes/' + path[len(root):]
    raise ModuleError('%s is not under %s' % (path, ' or '.join(CONF_ROOTS)))


def _bff_target(entry):
    # a BFF source file is served as its compiled .js; a folder holds the compiled files of its sources
    if entry.endswith('/'):
        return 'zstack-ui-server/' + entry
    return 'zstack-ui-server/' + re.sub(r'\.ts$', '.js', entry)


def _overlap(a, b):
    return a == b or (a.endswith('/') and b.startswith(a)) or (b.endswith('/') and a.startswith(b))


def ownership(modules, workspace, war_dir, platform_build):
    """The platform files each module owns: mn (relative to the war), agent (relative to the top folder of the war's
    kvmagent package), ui and bff (relative to the UI installation); a path ending with / is a folder."""
    owned = {}
    for name, m in sorted(modules['modules'].items()):
        mn = []
        for d in m.get('maven') or []:
            jar = 'WEB-INF/lib/' + _maven_jar(workspace, d)
            if not os.path.exists(os.path.join(war_dir, jar)):
                raise ModuleError('module %s: %s of %s is not in the war' % (name, jar, d))
            mn.append(jar)
        for c in m.get('conf') or []:
            target = _conf_target(c)
            if not os.path.exists(os.path.join(war_dir, target)):
                raise ModuleError('module %s: %s is not in the war' % (name, target))
            mn.append(target)
        mn.append('WEB-INF/classes/db/modules/%s/' % name)
        owned[name] = {
            'mn': mn,
            'agent': [a[len(KVMAGENT):] for a in m.get('agent') or []],
            'ui': ['zstack-ui/%s/' % app for app in m.get('ui') or []],
            'bff': [_bff_target(b) for b in m.get('bff') or []],
        }
    seen = []
    for name, parts in sorted(owned.items()):
        for part, paths in sorted(parts.items()):
            for p in paths:
                for other, other_part, q in seen:
                    if other_part == part and _overlap(p, q):
                        raise ModuleError('%s of module %s and %s of module %s are the same files' % (p, name, q, other))
                seen.append((name, part, p))
    return {'platformBuild': platform_build, 'modules': owned}


def _runtime_shared_dirs(modules, workspace):
    """The folders of the workspace packages the UI shares at runtime (globalShared of the mf-hub config), and the
    folder of mf-hub itself: they change only with a platform release."""
    config = modules.get('uiRuntimeShared')
    if not config:
        return []
    with open(os.path.join(workspace, config)) as f:
        text = f.read()
    start = text.index('globalShared')
    block = text[start:text.index('\n  },', start)]
    names = set(re.findall(r'^\s{4}"?([@\w./-]+)"?\s*:\s*\{', block, re.M))
    dirs = [os.path.dirname(os.path.dirname(config)) + '/']
    shared = modules.get('uiShared')
    for d in sorted(os.listdir(os.path.join(workspace, shared))) if shared else []:
        pkg = os.path.join(workspace, shared, d, 'package.json')
        if os.path.exists(pkg):
            with open(pkg) as f:
                if json.load(f).get('name') in names:
                    dirs.append(shared + d + '/')
    return dirs


def _matches(path, pattern):
    if pattern.endswith('/'):
        return path.startswith(pattern)
    # fnmatch's * also matches /, so **/*X matches X in any folder
    return fnmatch.fnmatch(path, pattern)


def owner_of(modules, workspace, path):
    """Who owns a source path of the workspace: a module's name; RELEASE_ONLY for what changes only with a platform
    release and is left out of module packages (SDK, API docs, generated UI types); UI_SHARED for a UI package
    compiled into the apps that use it; None for the core."""
    if any(_matches(path, p) for p in modules.get('releaseOnly') or []):
        return RELEASE_ONLY
    for name, m in sorted(modules['modules'].items()):
        if any(path.startswith(d + '/') for d in m.get('maven') or []) \
                or path in (m.get('conf') or []) or path in (m.get('agent') or []) \
                or path.startswith(DB_MODULES + name + '/') \
                or any(path.startswith(UI_APPS + app + '/') for app in m.get('ui') or []) \
                or any(path == BFF_SRC + b or (b.endswith('/') and path.startswith(BFF_SRC + b)) for b in m.get('bff') or []):
            return name
    if any(path.startswith(d) for d in _runtime_shared_dirs(modules, workspace)):
        return None
    if modules.get('uiShared') and path.startswith(modules['uiShared']):
        return UI_SHARED
    return None


def _git(repo, *args):
    return subprocess.check_output(['git'] + list(args), cwd=repo).decode('utf-8')


def read_platform_commits(war_dir):
    """{repo: commit} of the build of an unpacked war."""
    path = os.path.join(war_dir, zpkg_tool.PLATFORM_COMMITS)
    if not os.path.exists(path):
        raise ModuleError('%s has no %s: module packages need a platform build named by the commits of all four '
                          'repos' % (war_dir, zpkg_tool.PLATFORM_COMMITS))
    with open(path) as f:
        return dict(l.split() for l in f.read().splitlines() if l.strip())


def changes(workspace, base):
    """The workspace paths the commits after the base commits change, in every repo."""
    paths = []
    for repo, d in sorted(REPO_DIRS.items()):
        out = _git(os.path.join(workspace, d), 'diff', '--name-only', base[repo], 'HEAD')
        paths += ['%s/%s' % (d, n) for n in out.splitlines() if n]
    return paths


def change_ids(repo_dir, base, head):
    """The Change-Id of each commit after base, oldest first; a commit without one (zstack-ui-next has none) is
    named by its patch id, which stays the same when the commit is cherry-picked."""
    ids = []
    for commit in _git(repo_dir, 'rev-list', '--reverse', '%s..%s' % (base, head)).split():
        found = re.findall(r'^Change-Id: (I[0-9a-f]{40})\s*$', _git(repo_dir, 'log', '-1', '--format=%B', commit), re.M)
        if found:
            ids.append(found[-1])
            continue
        show = subprocess.Popen(['git', 'show', commit], cwd=repo_dir, stdout=subprocess.PIPE)
        patch = subprocess.check_output(['git', 'patch-id', '--stable'], cwd=repo_dir, stdin=show.stdout)
        show.stdout.close()
        show.wait()
        ids.append('patch:' + patch.decode('utf-8').split()[0])
    return ids


def non_idempotent_statements(sql):
    """Statements that fail when run again: a module's migration runs when its package is installed and again when
    the next platform release brings the same statements in its upgrade script. Tables are created with IF NOT
    EXISTS, columns and indexes added with CALL ADD_COLUMN / CALL CREATE_INDEX (conf/db/upgrade/beforeMigrate.sql)."""
    bad = []
    for text, plain in zpkg_tool.sql_statements(sql):
        if re.match(r'CREATE\s+TABLE\s+(?!IF\s+NOT\s+EXISTS\b)', plain) or re.match(r'ALTER\s+TABLE\b', plain) \
                or re.match(r'CREATE\s+(UNIQUE\s+)?INDEX\b', plain):
            bad.append(text)
    return bad


def _affected_apps(workspace, path):
    """The UI apps depending on the compiled-in shared package a path is in."""
    m = re.match(r'(.*/shared/[^/]+)/', path)
    pkg = os.path.join(workspace, m.group(1), 'package.json') if m else None
    if not pkg or not os.path.exists(pkg):
        return []
    with open(pkg) as f:
        name = json.load(f).get('name')
    apps = []
    for app_pkg in sorted(glob.glob(os.path.join(workspace, UI_APPS, '*', 'package.json'))):
        with open(app_pkg) as f:
            meta = json.load(f)
        deps = dict(meta.get('dependencies') or {}, **(meta.get('devDependencies') or {}))
        if name in deps:
            apps.append(os.path.basename(os.path.dirname(app_pkg)))
    return apps


def _copy(src, dst):
    if not os.path.isdir(os.path.dirname(dst)):
        os.makedirs(os.path.dirname(dst))
    shutil.copy2(src, dst)


def _copy_tree(src, dst):
    for dirpath, _, names in os.walk(src):
        for n in names:
            _copy(os.path.join(dirpath, n), os.path.join(dst, os.path.relpath(os.path.join(dirpath, n), src)))


def _stage_module(stage, owned, war_dir, ui_dir):
    """Every platform file the module owns, from the new build: mn/<war path>, agent/<path in the kvmagent package>,
    ui/<path in the UI installation>, and db/ the module's migrations."""
    for p in owned['mn']:
        src = os.path.join(war_dir, p)
        if p.endswith('/'):
            if os.path.isdir(src):
                _copy_tree(src, os.path.join(stage, 'mn', p))
        else:
            _copy(src, os.path.join(stage, 'mn', p))
        if p.startswith('WEB-INF/classes/db/modules/') and os.path.isdir(src):
            for sql in sorted(glob.glob(os.path.join(src, '*.sql'))):
                _copy(sql, os.path.join(stage, 'db', os.path.basename(sql)))
    if owned['agent']:
        archives = glob.glob(os.path.join(war_dir, KVMAGENT_PACKAGE))
        if len(archives) != 1:
            raise ModuleError('the war has %d kvmagent packages, not one' % len(archives))
        with tarfile.open(archives[0], 'r:gz') as tar:
            members = dict((m.name.split('/', 1)[1], m) for m in tar.getmembers() if m.isfile() and '/' in m.name)
            for a in owned['agent']:
                if a not in members:
                    raise ModuleError('%s is not in %s' % (a, os.path.basename(archives[0])))
                dst = os.path.join(stage, 'agent', a)
                if not os.path.isdir(os.path.dirname(dst)):
                    os.makedirs(os.path.dirname(dst))
                with open(dst, 'wb') as f:
                    f.write(tar.extractfile(members[a]).read())
    for p in owned['ui'] + owned['bff']:
        src = os.path.join(ui_dir, p)
        if p.endswith('/'):
            if not os.path.isdir(src):
                raise ModuleError('%s is not in the UI package' % p)
            _copy_tree(src, os.path.join(stage, 'ui', p))
        else:
            if not os.path.exists(src):
                raise ModuleError('%s is not in the UI package' % p)
            for f in (src, src + '.map'):
                if os.path.exists(f):
                    _copy(f, os.path.join(stage, 'ui', os.path.relpath(f, ui_dir)))


def _extract_ui(ui_package, ui_dir, owned):
    """The regular files of the UI package under the paths the packed modules own; the package also holds links,
    e.g. node_modules of the BFF pointing out of it, which no module owns."""
    def wanted(name):
        return any(name == p or name == p + '.map' or (p.endswith('/') and name.startswith(p)) for p in owned)

    with tarfile.open(ui_package, 'r:gz') as tar:
        for m in tar.getmembers():
            name = m.name[2:] if m.name.startswith('./') else m.name
            if not m.isfile() or not wanted(name):
                continue
            if name.startswith('/') or '..' in name.split('/'):
                raise ModuleError('the UI package contains unsafe path %s' % m.name)
            dst = os.path.join(ui_dir, name)
            if not os.path.isdir(os.path.dirname(dst)):
                os.makedirs(os.path.dirname(dst))
            with open(dst, 'wb') as f:
                shutil.copyfileobj(tar.extractfile(m), f)


def _jars(stage):
    return sorted(glob.glob(os.path.join(stage, 'mn', 'WEB-INF', 'lib', '*.jar')))


def _classes(jars):
    names = set()
    for jar in jars:
        try:
            with zipfile.ZipFile(jar) as z:
                names.update(n[:-len('.class')].replace('/', '.') for n in z.namelist() if n.endswith('.class'))
        except zipfile.BadZipfile:
            continue
    return names


def _owner(problem):
    """The class a missing-class or missing-member problem of zpkg_tool is about."""
    ref = problem.split(': ', 1)[1]
    return ref if problem.startswith('missing-class') else ref.split('(')[0].rsplit('.', 1)[0]


def _missing(jars, platform_lib, tmp):
    """What the jars refer to outside themselves that the platform's jars lack (zpkg_tool's member level check).
    References inside the jars are not checked: AspectJ leaves inner classes of the javac pass in a woven jar,
    referring to accessors the woven outer class no longer has, and they are never loaded."""
    check = tempfile.mkdtemp(dir=tmp)
    os.makedirs(os.path.join(check, 'lib'))
    for i, j in enumerate(jars):
        os.symlink(j, os.path.join(check, 'lib', '%d-%s' % (i, os.path.basename(j))))
    own = _classes(jars)
    problems = set(p for p in zpkg_tool.missing_members(check, platform_lib) if _owner(p) not in own)
    # a class named only in a signature (a method parameter, a Groovy closure's doCall) has no class constant
    platform = _classes(glob.glob(os.path.join(platform_lib, '*.jar')))
    problems.update('missing-class: %s' % c for c in _signature_classes(jars) if c not in own and c not in platform)
    return problems


def _signature_classes(jars):
    names = set()
    for jar in jars:
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        names.update(m.decode('utf-8').replace('/', '.') for m in
                                     re.findall(rb'L(org/zstack/[\w/$]+);', z.read(n)))
        except zipfile.BadZipfile:
            continue
    return names


def _property_names(jars, cls):
    """What Groovy reads as properties of class cls in the first of jars having it: its fields, and n of its
    get<N>/is<N> methods; empty when no jar has it."""
    path = cls.replace('.', '/') + '.class'
    for jar in jars:
        try:
            with zipfile.ZipFile(jar) as z:
                if path not in z.namelist():
                    continue
                members = zpkg_tool.class_members(z.read(path))[2]
        except zipfile.BadZipfile:
            continue
        names = set()
        for name, descriptor in members:
            getter = re.match(r'(get|is)([A-Z]\w*)$', name) if descriptor.startswith('()') else None
            if not descriptor.startswith('('):
                names.add(name)
            elif getter:
                names.add(getter.group(2)[0].lower() + getter.group(2)[1:])
        return names
    return set()


def _groovy_reads(jars):
    """(zstack classes referred to, names read at run time) of each Groovy class of the jars with call sites."""
    found = []
    for jar in jars:
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        data = z.read(n)
                        names = zpkg_tool.groovy_member_names(data)
                        if names:
                            refs = set(c for c in zpkg_tool._class_names(data) if c.startswith('org.zstack.'))
                            refs.update(m.decode('utf-8').replace('/', '.')
                                        for m in re.findall(rb'L(org/zstack/[\w/$]+);', data))
                            found.append((refs, names))
        except zipfile.BadZipfile:
            continue
    return found


def _requires(stages, platform_lib, tmp, declared=None):
    """{module: [modules whose new jars it needs]}: a module referring to classes or members the base platform lacks
    needs the module packed with it whose jars have those classes; the modules of one build were compiled together.
    A Groovy class reading by name a property that a class of another module has only in its new jar needs that
    module too."""
    classes = dict((name, _classes(_jars(stage))) for name, stage in stages.items())
    platform_jars = sorted(glob.glob(os.path.join(platform_lib, '*.jar')))
    requires = {}
    for name, stage in sorted(stages.items()):
        needed, rest = set(), []
        for refs, names in _groovy_reads(_jars(stage)):
            for other in sorted(stages):
                for c in refs & classes[other] if other != name else ():
                    if (_property_names(_jars(stages[other]), c) - _property_names(platform_jars, c)) & names:
                        needed.add(other)
        for problem in sorted(_missing(_jars(stage), platform_lib, tmp)):
            owners = [o for o in sorted(stages) if o != name and _owner(problem) in classes[o]]
            if owners:
                needed.update(owners)
            else:
                rest.append(problem)
        if rest:
            raise ModuleError('module %s refers to what neither the platform nor the packed modules have: %s'
                              % (name, ', '.join(rest)))
        requires[name] = sorted(needed)
    # what no scan sees, a Groovy def or a property of a super class, the author declares: {module: [modules]}
    for name, needed in sorted((declared or {}).items()):
        unpacked = [m for m in [name] + list(needed) if m not in stages]
        if unpacked:
            raise ModuleError('declared requirement %s:%s: pack %s too' % (name, ','.join(needed), ', '.join(unpacked)))
        requires[name] = sorted(set(requires[name]) | set(needed))
    for name, needed in requires.items():
        for other in needed:
            if name in requires.get(other, []):
                raise ModuleError('modules %s and %s refer to each other\'s new code; release them with the platform'
                                  % (name, other))
    return requires


def _single_statement(sql, verb):
    # zstack-ctl's rule (feature_plugin.single_statement): the mysql client gets it in a double-quoted shell argument
    text = re.sub(r'--[^\n]*|/\*.*?\*/', ' ', str(sql or ''), flags=re.S).strip()
    return re.match(r'%s\b' % verb, text, re.I) is not None and not re.search(r'[;"`$\\]', text)


def _lifecycle(stage, name):
    """The lifecycle of the module's descriptor, from conf/db/modules/<module>/uninstall.yaml: inUseQueries, each
    one SELECT and a message whose {rows} lists rows found, and cleanup, DELETE statements; None without the file."""
    path = os.path.join(stage, 'mn', 'WEB-INF', 'classes', 'db', 'modules', name, UNINSTALL)
    if not os.path.exists(path):
        return None
    with open(path) as f:
        spec = yaml.safe_load(f) or {}
    if not isinstance(spec, dict) or set(spec) - set(['inUseQueries', 'cleanup']):
        raise ModuleError('%s of module %s may hold inUseQueries and cleanup only' % (UNINSTALL, name))
    problems = ['%s is not one SELECT with a message' % q for q in spec.get('inUseQueries') or []
                if not isinstance(q, dict) or not q.get('message') or not _single_statement(q.get('sql'), 'SELECT')]
    problems += ['%s is not one DELETE' % sql for sql in spec.get('cleanup') or [] if not _single_statement(sql, 'DELETE')]
    if problems:
        raise ModuleError('%s of module %s, without ; " ` $ \\: %s' % (UNINSTALL, name, '; '.join(problems)))
    return spec


def _pack_stage(stage, out, key=None):
    """A .zpkg of the stage with the manifest zstack-ctl verifies (zpkg_tool.pack's rule), signed with key."""
    files = []
    for dirpath, _, names in os.walk(stage):
        for n in names:
            files.append(os.path.relpath(os.path.join(dirpath, n), stage).replace(os.sep, '/'))
    files.sort()
    with open(os.path.join(stage, zpkg_tool.DESCRIPTOR)) as f:
        desc = yaml.safe_load(f)
    manifest = ''.join('%s  %s\n' % (zpkg_tool.sha256_of(os.path.join(stage, n)), n) for n in files).encode('utf-8')
    path = os.path.join(out, '%s-%s.zpkg' % (desc['id'], desc['version']))
    with tarfile.open(path, 'w:gz') as tar:
        for n in files:
            tar.add(os.path.join(stage, n), arcname=n)
        zpkg_tool._add_bytes(tar, zpkg_tool.MANIFEST, manifest)
    if key:
        zpkg_tool.sign(path, key)
    return path


def pack_modules(modules, workspace, platform_war, new_war, ui_package, names, seq, out, key=None, declared=None):
    """One package per module of names, holding every platform file the module owns in the new build, bound to the
    base platform build. Returns (package paths, report lines)."""
    base = read_platform_commits(platform_war)
    heads = dict((r, _git(os.path.join(workspace, d), 'rev-parse', 'HEAD').strip()) for r, d in REPO_DIRS.items())
    if read_platform_commits(new_war) != heads:
        raise ModuleError('the new war is not built from the heads of the workspace')
    unknown = [n for n in names if n not in modules['modules']]
    if unknown:
        raise ModuleError('no module %s in the module definitions' % ', '.join(unknown))
    for name in names:
        for s in modules['modules'][name].get('uiSlots') or []:
            if not isinstance(s, dict) or s.get('slot') not in zpkg_tool.SLOT_KINDS or not s.get('resource'):
                raise ModuleError('uiSlots of module %s take {slot, resource} with a slot of %s: %s'
                                  % (name, ', '.join(zpkg_tool.SLOT_KINDS), s))
    platform_build = zpkg_tool.platform_build_id(platform_war)
    report, refused = [], []
    for path in changes(workspace, base):
        owner = owner_of(modules, workspace, path)
        if owner in names:
            continue
        if owner == RELEASE_ONLY:
            report.append('takes effect with the next platform release, not packed: %s' % path)
        elif owner == UI_SHARED:
            owned_apps = set(a for n in names for a in modules['modules'][n].get('ui') or [])
            others = [a for a in _affected_apps(workspace, path) if a not in owned_apps]
            if others:
                report.append('%s is compiled into apps not packed here, they see it with their module\'s next '
                              'package or the platform release: %s' % (path, ', '.join(others)))
        elif owner:
            refused.append('%s belongs to module %s, pack it too' % (path, owner))
        else:
            refused.append('%s is in the core, it changes only with a platform release' % path)
    if refused:
        raise ModuleError('cannot pack %s: %s' % (', '.join(names), '; '.join(refused)))

    owned = ownership(modules, workspace, new_war, zpkg_tool.platform_build_id(new_war))['modules']
    source = {}
    for repo, d in sorted(REPO_DIRS.items()):
        source[repo] = {'base': base[repo], 'head': heads[repo],
                        'changes': change_ids(os.path.join(workspace, d), base[repo], heads[repo])}
    version = '%s.%d' % (platform_build.split('@')[0], seq)
    tmp = tempfile.mkdtemp()
    try:
        ui_dir = os.path.join(tmp, 'ui')
        os.makedirs(ui_dir)
        _extract_ui(ui_package, ui_dir, [p for n in names for part in ('ui', 'bff') for p in owned[n][part]])
        stages, lifecycles = {}, {}
        for name in names:
            stage = os.path.join(tmp, 'stage', name)
            _stage_module(stage, owned[name], new_war, ui_dir)
            problems = zpkg_tool.restart_migration_problems(stage)
            for sql in sorted(glob.glob(os.path.join(stage, 'db', '*.sql'))):
                with open(sql) as f:
                    problems += ['not repeatable: %s: %s' % (os.path.basename(sql), t) for t in
                                 non_idempotent_statements(f.read())]
            if problems:
                raise ModuleError('migrations of module %s: %s' % (name, '; '.join(problems)))
            stages[name] = stage
            lifecycles[name] = _lifecycle(stage, name)
        requires = _requires(stages, os.path.join(platform_war, 'WEB-INF', 'lib'), tmp, declared)
        paths = []
        for name in names:
            desc = {'id': '%s-module' % name, 'type': 'module', 'module': name,
                    'name': modules['modules'][name].get('name') or name, 'version': version, 'activation': 'R',
                    'platform': {'builds': [platform_build]}, 'owns': owned[name], 'source': source}
            if requires[name]:
                desc['requires'] = {'modules': [{'module': r, 'version': '>=%s' % version} for r in requires[name]]}
            # the page slots plugins may put pages into once this package is installed
            if modules['modules'][name].get('uiSlots'):
                desc['provides'] = {'uiSlots': modules['modules'][name]['uiSlots']}
            if lifecycles[name]:
                desc['lifecycle'] = lifecycles[name]
            with open(os.path.join(stages[name], zpkg_tool.DESCRIPTOR), 'w') as f:
                yaml.safe_dump(desc, f, allow_unicode=True, default_flow_style=False)
            paths.append(_pack_stage(stages[name], out, key))
            report.append('%s: %d files' % (os.path.basename(paths[-1]), sum(len(fs) for _, _, fs in os.walk(stages[name]))))
        return paths, report
    finally:
        shutil.rmtree(tmp)


def _read_registry(registry):
    if not os.path.exists(registry):
        return {'packages': []}
    with open(registry) as f:
        return yaml.safe_load(f) or {'packages': []}


def register(registry, package, customer):
    """Records a module package delivered to a customer; False when the same package is already recorded."""
    with tarfile.open(package, 'r:gz') as tar:
        desc = yaml.safe_load(tar.extractfile(zpkg_tool.DESCRIPTOR).read())
    sha = zpkg_tool.sha256_of(package)
    data = _read_registry(registry)
    if any(p['sha256'] == sha for p in data['packages']):
        return False
    data['packages'].append({'module': desc['module'], 'version': str(desc['version']), 'sha256': sha,
                             'platformBuild': desc['platform']['builds'][0], 'source': desc['source'],
                             'customer': customer, 'date': datetime.date.today().isoformat()})
    tmp = registry + '.tmp'
    with open(tmp, 'w') as f:
        yaml.safe_dump(data, f, allow_unicode=True, default_flow_style=False)
    os.rename(tmp, registry)
    return True


def _patch_ids(repo_dir, start, ref):
    """The patch ids of the commits after start up to ref."""
    log = subprocess.Popen(['git', 'log', '-p', '--no-merges', '%s..%s' % (start, ref)], cwd=repo_dir,
                           stdout=subprocess.PIPE)
    out = subprocess.check_output(['git', 'patch-id', '--stable'], cwd=repo_dir, stdin=log.stdout)
    log.stdout.close()
    log.wait()
    return set(l.split()[0] for l in out.decode('utf-8').splitlines() if l)


def _normalized(sql):
    return [re.sub(r'\s+', ' ', re.sub(r'\s*([(),;])\s*', r'\1', text)).strip()
            for text, _ in zpkg_tool.sql_statements(sql)]


def release_check(registry, workspace, refs):
    """Whether a release keeps what was delivered: every change of every registered package is in the release refs
    (a Change-Id in a commit message, or the same patch id after the package's base), and the statements of every
    module migration are in the platform's upgrade scripts. Returns (included packages, what is missing)."""
    change_ids_in, patches = {}, {}
    included, missing = [], []
    for p in _read_registry(registry)['packages']:
        lacks = []
        for repo, src in sorted(p['source'].items()):
            repo_dir = os.path.join(workspace, REPO_DIRS[repo])
            for change in src.get('changes') or []:
                if change.startswith('patch:'):
                    start = _git(repo_dir, 'merge-base', src['base'], refs[repo]).strip()
                    key = (repo, start)
                    if key not in patches:
                        patches[key] = _patch_ids(repo_dir, start, refs[repo])
                    found = change[len('patch:'):] in patches[key]
                else:
                    if repo not in change_ids_in:
                        change_ids_in[repo] = set(re.findall(r'^Change-Id: (I[0-9a-f]{40})\s*$',
                                                             _git(repo_dir, 'log', '--format=%B', refs[repo]), re.M))
                    found = change in change_ids_in[repo]
                if not found:
                    lacks.append('%s %s' % (repo, change))
        if lacks:
            missing.append('%s %s (%s, delivered %s) lacks %s' % (p['module'], p['version'], p['customer'], p['date'],
                                                                  ', '.join(lacks)))
        else:
            included.append({'module': p['module'], 'version': p['version'], 'sha256': p['sha256']})

    zstack = os.path.join(workspace, REPO_DIRS['zstack'])
    catalog = 'conf/adoptableModules.yaml'
    files = _git(zstack, 'ls-tree', '-r', '--name-only', refs['zstack'], '--', 'conf/db/', catalog).splitlines()
    modules = yaml.safe_load(_git(zstack, 'show', '%s:%s' % (refs['zstack'], catalog))) if catalog in files else {}
    for module in modules.values():
        for name in module.get('platformMigrations', {}):
            if 'conf/db/upgrade/' + name not in files:
                missing.append('missing platform migration %s for %s' % (name, module['id']))
    upgrade = set()
    for f in files:
        if not (f.startswith('conf/db/upgrade/') and f.endswith('.sql')):
            continue
        sql = _git(zstack, 'show', '%s:%s' % (refs['zstack'], f))
        if re.match(r'conf/db/upgrade/V[^/]*__schema\.sql$', f):
            upgrade.update(_normalized(sql))
        for module in modules.values():
            # Keep the original Flyway scripts byte-for-byte. Include quoted table names in procedure calls.
            digest = module.get('platformMigrations', {}).get(os.path.basename(f))
            if digest and f == 'conf/db/upgrade/' + os.path.basename(f):
                if hashlib.sha256(sql.encode('utf-8')).hexdigest() != digest:
                    missing.append('changed platform migration %s for %s' % (f, module['id']))
                continue
            for table in module.get('tables', {}):
                if re.search(r'\b%s\b' % re.escape(table), sql, re.I):
                    missing.append('%s refers to table %s adopted by %s' % (f, table, module['id']))
    for f in files:
        if re.match(r'conf/db/modules/[^/]+/[^/]+\.sql$', f):
            lost = [s for s in _normalized(_git(zstack, 'show', '%s:%s' % (refs['zstack'], f))) if s not in upgrade]
            if lost:
                missing.append('module migration %s is not in the upgrade scripts: %s' % (f, lost[0]))
    return included, missing


def main(argv=None):
    parser = argparse.ArgumentParser(description='module packages of the platform')
    sub = parser.add_subparsers(dest='command')
    own = sub.add_parser('ownership', help='write the ownership table of the modules into an unpacked war')
    own.add_argument('--modules', required=True)
    own.add_argument('--workspace', required=True)
    own.add_argument('--war', required=True)
    pk = sub.add_parser('pack', help='build module packages from a new build, bound to the base build')
    for a in ('--modules', '--workspace', '--platform', '--war', '--ui', '--out'):
        pk.add_argument(a, required=True)
    pk.add_argument('--module', action='append', required=True)
    pk.add_argument('--seq', type=int, required=True)
    pk.add_argument('--key')
    pk.add_argument('--require', action='append', default=[],
                    help='<module>:<module>[,<module>] a requirement no scan finds, both packed in this run')
    rg = sub.add_parser('register', help='record a module package delivered to a customer')
    for a in ('--registry', '--package', '--customer'):
        rg.add_argument(a, required=True)
    rc = sub.add_parser('release-check', help='check that a release keeps every delivered module package')
    for a in ('--registry', '--workspace', '--refs', '--out'):
        rc.add_argument(a, required=True)
    args = parser.parse_args(argv)
    if args.command == 'ownership':
        table = ownership(load_modules(args.modules), args.workspace, args.war, zpkg_tool.platform_build_id(args.war))
        path = os.path.join(args.war, OWNERSHIP)
        if not os.path.isdir(os.path.dirname(path)):
            os.makedirs(os.path.dirname(path))
        with open(path, 'w') as f:
            json.dump(table, f, indent=1, sort_keys=True)
        print('%s: %s' % (path, ', '.join('%s %d files' % (n, sum(len(v) for v in p.values()))
                                         for n, p in sorted(table['modules'].items()))))
    elif args.command == 'pack':
        declared = {}
        for r in args.require:
            name, _, needed = r.partition(':')
            declared.setdefault(name, []).extend(n for n in needed.split(',') if n)
        paths, report = pack_modules(load_modules(args.modules), args.workspace, args.platform, args.war, args.ui,
                                     args.module, args.seq, args.out, args.key, declared)
        with open(os.path.join(args.out, 'report.txt'), 'w') as f:
            f.write('\n'.join(report) + '\n')
        print('\n'.join(report))
    elif args.command == 'register':
        print('registered' if register(args.registry, args.package, args.customer) else 'already registered')
    elif args.command == 'release-check':
        refs = dict(r.split('=', 1) for r in args.refs.split(','))
        included, missing = release_check(args.registry, args.workspace, refs)
        for m in missing:
            print('missing: %s' % m)
        if missing:
            return 1
        if not os.path.isdir(os.path.dirname(os.path.abspath(args.out))):
            os.makedirs(os.path.dirname(os.path.abspath(args.out)))
        with open(args.out, 'w') as f:
            json.dump(included, f, indent=1)
        print('%d delivered packages are kept by this release' % len(included))
    else:
        parser.print_help()
        return 2
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except ModuleError as e:
        sys.exit('module_tool: %s' % e)
