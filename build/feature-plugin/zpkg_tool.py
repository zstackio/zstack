#!/usr/bin/env python3
"""Build, check, pack and sign ZStack feature plugin packages (.zpkg).

  build --plugin-dir DIR [--ui-dir UI] --out DIR --platform-war WAR... [--key PRIVATE_KEY_PEM] [--mvn-args ARGS]
  check --plugin-dir DIR [--ui-dir UI] --platform-war WAR... [--jdeps-output FILE] [--hot-list FILE]
  gen-contract-list --platform-lib DIR [--out FILE]
  pack  --plugin-dir DIR [--ui-dir UI] --out DIR
  sign  --package PKG --key PRIVATE_KEY_PEM

DIR is either a plugin project made from template/ (plugin.yaml, pom.xml, target/*.jar, src/main/zpkg/)
or an unpacked package (plugin.yaml, lib/, classes/, db/, drivers/, agent/, ui/). UI is the plugin's UI
package in zstack-ui-next (dist/ built by `pnpm run build`, routes.json, menus.json, slots.json, locale/).
WAR is the unpacked war of a platform build the plugin is for (VERSION, git-commit, WEB-INF/lib), repeated for
each build plugin.yaml lists as platform.builds. build runs `mvn clean package` in DIR and `pnpm run build` in
UI, then check, writes activation (R or H) to plugin.yaml, packs and signs (with --key).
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
# the page slots of the platform itself; a module package adds those its module declares (provides.uiSlots)
UI_SLOTS = (('detail.tab', 'Host'), ('detail.tab', 'VmInstance'), ('detail.tab', 'IAM2Project'),
            ('list.column', 'SecurityGroupRule'), ('detail.field', 'VmInstance'),
            ('form.field', 'ResizeRootVolume'), ('form.field', 'ResizeDataVolume'),
            ('form.field', 'CreateVmInstance'), ('detail.field', 'Cluster'))
SLOT_KINDS = ('detail.tab', 'list.column', 'detail.field', 'form.field')
# where a module package carries the jars it puts in place of the platform's
MODULE_LIB = 'mn/WEB-INF/lib/'
_CONSTRAINT = re.compile(r'^(>=|<=|==|>|<)?(\d+(\.\d+)*)$')
# what the kvmagent part of a plugin may import besides the standard library; its own modules are imported
# relatively (SDK spec 5.3)
AGENT_ALLOWED_MODULES = ('zstacklib.utils.jsonobject', 'zstacklib.utils.http', 'zstacklib.utils.log', 'zstacklib.utils.shell',
                         'zstacklib.utils.bash', 'zstacklib.utils.linux', 'zstacklib.utils.lock', 'zstacklib.utils.thread',
                         'kvmagent.kvmagent', 'kvmagent.sdk',
                         # what a collector registered with sdk.register_metric_collector returns
                         'prometheus_client.core')
# the agent's HTTP server functions that register or remove a path; the agent fails a load that registers or removes a
# path not under /plugin/<id>/ (kvmagent feature_plugins)
AGENT_PATH_FUNCTIONS = ('register_async_uri', 'register_sync_uri', 'register_raw_uri', 'register_raw_stream_uri',
                        'unregister_uri')
ERROR_CODE = re.compile(r'^ORG_ZSTACK_[A-Z0-9_]+_\d{5}$')
JAR_VERSION = re.compile(r'^(.*?)-\d[\w.]*\.jar$')
ENTITY = 'Ljavax/persistence/Entity;'
REST_REQUEST = 'Lorg/zstack/header/rest/RestRequest;'
INVENTORY = 'Lorg/zstack/header/search/Inventory;'
# the collections of java.util a collection valueOf of an inventory takes and gives
COLLECTION_TYPES = frozenset('Ljava/util/%s;' % t for t in (
    'Collection', 'List', 'Set', 'SortedSet', 'NavigableSet', 'Queue', 'Deque', 'ArrayList', 'LinkedList', 'Vector',
    'HashSet', 'LinkedHashSet', 'TreeSet', 'ArrayDeque'))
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
# ... except, in contract mode, what a platform registry takes from a plugin when it loads (contract 1.1):
# TagManagerImpl.featurePluginLoaded registers the system tags of its @TagDefinition classes, QueryFacadeImpl's adds
# the query metadata of its @Inventory classes, which its query APIs are answered from
LOAD_TIME_ANNOTATIONS = ('Lorg/zstack/header/tag/TagDefinition;', 'Lorg/zstack/header/search/Inventory;')
LOAD_TIME_SUPERS = ('org.zstack.header.query.APIQueryMessage',)
# the platform classes hot loading is verified with, a plugin referencing others starts with the platform (R)
HOTLOAD_LIST = os.path.join(HERE, 'hotload-v2.txt')
# every host gets the agent part, plugin.yaml and agent/ as zstack-ctl packs them, in one command
AGENT_ARCHIVE_LIMIT = 10 * 1024 * 1024
# A contract plugin's APIs are admin only: from the RBAC package it may use only what an admin-only declaration
# needs, as RBACDescription.permissionBuilder().name(..).adminOnlyAPIs(..).build() does. Everything else of the
# package grants to other accounts or can, today or with a later platform change.
RBAC_PACKAGE = 'org.zstack.header.identity.rbac.'
# requires.contract of a plugin in contract mode, matched as a whole and with ASCII digits only; zstack-ctl's
# feature_plugin checks the same form
CONTRACT_SPEC = re.compile(r'^>=([0-9]+)\.([0-9]+)$')
_RBAC_TYPE = re.compile(r'org/zstack/header/identity/rbac/[\w$/]+')
# types a plugin class may name; RBAC itself only as the outer class of PermissionBuilder (javac's InnerClasses)
RBAC_ALLOWED_TYPES = tuple(RBAC_PACKAGE + t for t in ('RBACDescription', 'RBAC', 'RBAC$PermissionBuilder',
                                                      'RBAC$Permission'))
RBAC_ALLOWED_MEMBERS = tuple([(RBAC_PACKAGE + 'RBAC$PermissionBuilder', m) for m in ('name', 'adminOnlyAPIs', 'build')] +
                             [(RBAC_PACKAGE + 'RBACDescription', m) for m in ('permissionBuilder', 'permissions',
                                                                              'contributeToRoles', 'roles',
                                                                              'globalReadableResources')] +
                             # a constructor of these grants nothing by itself; a subclass is refused as such
                             [(t, '<init>') for t in RBAC_ALLOWED_TYPES])
# the only type of the package a plugin class may extend or implement
RBAC_ALLOWED_SUPER = RBAC_PACKAGE + 'RBACDescription'
# A plugin in contract mode may reference the platform classes of contract_classes() and the services and extension
# interfaces this file lists by hand; a reference to any other platform class is refused.
CONTRACT_SERVICES = os.path.join(HERE, 'contract-services.txt')
# in the order their rules are tried
CONTRACT_CATEGORIES = ('agent command definitions', 'messages', 'constants and settings', 'data structures')
MESSAGE = 'org.zstack.header.message.Message'
ACC_PUBLIC, ACC_PRIVATE, ACC_STATIC, ACC_INTERFACE, ACC_SYNTHETIC, ACC_ANNOTATION, ACC_ENUM = \
    0x0001, 0x0002, 0x0008, 0x0200, 0x1000, 0x2000, 0x4000
# what AspectJ weaving generates for an around advice; it calls into the woven implementation
AROUND_CLOSURE = 'org/aspectj/runtime/internal/AroundClosure'
# what would make a plugin R is a problem in contract mode
CONTRACT_REASONS = {'startup-reference': 'contract-reference', 'startup-registration': 'contract-startup-registration'}
# implementation classes, and the classes nested in them, by the simple name of the top-level class
IMPLEMENTATION_SUFFIXES = ('Impl', 'Base', 'Factory', 'Flow', 'Manager', 'Host')
CONSTANT_ANNOTATIONS = ('Lorg/zstack/core/config/GlobalConfigDefinition;', 'Lorg/zstack/core/GlobalPropertyDefinition;',
                        'Lorg/zstack/header/tag/TagDefinition;')
DATA_ANNOTATIONS = (ENTITY, 'Ljavax/persistence/metamodel/StaticMetamodel;', 'Ljavax/persistence/MappedSuperclass;',
                    'Lorg/zstack/header/search/Inventory;')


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


def _constant_pool(data, refs=None, strings=None):
    """The UTF-8 and class entries of a class file's constant pool, and where the pool ends; refs, if given, gets
    the field, method and name-and-type entries: index -> (tag, first index, second index); strings, if given, the
    UTF-8 index of each string constant."""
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
            elif strings is not None and tag == 8:
                strings.append(struct.unpack('>H', data[pos + 1:pos + 3])[0])
            elif refs is not None and tag in (9, 10, 11, 12):
                refs[index] = (tag,) + struct.unpack('>HH', data[pos + 1:pos + 5])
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


def access_flags(data):
    """The access flags of a class file."""
    _, _, pos = _constant_pool(data)
    return struct.unpack('>H', data[pos:pos + 2])[0]


MEMBER_KINDS = {9: 'Fieldref', 10: 'Methodref', 11: 'InterfaceMethodref'}
OBJECT_METHODS = ('<init>', 'clone', 'equals', 'finalize', 'getClass', 'hashCode', 'notify', 'notifyAll', 'toString',
                  'wait')


def member_references(class_bytes):
    """(kind, owner, name, descriptor) of each field and method a class file refers to."""
    refs = {}
    utf8, classes, _ = _constant_pool(class_bytes, refs)
    found = []
    for tag, owner, nat in refs.values():
        if tag in MEMBER_KINDS:
            _, name, descriptor = refs[nat]
            found.append((MEMBER_KINDS[tag], utf8[classes[owner]].replace('/', '.'), utf8[name], utf8[descriptor]))
    return sorted(found)


def _members(data):
    """The UTF-8 entries of a class file's constant pool, (access flags, name, descriptor) of its fields and of its
    methods, and where its own attributes start."""
    utf8, _, pos = _constant_pool(data)

    def u2(at):
        return struct.unpack('>H', data[at:at + 2])[0]
    pos += 8 + 2 * u2(pos + 6)
    found = []
    for _ in ('fields', 'methods'):
        count, pos = u2(pos), pos + 2
        members = []
        for _ in range(count):
            members.append((u2(pos), utf8[u2(pos + 2)], utf8[u2(pos + 4)]))
            at, pos = u2(pos + 6), pos + 8
            for _ in range(at):
                pos += 6 + struct.unpack('>I', data[pos + 2:pos + 6])[0]
        found.append(members)
    return utf8, found[0], found[1], pos


def class_members(data):
    """The name of a class file, its super class and interfaces, and the (name, descriptor) of its fields and
    methods."""
    name, _, supers = class_info(data)
    _, fields, methods, _ = _members(data)
    return name, supers, set((n, d) for _, n, d in fields + methods)


def static_methods(data):
    """The names of the static methods of a class file that are not private."""
    return [n for flags, n, _ in _members(data)[2] if flags & ACC_STATIC and not flags & ACC_PRIVATE]


def groovy_member_names(class_bytes):
    """The names a Groovy class calls or reads by name at run time, which no member reference records: the string
    constants of a class with call sites ($getCallSiteArray), its call site names among them; empty for other
    classes."""
    strings = []
    utf8, _, _ = _constant_pool(class_bytes, strings=strings)
    if not any(name == '$getCallSiteArray' for name, _ in class_members(class_bytes)[2]):
        return set()
    return set(utf8[i] for i in strings)


def _class_names(data):
    utf8, classes, _ = _constant_pool(data)
    # array classes name their element type
    return [utf8[i].lstrip('[').replace('/', '.') for i in classes.values()]


def platform_class_index(platform_lib):
    """class -> the jar of platform_lib that has it, the first in sorted order for a name in more than one."""
    index = {}
    for jar in sorted(glob.glob(os.path.join(platform_lib, '*.jar'))):
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        index.setdefault(n[:-len('.class')].replace('/', '.'), jar)
        except zipfile.BadZipfile:
            continue
    return index


def missing_members(stage, platform_lib):
    """The zstack classes and the members of platform classes the plugin refers to that the platform lacks. A member
    is looked up through the super classes and interfaces, those outside the platform (the JDK) are not checked."""
    index = platform_class_index(platform_lib)
    parsed = {}

    def platform_class(name):
        if name not in parsed:
            with zipfile.ZipFile(index[name]) as z:
                parsed[name] = class_members(z.read(name.replace('.', '/') + '.class'))
        return parsed[name]

    own = {}

    def has(owner, member, seen):
        # every class ends at Object; other classes outside the platform and the plugin cannot be looked into
        if owner == 'java.lang.Object':
            return member[0] in OBJECT_METHODS
        if owner not in index and owner not in own:
            return True
        if owner in seen:
            return False
        seen.add(owner)
        _, supers, members = own[owner] if owner in own else platform_class(owner)
        return member in members or any(has(s, member, seen) for s in supers)

    used, refs = set(), set()
    for jar in plugin_jars(stage):
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        data = z.read(n)
                        info = class_members(data)
                        own[info[0]] = info
                        used.update(c[1:-1] if c.startswith('L') and c.endswith(';') else c for c in _class_names(data))
                        refs.update(member_references(data))
        except zipfile.BadZipfile:
            continue
    problems = set('missing-class: %s' % c for c in used
                   if c.startswith('org.zstack.') and c not in own and c not in index)
    # javac names the class a member is used through: a platform class, or a plugin class inheriting it
    for _, owner, name, descriptor in refs:
        if (owner in index or owner in own) and not has(owner, (name, descriptor), set()):
            problems.add('missing-member: %s.%s%s' % (owner, name, descriptor))
    return sorted(problems)


PLATFORM_COMMITS = 'platform-commits'
PLATFORM_REPOS = ('premium', 'zstack', 'zstack-ui-next', 'zstack-utility')


def platform_commits_build(version_file, commits_file):
    """<version>@<the first 12 hex of the sha1 of the commits of the four repos a platform build is made of>: the
    last word of VERSION; platform-commits has one '<repo> <commit>' line per repo, hashed sorted by repo."""
    commits = dict(l.split(None, 1) for l in commits_file.split('\n') if l.strip())
    missing = [r for r in PLATFORM_REPOS if not re.match(r'^[0-9a-f]{40}$', commits.get(r, '').strip())]
    if missing:
        raise SystemExit('%s names no commit of %s' % (PLATFORM_COMMITS, ', '.join(missing)))
    canonical = ''.join('%s %s\n' % (r, commits[r].strip()) for r in PLATFORM_REPOS)
    return '%s@%s' % (version_file.split()[-1], hashlib.sha1(canonical.encode('utf-8')).hexdigest()[:12])


def platform_build_id(war_dir):
    """The build of the war: from platform-commits, or for a war from before it, <version>@<the first 12 hex of the
    zstack commit git-commit names>."""
    with open(os.path.join(war_dir, 'VERSION')) as f:
        version = f.read()
    commits = os.path.join(war_dir, PLATFORM_COMMITS)
    if os.path.exists(commits):
        with open(commits) as f:
            return platform_commits_build(version, f.read())
    with open(os.path.join(war_dir, 'git-commit')) as f:
        commit = f.readline().split()[1]
    return '%s@%s' % (version.split()[-1], commit[:12])


def _u2(data, at):
    return struct.unpack('>H', data[at:at + 2])[0]


def _element_value(data, utf8, at, types=None):
    """The value of the annotation element at `at` of a class file and where it ends: a string, an enum constant's
    name, a list, an annotation as _annotation gives it, None for others. types, if given, gets the descriptors of the
    classes, enums and annotations it names."""
    tag = chr(data[at])
    if tag == 'e':
        if types is not None:
            types.append(utf8[_u2(data, at + 1)])
        return utf8[_u2(data, at + 3)], at + 5
    if tag == '[':
        values, count, at = [], _u2(data, at + 1), at + 3
        for _ in range(count):
            value, at = _element_value(data, utf8, at, types)
            values.append(value)
        return values, at
    if tag == '@':
        return _annotation(data, utf8, at + 1, types)
    if tag == 'c' and types is not None:
        types.append(utf8[_u2(data, at + 1)])
    return (utf8[_u2(data, at + 1)] if tag == 's' else None), at + 3


def _annotation(data, utf8, at, types=None):
    """(type descriptor, {element: value}) of the annotation at `at` of a class file and where it ends; types, if
    given, gets its type's descriptor and those its values name."""
    type_name, count, values, at = utf8[_u2(data, at)], _u2(data, at + 2), {}, at + 4
    if types is not None:
        types.append(type_name)
    for _ in range(count):
        name = utf8[_u2(data, at)]
        values[name], at = _element_value(data, utf8, at + 2, types)
    return (type_name, values), at


ANNOTATION_ATTRIBUTES = ('RuntimeVisibleAnnotations', 'RuntimeInvisibleAnnotations')
PARAMETER_ANNOTATION_ATTRIBUTES = ('RuntimeVisibleParameterAnnotations', 'RuntimeInvisibleParameterAnnotations')


def annotated_classes(data):
    """The classes the annotations of a class file name, which jdeps does not all report (it reports the types of
    the visible ones): the annotation types and the classes and enums of their values, in nested annotations and
    arrays too; on the class, its fields, its methods and their parameters, visible and invisible; and in the default
    values of an annotation type's elements."""
    utf8, _, pos = _constant_pool(data)
    types = []

    def attributes(pos):
        count, pos = _u2(data, pos), pos + 2
        for _ in range(count):
            name, end = utf8.get(_u2(data, pos)), pos + 6 + struct.unpack('>I', data[pos + 2:pos + 6])[0]
            at = pos + 6
            if name in ANNOTATION_ATTRIBUTES:
                count_at, at = _u2(data, at), at + 2
                for _ in range(count_at):
                    _, at = _annotation(data, utf8, at, types)
            elif name in PARAMETER_ANNOTATION_ATTRIBUTES:
                parameters, at = data[at], at + 1
                for _ in range(parameters):
                    count_at, at = _u2(data, at), at + 2
                    for _ in range(count_at):
                        _, at = _annotation(data, utf8, at, types)
            elif name == 'AnnotationDefault':
                _element_value(data, utf8, at, types)
            pos = end
        return pos
    pos += 8 + 2 * _u2(data, pos + 6)
    for _ in ('fields', 'methods'):
        count, pos = _u2(data, pos), pos + 2
        for _ in range(count):
            pos = attributes(pos + 6)
    attributes(pos)
    # arrays name their element type; primitives and void name no class
    return set(t.lstrip('[')[1:-1].replace('/', '.') for t in types if t.lstrip('[').startswith('L'))


def class_annotations(data):
    """(type descriptor, {element: value}) of the annotations on a class file, from its class-level
    RuntimeVisibleAnnotations."""
    utf8, _, _, pos = _members(data)

    def u2(at):
        return _u2(data, at)

    found = []
    count, pos = u2(pos), pos + 2
    for _ in range(count):
        end = pos + 6 + struct.unpack('>I', data[pos + 2:pos + 6])[0]
        if utf8.get(u2(pos)) == 'RuntimeVisibleAnnotations':
            at = pos + 8
            for _ in range(u2(pos + 6)):
                a, at = _annotation(data, utf8, at)
                found.append(a)
        pos = end
    return found


def rest_requests(data):
    """The (paths, method) of the @RestRequest on a class file."""
    return [([values['path']] + (values.get('optionalPaths') or []), values.get('method'))
            for type_name, values in class_annotations(data) if type_name == REST_REQUEST]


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


def _unsupported_kind(name, hierarchy, supers, seen=()):
    # through the plugin's own classes; extending a platform class off the hot list is a startup reference already
    for s in hierarchy.get(name, ()):
        if s in supers:
            return supers[s]
        if s in hierarchy and s not in seen:
            kind = _unsupported_kind(s, hierarchy, supers, seen + (name,))
            if kind:
                return kind
    return None


def annotation_references(stage, platform_lib):
    """The platform classes the annotations of the plugin's classes name (annotated_classes), to be checked as the
    references jdeps reports are."""
    own, named = set(), set()
    for jar in plugin_jars(stage):
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        data = z.read(n)
                        own.add(class_info(data)[0])
                        named.update(annotated_classes(data))
        except zipfile.BadZipfile:
            continue
    index = platform_class_index(platform_lib)
    return set(c for c in named if c not in own and c in index)


def run_jdeps(stage, platform_lib):
    jdeps = os.path.join(os.environ['JAVA_HOME'], 'bin', 'jdeps') if os.environ.get('JAVA_HOME') else 'jdeps'
    out = []
    for jar in plugin_jars(stage):
        out.append(subprocess.check_output([jdeps, '-verbose:class', '-cp', os.path.join(platform_lib, '*'), jar],
                                           stderr=subprocess.DEVNULL).decode('utf-8', 'replace'))
    return '\n'.join(out)


def agent_sources(stage):
    """(file, syntax tree) of each Python file of the kvmagent part."""
    found = []
    for dirpath, _, names in sorted(os.walk(os.path.join(stage, 'agent', 'kvmagent'))):
        for n in sorted(names):
            if not n.endswith('.py'):
                continue
            path = os.path.join(dirpath, n)
            with open(path) as f:
                found.append((os.path.relpath(path, stage).replace(os.sep, '/'), ast.parse(f.read(), path)))
    return found


def agent_imports(stage):
    """(file, module) of each absolute import in the kvmagent part; 'from a import b' gives a.b, relative imports
    of the plugin's own modules are left out."""
    found = []
    for rel, tree in agent_sources(stage):
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                found += [(rel, a.name) for a in node.names]
            elif isinstance(node, ast.ImportFrom) and not node.level:
                found += [(rel, '%s.%s' % (node.module, a.name)) for a in node.names]
    return found


def agent_paths(stage):
    """(file, path) of each HTTP path the kvmagent part registers or removes (AGENT_PATH_FUNCTIONS) where the path is
    a constant, resolved where Python resolves it: a string; a name bound to one string in its module (or imported
    from a module of the part: from .m import NAME, from . import m then m.NAME); self.NAME or cls.NAME bound to one
    string in the class around the call (or a class it extends in the same file), Class.NAME in that class of the
    file; or such joined with +. A name bound more than once (an assignment, +=, an import), or to anything else, is
    not resolved, nor is a bare name inside a function that binds it (a parameter, an assignment or a target, +=, an
    import, in it or a function around it). Other paths, built at run time, are left to the agent, which checks every
    path at load."""
    sources = dict(agent_sources(stage))

    imported = object()

    def bindings(body):
        # name -> its one string, or imported; None when bound to anything else or more than once
        found = {}

        def bind(name, value):
            found[name] = value if name not in found else None
        for stmt in body:
            if isinstance(stmt, (ast.Import, ast.ImportFrom)):
                for a in stmt.names:
                    bind(a.asname or a.name.split('.')[0], imported)
                continue
            if isinstance(stmt, ast.Assign):
                targets, value = stmt.targets, stmt.value
            elif isinstance(stmt, ast.AnnAssign) and stmt.value is not None or isinstance(stmt, ast.AugAssign):
                targets, value = [stmt.target], None if isinstance(stmt, ast.AugAssign) else stmt.value
            else:
                continue
            for t in targets:
                for n in ast.walk(t):
                    if isinstance(n, ast.Name) and isinstance(n.ctx, ast.Store):
                        one = n is t and isinstance(value, ast.Constant) and isinstance(value.value, str)
                        bind(n.id, value.value if one else None)
        return found

    def function_bindings(func):
        # the names a function binds: its parameters, what it assigns, imports, defines or declares global
        a = func.args
        names = set(x.arg for x in a.posonlyargs + a.args + a.kwonlyargs + [v for v in (a.vararg, a.kwarg) if v])
        todo = list(func.body) if isinstance(func.body, list) else [func.body]
        while todo:
            n = todo.pop()
            if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                names.add(n.name)
                continue
            if isinstance(n, ast.Lambda):
                continue
            if isinstance(n, ast.Name) and isinstance(n.ctx, (ast.Store, ast.Del)):
                names.add(n.id)
            elif isinstance(n, (ast.Import, ast.ImportFrom)):
                names.update(x.asname or x.name.split('.')[0] for x in n.names)
            elif isinstance(n, ast.ExceptHandler) and n.name:
                names.add(n.name)
            elif isinstance(n, (ast.Global, ast.Nonlocal)):
                names.update(n.names)
            todo.extend(ast.iter_child_nodes(n))
        return names

    modules = {}
    for rel, tree in sources.items():
        classes = dict((n.name, n) for n in tree.body if isinstance(n, ast.ClassDef))
        imports = {}
        for node in tree.body:
            if isinstance(node, ast.ImportFrom) and node.level:
                base = os.path.dirname(rel)
                for _ in range(node.level - 1):
                    base = os.path.dirname(base)
                parts = [base] + (node.module.split('.') if node.module else [])
                for a in node.names:
                    if node.module:
                        imports[a.asname or a.name] = ('/'.join(parts) + '.py', a.name)
                    else:
                        imports[a.asname or a.name] = ('/'.join(parts + [a.name]) + '.py', None)
        modules[rel] = (bindings(tree.body), dict((c, bindings(n.body)) for c, n in classes.items()), classes, imports)

    def module_name(rel, name, seen=()):
        if rel not in modules or (rel, name) in seen:
            return None
        constants, _, _, imports = modules[rel]
        if constants.get(name) is not imported:
            return constants.get(name)
        target = imports.get(name)
        return module_name(target[0], target[1], seen + ((rel, name),)) if target and target[1] else None

    def class_name(rel, cls, name, seen=()):
        _, class_constants, classes, _ = modules[rel]
        if cls not in classes or cls in seen:
            return None
        if name in class_constants[cls]:
            value = class_constants[cls][name]
            return value if value is not imported else None
        for base in classes[cls].bases:
            if isinstance(base, ast.Name):
                value = class_name(rel, base.id, name, seen + (cls,))
                if value is not None:
                    return value
        return None

    def value(rel, cls, local, node):
        # local: the names the functions around the call bind
        if isinstance(node, ast.Constant) and isinstance(node.value, str):
            return node.value
        if isinstance(node, ast.Name):
            return module_name(rel, node.id) if node.id not in local else None
        if isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name):
            owner = node.value.id
            if owner in ('self', 'cls'):
                return class_name(rel, cls, node.attr) if cls else None
            if owner in local:
                return None
            if owner in modules[rel][2]:
                return class_name(rel, owner, node.attr)
            target = modules[rel][3].get(owner)
            return module_name(target[0], node.attr) if target and target[1] is None and \
                modules[rel][0].get(owner) is imported else None
        if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
            left, right = value(rel, cls, local, node.left), value(rel, cls, local, node.right)
            return left + right if left is not None and right is not None else None
        return None

    found = []
    for rel, tree in sorted(sources.items()):
        calls = []

        def visit(node, cls, local):
            for child in ast.iter_child_nodes(node):
                if isinstance(child, ast.ClassDef):
                    # a class nested in another is not resolved by self.NAME
                    visit(child, child.name if node is tree else None, local)
                    continue
                if isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef, ast.Lambda)):
                    visit(child, cls, local | function_bindings(child))
                    continue
                if isinstance(child, ast.Call):
                    func = child.func.attr if isinstance(child.func, ast.Attribute) else getattr(child.func, 'id', None)
                    if func in AGENT_PATH_FUNCTIONS:
                        uri = child.args[0] if child.args else next((k.value for k in child.keywords if k.arg == 'uri'),
                                                                    None)
                        path = value(rel, cls, local, uri) if uri is not None else None
                        if path is not None:
                            calls.append(((child.lineno, child.col_offset), path))
                visit(child, cls, local)
        visit(tree, None, frozenset())
        found += [(rel, path) for _, path in sorted(calls)]
    return found


def _agent_import_allowed(module):
    # sys.stdlib_module_names needs python 3.10
    if module.split('.')[0] in sys.stdlib_module_names:
        return True
    return any(module == m or module.startswith(m + '.') for m in AGENT_ALLOWED_MODULES)


def activation_reasons(references, classes, hot, generated=frozenset(), exact_only=frozenset(), contract=False):
    """Why a plugin has to start with the platform (R); none means it can be hot loaded (H).
    hot: (allow, deny) of the hot load list; generated: classes listed besides its allow patterns (contract mode),
    the deny patterns take them off as well; exact_only: classes only an allow line without '*' admits; contract:
    whether the plugin is in contract mode, whose LOAD_TIME_ANNOTATIONS and LOAD_TIME_SUPERS the platform registers
    at load."""
    allow, deny = hot
    startup_only = dict((a, k) for a, k in STARTUP_ONLY_ANNOTATIONS.items()
                        if not (contract and a in LOAD_TIME_ANNOTATIONS))
    startup_supers = dict((s, k) for s, k in STARTUP_ONLY_SUPERS.items() if not (contract and s in LOAD_TIME_SUPERS))

    def listed(c):
        if any(fnmatch.fnmatchcase(c, p) for p in deny):
            return False
        return c in generated or services_admit(c, allow, exact_only)
    reasons = ['startup-reference: %s' % c for c in sorted(references) if not listed(c)]
    hierarchy = dict((name, supers) for name, _, supers, _ in classes)
    for name, strings, _, _ in classes:
        kind = next((k for a, k in sorted(startup_only.items()) if a in strings), None) or \
            _unsupported_kind(name, hierarchy, startup_supers)
        if kind:
            reasons.append('startup-registration: %s (%s)' % (name, kind))
    return reasons


def contract_category(name, flags, strings, is_message, annotations=(), static=(), in_message=False):
    """The category of the contract a platform class is listed in, or None. strings: its constant pool's strings;
    is_message: whether org.zstack.header.message.Message is among its super classes and interfaces; annotations:
    the descriptors of the annotations on the class; static: its static methods that are not private; in_message:
    whether its outermost class is a message."""
    top = name.split('$')[0].rsplit('.', 1)[-1]
    simple = name.rsplit('.', 1)[-1].rsplit('$', 1)[-1]
    if name.startswith('org.zstack.sdk.') or top.endswith(IMPLEMENTATION_SUFFIXES):
        return None
    if flags & ACC_INTERFACE and simple.endswith('ExtensionPoint'):
        # only through contract-services.txt
        return None
    if '$AjcClosure' in name or AROUND_CLOSURE in strings:
        return None
    if top.endswith('Commands'):
        # a holder with static methods of its own has behavior, its nested definitions are listed still
        if name == name.split('$')[0] and [m for m in static if m != '<clinit>']:
            return None
        return 'agent command definitions'
    if is_message:
        return 'messages'
    if top.endswith('CanonicalEvents') and name != name.split('$')[0]:
        # the data the platform's events carry, nested in the class naming their paths
        return 'data structures'
    if any(a in annotations for a in CONSTANT_ANNOTATIONS) or \
            simple.endswith(('Constant', 'Constants', 'CanonicalEvents')) or \
            name.startswith('org.zstack.utils.clouderrorcode.') or (flags & ACC_ENUM and simple.endswith('Errors')):
        return 'constants and settings'
    if any(a in annotations for a in DATA_ANNOTATIONS) or flags & ACC_ENUM or \
            (not flags & (ACC_INTERFACE | ACC_ANNOTATION) and simple.endswith(('Inventory', 'Struct', 'Spec', 'TO'))):
        return 'data structures'
    if in_message and flags & ACC_PUBLIC and not simple[:1].isdigit() and not flags & ACC_SYNTHETIC:
        # the data a message carries, in a class whose outermost class is a message; a public one, not an anonymous,
        # local or synthetic class
        return 'data structures'
    return None


def contract_classes(platform_lib, services=CONTRACT_SERVICES):
    """class -> category of the platform classes in the contract by their category: the org.zstack classes of the jars
    of platform_lib, the first jar in sorted order for a name in more than one. A nested class is listed only when
    its outermost class is in the contract, by a category or by an allow line of services: a plugin using a nested
    class references its outer class as well."""
    supers, both, extension = {}, {}, set()
    for jar in sorted(glob.glob(os.path.join(platform_lib, '*.jar'))):
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if not n.startswith('org/zstack/') or not n.endswith('.class'):
                        continue
                    name = n[:-len('.class')].replace('/', '.')
                    if name in supers:
                        continue
                    data = z.read(n)
                    _, strings, supers[name] = class_info(data)
                    flags = access_flags(data)
                    if flags & ACC_INTERFACE and name.rsplit('.', 1)[-1].endswith('ExtensionPoint'):
                        extension.add(name)
                    # the annotations on the class: a descriptor in the pool may only be a use of the type
                    annotations = [a for a, _ in class_annotations(data)] \
                        if any(a in strings for a in CONSTANT_ANNOTATIONS + DATA_ANNOTATIONS) else ()
                    static = static_methods(data) if n.endswith('Commands.class') else ()
                    # whether a class is a message, or nested in one, is known when all are read
                    both[name] = tuple(contract_category(name, flags, strings, m, annotations, static, n)
                                       for m, n in ((False, False), (True, False), (False, True)))
        except zipfile.BadZipfile:
            continue
    messages = {}

    def is_message(name, seen=()):
        if name not in messages:
            messages[name] = any(s == MESSAGE or (s in supers and s not in seen and is_message(s, seen + (name,)))
                                 for s in supers.get(name, ()))
        return messages[name]
    classes = {}
    for name in supers:
        category = both[name][1 if is_message(name) else 2 if '$' in name and is_message(name.split('$')[0]) else 0]
        if category:
            classes[name] = category
    allow, _ = load_allowlist(services)
    return dict((c, k) for c, k in classes.items()
                if '$' not in c or c.split('$')[0] in classes or services_admit(c.split('$')[0], allow, extension))


def services_admit(cls, allow, exact_only):
    """Whether an allow pattern of the services admits a class; one in exact_only only a line without '*'."""
    return any(fnmatch.fnmatchcase(cls, p) for p in allow if cls not in exact_only or '*' not in p)


def extension_interfaces(platform_lib, names):
    """Those of the names that are platform interfaces named *ExtensionPoint, the first jar in sorted order for a name
    in more than one."""
    found = set()
    for name in names:
        if not name.rsplit('.', 1)[-1].rsplit('$', 1)[-1].endswith('ExtensionPoint'):
            continue
        for jar in sorted(glob.glob(os.path.join(platform_lib, '*.jar'))):
            try:
                with zipfile.ZipFile(jar) as z:
                    data = z.read(name.replace('.', '/') + '.class')
            except (zipfile.BadZipfile, KeyError):
                continue
            if access_flags(data) & ACC_INTERFACE:
                found.add(name)
            break
    return found


def contract_list_text(classes):
    """The classes of contract_classes(), by category in rule order, each sorted."""
    lines = []
    for category in CONTRACT_CATEGORIES:
        lines.append('# %s' % category)
        lines += sorted(c for c, k in classes.items() if k == category)
    return '\n'.join(lines) + '\n'


def _jar_base(jar):
    m = JAR_VERSION.match(jar)
    return m.group(1) if m else jar[:-len('.jar')]


def platform_problems(stage, classes, platform_lib):
    """What a plugin cannot do on one platform build: members it lacks, entity names it takes, jars it has."""
    problems = missing_members(stage, platform_lib)
    # JPQL names entities by their simple names
    plugin_entities = [name for name, strings, _, _ in classes if ENTITY in strings]
    if plugin_entities:
        taken = platform_entity_names(platform_lib)
        problems += ['entity-name-taken: %s' % n for n in plugin_entities if n.rsplit('.', 1)[-1] in taken]
    platform_bases = set(_jar_base(j) for j in os.listdir(platform_lib) if j.endswith('.jar'))
    for jar in sorted(os.path.basename(j) for j in plugin_jars(stage)):
        if _jar_base(jar) in platform_bases:
            problems.append('jar-conflict: %s' % jar)
    return problems


def version_satisfies(version, spec):
    """Every part of a module package version counts (<platform version>.<n>), as zstack-ctl compares it."""
    for constraint in str(spec).split():
        m = _CONSTRAINT.match(constraint)
        if not m:
            return False
        a, b = [int(x) for x in str(version).split('.')], [int(x) for x in m.group(2).split('.')]
        width = max(len(a), len(b))
        a, b = a + [0] * (width - len(a)), b + [0] * (width - len(b))
        if not {'>=': a >= b, '<=': a <= b, '==': a == b, '>': a > b, '<': a < b}[m.group(1) or '==']:
            return False
    return True


def read_module_package(path):
    with tarfile.open(path, 'r:gz') as tar:
        return yaml.safe_load(tar.extractfile(DESCRIPTOR).read())


def module_lib(platform_lib, module_packages, tmp):
    """The platform's WEB-INF/lib as it is with the module packages installed: links to the platform's jars, those
    a module package carries in their place."""
    lib = tempfile.mkdtemp(dir=tmp)
    for jar in os.listdir(platform_lib):
        os.symlink(os.path.join(platform_lib, jar), os.path.join(lib, jar))
    for path in module_packages:
        with tarfile.open(path, 'r:gz') as tar:
            for m in tar.getmembers():
                rest = m.name[len(MODULE_LIB):]
                if m.isfile() and m.name.startswith(MODULE_LIB) and rest.endswith('.jar') and '/' not in rest:
                    target = os.path.join(lib, rest)
                    if os.path.lexists(target):
                        os.remove(target)
                    with open(target, 'wb') as f:
                        f.write(tar.extractfile(m).read())
    return lib


def required_plugins(desc):
    """id -> version constraint or None of each plugin or module package the plugin requires."""
    required = {}
    for dep in (desc.get('requires') or {}).get('plugins') or []:
        dep_id, spec = (dep.get('id'), dep.get('version')) if isinstance(dep, dict) else (dep, None)
        required[dep_id] = spec
    return required


def module_package_problems(desc, modules, builds):
    """A module package a plugin is checked with must be one it requires, at a version it accepts, bound to every
    platform build it is checked against."""
    required = required_plugins(desc)
    problems = []
    for m in modules:
        if m['id'] not in required or (required[m['id']] and not version_satisfies(m['version'], required[m['id']])):
            problems.append('module-package-not-required: %s' % m['id'])
        if [b for b in builds if b not in ((m.get('platform') or {}).get('builds') or [])]:
            problems.append('module-package-build-mismatch: %s' % m['id'])
    return problems


def contract_mode(desc):
    """A plugin.yaml with requires.contract (present and not empty) is checked by the contract; one without it by the
    earlier design."""
    return bool((desc.get('requires') or {}).get('contract'))


def contract_spec(value):
    """The match of a requires.contract value that is a contract spec, otherwise None."""
    return CONTRACT_SPEC.fullmatch(value) if isinstance(value, str) else None


def _rbac_super(name, hierarchy, seen=()):
    """The type of the RBAC package other than RBACDescription that a plugin class extends or implements, directly or
    through the plugin's own classes."""
    for s in hierarchy.get(name, ()):
        if s.startswith(RBAC_PACKAGE) and s != RBAC_ALLOWED_SUPER:
            return s
        if s in hierarchy and s not in seen:
            found = _rbac_super(s, hierarchy, seen + (name,))
            if found:
                return found
    return None


def non_admin_permissions(stage):
    """What a plugin uses of the RBAC package beyond an admin-only declaration. Types are read from every name and
    descriptor of the constant pool: class constants, casts and instanceof, member and generic signatures, and the
    annotations on the class, its fields and methods (as STARTUP_ONLY_ANNOTATIONS are)."""
    found, hierarchy = set(), {}
    for jar in plugin_jars(stage):
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        data = z.read(n)
                        name, strings, supers = class_info(data)
                        hierarchy[name] = supers
                        for text in strings:
                            for t in _RBAC_TYPE.findall(text):
                                t = t.replace('/', '.')
                                if t not in RBAC_ALLOWED_TYPES:
                                    found.add('contract-non-admin-permission: %s uses %s' % (name, t))
                        for _, owner, member, _ in member_references(data):
                            # a member of a type that is refused already is not listed again
                            if owner in RBAC_ALLOWED_TYPES and (owner, member) not in RBAC_ALLOWED_MEMBERS:
                                found.add('contract-non-admin-permission: %s uses %s.%s' % (name, owner, member))
        except zipfile.BadZipfile:
            continue
    for name in hierarchy:
        sup = _rbac_super(name, hierarchy)
        if sup:
            found.add('contract-non-admin-permission: %s uses %s' % (name, sup))
    return sorted(found)


def _descriptor_types(descriptor):
    """The parameter types and the result type of a method descriptor, as field descriptors."""
    types, at = [], 1
    while descriptor[at] != ')':
        start = at
        while descriptor[at] == '[':
            at += 1
        at = descriptor.index(';', at) + 1 if descriptor[at] == 'L' else at + 1
        types.append(descriptor[start:at])
    return types, descriptor[at + 1:]


def inventory_problems(stage):
    """The @Inventory classes of a plugin without the static valueOf(<entity>) or the static collection valueOf the
    load requires (ToInventory.InventoryMetadata), looked for as the load does: in the class, then in its super
    classes; one that may inherit them from a class not of the plugin is not judged. Judged by the descriptors: the
    single one takes an object that is not a collection and gives no collection, the collection one takes and gives a
    collection of java.util."""
    classes = {}
    for jar in plugin_jars(stage):
        try:
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        data = z.read(n)
                        classes[class_info(data)[0]] = data
        except zipfile.BadZipfile:
            continue
    problems = []
    for name, data in sorted(classes.items()):
        annotation = dict(class_annotations(data)).get(INVENTORY)
        if annotation is None:
            continue
        collection_name = annotation.get('collectionValueOfMethod') or 'valueOf'
        found, cls = set(), name
        while cls in classes and len(found) < 2:
            for flags, method, descriptor in _members(classes[cls])[2]:
                params, result = _descriptor_types(descriptor)
                if not flags & ACC_STATIC or len(params) != 1:
                    continue
                if method == 'valueOf' and params[0].startswith('L') and params[0] not in COLLECTION_TYPES \
                        and result not in COLLECTION_TYPES:
                    found.add('single')
                elif method == collection_name and params[0] in COLLECTION_TYPES and result in COLLECTION_TYPES:
                    found.add('collection')
            supers = class_info(classes[cls])[2]
            cls = supers[0] if supers else None
        if cls not in (None, 'java.lang.Object') and len(found) < 2:
            continue
        if 'single' not in found:
            problems.append('contract-inventory: class[%s] annotated by @Inventory but not having a static method'
                            ' valueOf' % name)
        if 'collection' not in found:
            problems.append('contract-inventory: class[%s] annotated by @Inventory but not having a static collection'
                            ' method %s' % (name, collection_name))
    return problems


def check(stage, platforms, hot_list, jdeps_outputs=None, module_packages=()):
    """platforms: platform build -> the root of its war, the plugin is checked against each and must declare
    exactly these as platform.builds (in contract mode none); with more than one, a problem of one build is prefixed
    with it.
    hot_list: the hot load list of the earlier design; in contract mode CONTRACT_SERVICES and each build's
    contract_classes() take its place.
    jdeps_outputs: platform build -> a file of `jdeps -verbose:class` output to use instead of running jdeps.
    module_packages: paths of the module packages the plugin requires, installed on each build; their jars stand in
    for the platform's and their page slots add to the platform's.
    Returns (problems, activation, reasons); a plugin is R if it is on any of the builds."""
    with open(os.path.join(stage, DESCRIPTOR)) as f:
        desc = yaml.safe_load(f)
    problems = []
    declared = sorted(set((desc.get('platform') or {}).get('builds') or []))
    requires = desc.get('requires') or {}
    # an empty, zero or false value is neither a contract spec nor absent
    if 'contract' in requires and not contract_spec(requires['contract']):
        problems.append('contract-spec: %r' % (requires['contract'],))
    if contract_mode(desc):
        # a contract plugin is bound to the contract version, not to platform builds or module packages
        if declared:
            problems.append('contract-platform-builds: platform.builds')
        problems += ['contract-module-requirement: %s' % i for i in required_plugins(desc)
                     if str(i).endswith('-module')]
    elif declared != sorted(platforms):
        problems.append('platform-builds-mismatch: declared %s checked %s' % (','.join(declared), ','.join(sorted(platforms))))
    modules = [read_module_package(p) for p in module_packages]
    problems += module_package_problems(desc, modules, platforms)

    classes = sorted(plugin_classes(stage))
    hot = load_allowlist(CONTRACT_SERVICES if contract_mode(desc) else hot_list)
    reasons = set()
    tmp = tempfile.mkdtemp()
    try:
        for build, war in sorted(platforms.items()):
            platform_lib = os.path.join(war, 'WEB-INF', 'lib')
            if module_packages:
                platform_lib = module_lib(platform_lib, module_packages, tmp)
            if jdeps_outputs:
                with open(jdeps_outputs[build]) as f:
                    output = f.read()
            else:
                output = run_jdeps(stage, platform_lib)
            references = jdeps_references(output, set(os.listdir(platform_lib))) | \
                annotation_references(stage, platform_lib)
            generated, exact_only = frozenset(), frozenset()
            if contract_mode(desc):
                # ruling 2: an extension interface is in the contract only by a line of its own
                generated, exact_only = set(contract_classes(platform_lib)), extension_interfaces(platform_lib,
                                                                                                    references)
            reasons.update(activation_reasons(references, classes, hot, generated, exact_only, contract_mode(desc)))
            mark = '[%s] ' % build if len(platforms) > 1 else ''
            problems += [mark + p for p in platform_problems(stage, classes, platform_lib)]
    finally:
        shutil.rmtree(tmp)
    reasons = sorted(reasons)
    if contract_mode(desc):
        # no contract plugin takes effect with a restart: what would make it R is refused
        problems += ['%s: %s' % (CONTRACT_REASONS[k], rest) for k, rest in (r.split(': ', 1) for r in reasons)]
        reasons = []
    activation = 'R' if reasons else 'H'
    # drivers are loaded by the running management node only
    if activation == 'R' and glob.glob(os.path.join(stage, 'drivers', '*')):
        problems.append('restart-with-drivers: drivers/')
    if activation == 'R':
        problems += restart_migration_problems(stage)

    prefix = 'ORG_ZSTACK_PLUGIN_%s_' % desc['id'].upper().replace('-', '_')
    entities = set((desc.get('mn') or {}).get('entities') or [])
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
    if contract_mode(desc):
        problems += non_admin_permissions(stage) + inventory_problems(stage)

    for path in sorted(glob.glob(os.path.join(stage, 'classes', 'globalConfig', '*.xml'))):
        for config in ET.parse(path).getroot():
            if config.tag.split('}')[-1] != 'config':
                continue
            fields = {child.tag.split('}')[-1]: (child.text or '').strip() for child in config}
            category = fields.get('category')
            if category is not None and category != desc['id']:
                problems.append('config-category: %s: %s' % (os.path.basename(path), category))
            # read as the node's XML reader reads an xsd:boolean: 'true' or '1', whitespace aside, nothing else
            if fields.get('secret', '') in ('true', '1'):
                problems += config_secret_problems(os.path.basename(path), category, fields, activation)

    # an uninstall check's message is one text or the text in each page locale, as zstack-ctl takes it; a check
    # without a message or not a map, and its statement, are zstack-ctl's to refuse at install
    lifecycle = desc.get('lifecycle') or {}
    queries = lifecycle.get('inUseQueries') or [] if isinstance(lifecycle, dict) else []
    if not isinstance(lifecycle, dict):
        problems.append('lifecycle must be a map: %s' % (lifecycle,))
    elif not isinstance(queries, list):
        problems.append('lifecycle.inUseQueries must be a list: %s' % (queries,))
        queries = []
    for query in queries:
        message = query.get('message') if isinstance(query, dict) else None
        if message is not None and not (isinstance(message, str) and message) and not (
                isinstance(message, dict) and all(isinstance(message.get(l), str) and message[l] for l in UI_LOCALES)):
            problems.append('lifecycle.inUseQueries message must be a text or give both zh-CN and en-US: %s'
                            % (message,))
    # zstack-ctl refuses at install a cleanup statement whose rows a backup cannot hold before it runs
    cleanup = lifecycle.get('cleanup') or [] if isinstance(lifecycle, dict) else []
    if not isinstance(cleanup, list):
        problems.append('lifecycle.cleanup must be a list: %s' % (cleanup,))
        cleanup = []
    # a table of the plugin is one its schema files create, as zstack-ctl establishes a plugin's own tables
    own_tables = schema_tables(stage)
    problems += [r for r in (cleanup_reason(sql, own_tables) for sql in cleanup) if r]

    for f, module in agent_imports(stage):
        if not _agent_import_allowed(module):
            problems.append('disallowed-agent-import: %s in %s' % (module, f))
    problems += ['agent-path: %s in %s' % (path, f) for f, path in agent_paths(stage)
                 if not path.startswith('/plugin/%s/' % desc['id'])]
    size = agent_archive_size(stage)
    if size > AGENT_ARCHIVE_LIMIT:
        problems.append('agent-too-large: %.1f MB > 10 MB' % (size / 1024.0 / 1024))
    slots = set(UI_SLOTS)
    for m in modules:
        slots.update((s['slot'], s['resource']) for s in (m.get('provides') or {}).get('uiSlots') or [])
    return problems + ui_problems(stage, desc, slots), activation, reasons


# the same rules the management node applies to a config declared secret (GlobalConfigFacadeImpl's config loader): a
# secret config is a hot-loaded plugin's only, of type java.lang.String, and gives no default or value (the package
# would hold them in clear). identity is <category>.<name>.
def config_secret_problems(filename, category, fields, activation):
    identity = '%s.%s' % (category or '', fields.get('name', ''))
    problems = []
    if activation != 'H':
        problems.append("config-secret: %s: the config %s is declared secret; only a hot-loaded plugin's config may be"
                        % (filename, identity))
    if fields.get('type') != 'java.lang.String':
        problems.append('config-secret: %s: the config %s is declared secret and must be of type java.lang.String'
                        % (filename, identity))
    if fields.get('defaultValue') or fields.get('value'):
        problems.append('config-secret: %s: the config %s is declared secret and may not give a default or a value:'
                        ' the package holds them in clear' % (filename, identity))
    return problems


# zstack-ctl's rule for a lifecycle.cleanup statement (zstackctl feature_plugin.py statement(), cleanup_reason()), the
# same patterns and text: its rows, fixed by its table and its condition, are backed up before it runs
SQL_COMMENT = re.compile(r'--[^\n]*|/\*.*?\*/', re.S)
TABLE_PATTERN = re.compile(r'^[A-Za-z][A-Za-z0-9_]*$')
_CLEANUP_FORM = re.compile(r'^DELETE\s+FROM\s+(\S+)(?:\s+WHERE\b\s*(\S.*))?$', re.I | re.S)
_SQL_LITERAL = re.compile(r"'(?:[^']|'')*'")
_CLEANUP_WORDS = re.compile(r'\b(?:SELECT|USING|JOIN|ORDER\s+BY|LIMIT)\b', re.I)


def cleanup_reason(sql, own_tables):
    """Why a lifecycle.cleanup statement is not DELETE FROM <table> [WHERE <condition>], without WHERE only on a table
    of the plugin (own_tables), None when it is."""
    text = SQL_COMMENT.sub(' ', str(sql or '')).strip()
    m = _CLEANUP_FORM.match(text)
    words = _SQL_LITERAL.sub("''", m.group(2) or '') if m else ''
    if not m or re.search(r'[#;"`$\\]', text) or not TABLE_PATTERN.match(m.group(1)) or "'" in words.replace("''", '') \
            or _CLEANUP_WORDS.search(words) or not m.group(2) and m.group(1) not in own_tables:
        return ('lifecycle.cleanup takes one DELETE FROM <table> [WHERE <condition>] per entry, without WHERE only on '
                'a table of the plugin, and without SELECT, USING, JOIN, ORDER BY, LIMIT, # ; " ` $ \\: %s' % sql)
    return None


def sql_statements(sql):
    """The statements of a migration, comments taken out and whitespace collapsed: (as written, with string literals
    emptied for matching)."""
    statements, text, plain, quote, i = [], [], [], None, 0
    while i < len(sql):
        c = sql[i]
        if quote:
            text.append(c)
            if c == '\\' and quote != '`':
                text.append(sql[i + 1:i + 2])
                i += 2
                continue
            if c == quote:
                quote = None
                plain.append(c)
            elif quote == '`':
                plain.append(c)
        elif c in '\'"`':
            quote = c
            text.append(c)
            plain.append(c)
        elif sql.startswith('/*', i):
            i = sql.find('*/', i + 2)
            i = len(sql) if i < 0 else i + 2
            text.append(' ')
            plain.append(' ')
            continue
        elif c == '#' or sql.startswith('--', i) and sql[i + 2:i + 3] in ('', ' ', '\t', '\n', '\r'):
            i = sql.find('\n', i)
            i = len(sql) if i < 0 else i
            continue
        elif c == ';':
            statements.append((''.join(text), ''.join(plain)))
            text, plain = [], []
        else:
            text.append(c)
            plain.append(c)
        i += 1
    statements.append((''.join(text), ''.join(plain)))
    return [(' '.join(t.split()), ' '.join(p.upper().replace('`', '').split())) for t, p in statements if t.strip()]


def _top_level_clauses(text):
    clauses, depth, start = [], 0, 0
    for i, c in enumerate(text):
        depth += {'(': 1, ')': -1}.get(c, 0)
        if c == ',' and depth == 0:
            clauses.append(text[start:i].strip())
            start = i + 1
    return clauses + [text[start:].strip()]


def changes_existing_schema(statement):
    """Whether a statement (upper case, literals emptied) drops, renames or changes a table or column, or adds a column
    a row written without it cannot fill: what the version still running until the restart cannot work with."""
    if re.match(r'(DROP\s+(TABLE|VIEW|DATABASE|SCHEMA)|RENAME\s+TABLE)\b', statement):
        return True
    alter = re.match(r'ALTER\s+(?:ONLINE\s+|IGNORE\s+)?TABLE\s+\S+\s+(.*)$', statement)
    for clause in _top_level_clauses(alter.group(1)) if alter else []:
        if re.match(r'(DROP\s+(?!(INDEX|KEY|FOREIGN|PRIMARY|CONSTRAINT|CHECK)\b)|RENAME\s+(?!(INDEX|KEY)\b)|CHANGE\b|MODIFY\b)',
                    clause):
            return True
        if re.match(r'ADD\s+(?!(INDEX|KEY|UNIQUE|PRIMARY|FOREIGN|CONSTRAINT|FULLTEXT|SPATIAL|CHECK|PARTITION)\b)', clause) \
                and re.search(r'\bNOT\s+NULL\b', clause) and not re.search(r'\b(DEFAULT|AUTO_INCREMENT)\b', clause):
            return True
    return False


def restart_migration_problems(stage):
    """A plugin taking effect with a restart migrates the database at install, while the management nodes keep running
    the installed version until they restart: its migrations may only add tables, nullable or defaulted columns and
    indexes."""
    problems = []
    for path in sorted(glob.glob(os.path.join(stage, 'db', '*.sql'))):
        with open(path) as f:
            statements = sql_statements(f.read())
        problems += ['restart-migration: %s: %s' % (os.path.basename(path), text) for text, plain in statements
                     if changes_existing_schema(plain)]
    return problems


# a plugin's own table: one its schema files CREATE in the zstack database, case kept (zstack-ctl schema_tables)
_CREATE_TABLE = re.compile(r'^CREATE\s+(?:OR\s+REPLACE\s+)?(TEMPORARY\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?'
                           r'(?:([A-Za-z0-9_]+)\s*\.\s*)?([A-Za-z0-9_]+)', re.I)


def schema_tables(stage):
    """The tables the plugin's schema files (db/*.sql) create in the zstack database, in creation order, case kept:
    the plugin's own tables, as zstack-ctl's schema_tables establishes them, read with the same sql_statements the
    restart migration check uses. A temporary table and a table qualified by another database are not the plugin's."""
    names = []
    for path in sorted(glob.glob(os.path.join(stage, 'db', '*.sql'))):
        with open(path) as f:
            statements = sql_statements(f.read())
        for text, _ in statements:
            m = _CREATE_TABLE.match(text.replace('`', ''))
            if not m or m.group(1) or m.group(2) and m.group(2) != 'zstack':
                continue
            if m.group(3) not in names:
                names.append(m.group(3))
    return names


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


def ui_problems(stage, desc, slots=UI_SLOTS):
    """Format problems of the ui part, the same rules zstack-ctl applies before installing. slots: the page slots
    the plugin may use, the platform's and those of the module packages it is checked with."""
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
                 if (s['slot'], s['resource']) not in slots]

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
            tar.add(os.path.join(stage, n), arcname=n, filter=_package_mode)
        _add_bytes(tar, MANIFEST, manifest)
    return path


def _package_mode(info):
    # a file keeps its execute bits (a program of the agent part), never group or other write
    info.mode &= 0o755
    return info


def _add_bytes(tar, name, data, mode=0o644):
    info = tarfile.TarInfo(name)
    info.size = len(data)
    info.mode = mode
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
                _add_bytes(tar, m.name, d, m.mode & 0o755)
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
    b.add_argument('--platform-war', action='append', required=True,
                   help='the unpacked war of a platform build the plugin is for, once for each build')
    b.add_argument('--key', help='private key to sign the package with; unsigned without it')
    b.add_argument('--mvn-args', default='', help='more arguments of mvn, e.g. "-o -Dmaven.repo.local=DIR"')
    b.add_argument('--module-package', action='append', default=[],
                   help='a module package the plugin requires, installed on the platform builds; once for each')
    c = sub.add_parser('check')
    c.add_argument('--plugin-dir', required=True)
    c.add_argument('--ui-dir')
    c.add_argument('--platform-war', action='append', required=True,
                   help='the unpacked war of a platform build the plugin is for, once for each build')
    c.add_argument('--jdeps-output', help='use this jdeps -verbose:class output instead of running jdeps, one war only')
    c.add_argument('--hot-list', default=HOTLOAD_LIST, help='platform classes hot loading is verified with')
    c.add_argument('--module-package', action='append', default=[],
                   help='a module package the plugin requires, installed on the platform builds; once for each')
    p = sub.add_parser('pack')
    p.add_argument('--plugin-dir', required=True)
    p.add_argument('--ui-dir')
    p.add_argument('--out', required=True)
    s = sub.add_parser('sign')
    s.add_argument('--package', required=True)
    s.add_argument('--key', required=True)
    g = sub.add_parser('gen-contract-list', help='the platform classes in the contract by their category')
    g.add_argument('--platform-lib', required=True, help="a platform war's WEB-INF/lib")
    g.add_argument('--out', help='file to write the list to; stdout without it')
    args = parser.parse_args()

    if args.command == 'sign':
        sign(args.package, args.key)
        return
    if args.command == 'gen-contract-list':
        text = contract_list_text(contract_classes(args.platform_lib))
        if args.out:
            with open(args.out, 'w') as f:
                f.write(text)
        else:
            sys.stdout.write(text)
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
        if args.command in ('build', 'check'):
            platforms = dict((platform_build_id(w), w) for w in args.platform_war)
            jdeps = getattr(args, 'jdeps_output', None)
            if jdeps and len(platforms) > 1:
                parser.error('--jdeps-output goes with one --platform-war')
            problems, activation, reasons = check(stage, platforms, getattr(args, 'hot_list', None) or HOTLOAD_LIST,
                                                  dict((b, jdeps) for b in platforms) if jdeps else None,
                                                  args.module_package)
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
