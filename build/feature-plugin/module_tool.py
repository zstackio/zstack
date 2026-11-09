#!/usr/bin/env python3
"""Module packages: the platform's files each module owns, and packages built from them.

A module package replaces the files of one module of the platform with those of a newer build of the same branch:
the module's jars and configuration in the war, its files in the war's kvmagent package, its UI apps, its BFF files
and its own database migrations. build/modules/modules.yaml says which sources each module owns; the ownership
table generated from it ships in the war (WEB-INF/classes/modules/ownership.json).

  module_tool.py ownership --modules <modules.yaml> --workspace <dir> --war <unpacked war>
"""
import argparse
import fnmatch
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

import yaml

import zpkg_tool

RELEASE_ONLY = 'release-only'
UI_SHARED = 'ui-shared'

UI_APPS = 'zstack-ui-next/packages/products/cloud/apps/'
BFF_SRC = 'zstack-ui-next/packages/products/cloud/bff/src/'
KVMAGENT = 'zstack-utility/kvmagent/'
DB_MODULES = 'zstack/conf/db/modules/'
CONF_ROOTS = ('zstack/conf/', 'zstack/premium/conf/')
OWNERSHIP = 'WEB-INF/classes/modules/ownership.json'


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


def main(argv=None):
    parser = argparse.ArgumentParser(description='module packages of the platform')
    sub = parser.add_subparsers(dest='command')
    own = sub.add_parser('ownership', help='write the ownership table of the modules into an unpacked war')
    own.add_argument('--modules', required=True)
    own.add_argument('--workspace', required=True)
    own.add_argument('--war', required=True)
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
    else:
        parser.print_help()
        return 2
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except ModuleError as e:
        sys.exit('module_tool: %s' % e)
