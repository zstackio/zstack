#!/usr/bin/env python3
"""Build, check, pack and sign ZStack feature plugin packages (.zpkg).

  build --plugin-dir DIR [--ui-dir UI] --out DIR --platform-war WAR... [--key PRIVATE_KEY_PEM] [--mvn-args ARGS] [--ui ZSTACK_UI_TGZ...]
  check --plugin-dir DIR [--ui-dir UI] --platform-war WAR... [--jdeps-output FILE] [--ui ZSTACK_UI_TGZ...]
  gen-contract-list --platform-lib DIR [--out FILE]
  gen-metric-catalog --platform-lib DIR [--out FILE] [--baseline FILE]
  gen-ui-exports --contract X.Y --ui ZSTACK_UI_TGZ... [--out FILE]
  pack  --plugin-dir DIR [--ui-dir UI] --out DIR
  sign  --package PKG --key PRIVATE_KEY_PEM

DIR is either a plugin project made from template/ (plugin.yaml, pom.xml, target/*.jar, src/main/zpkg/)
or an unpacked package (plugin.yaml, lib/, classes/, db/, drivers/, agent/, ui/). UI is the plugin's UI
package in zstack-ui-next (dist/ built by `pnpm run build`, routes.json, menus.json, slots.json, locale/).
WAR is the unpacked war of a platform build the plugin is for (VERSION, git-commit, WEB-INF/lib, WEB-INF/classes/tools),
repeated for each build. check applies the rules of the zstack-ctl in it, then those only the packer knows. build runs
`mvn clean package` in DIR and `pnpm run build` in UI, then check, packs and signs (with --key).
"""
import argparse
import ast
import fnmatch
import functools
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
import types
import xml.etree.ElementTree as ET
import zipfile

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
MANIFEST = 'META-INF/MANIFEST.sha256'
SIGNATURE = 'META-INF/zpkg.sig'
DESCRIPTOR = 'plugin.yaml'
PACKAGE_ROOTS = ('lib/', 'classes/', 'db/', 'drivers/', 'agent/', 'ui/')
OPTIONAL_UI_LOCALES = ('de-DE', 'fr-FR', 'id-ID', 'ja-JP', 'ko-KR', 'ru-RU', 'th-TH', 'zh-TW')
# The React of the Cloud UI shell, which shares it with remotes: they carry no copy of it.
UI_REACT = '19.3.1'
# The names the shared @zstack modules of the shipped UI releases export, by contract (gen-ui-exports).
UI_EXPORTS = os.path.join(HERE, 'ui-exports.txt')
UI_TOOLKIT = '@zstack/design-biz-cloud/feature-plugin-v1'
# How the platform's own pages ask the page server, and what the toolkit has in its place.
UI_INNER_MODULES = {'@apollo/client': 'gql, useFeaturePluginListQuery or useFeaturePluginListRead',
                    '@zstack/gql-cloud': 'useFeaturePluginListRead or useFeaturePluginAccount'}
# When a slot calls no interface of its plugin, its remote takes all of the toolkit but what calls that interface, and
# what runs operations of the platform only beside platformActions.
UI_OWN_API_EXPORTS = frozenset(('FeaturePluginResourceFilter', 'useFeaturePluginQuery', 'useFeaturePluginRead'))
UI_OPERATION_EXPORTS = frozenset(('useFeaturePluginAction', 'useFeaturePluginImageUpload'))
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
# the fields of the platform's commands to the hosts that a plugin may change before the agent runs them, by the
# command's path; a field in a list stands for the field of every element. A field is added here when a plugin needs it,
# never the path of a disk.
COMMAND_FIELDS = {
    '/network/l2vxlan/createbridge': ('dstport',),
    '/network/l2vxlan/createbridges': ('bridgeCmds.dstport',),
    '/storagedevice/iscsi/login': ('iscsiTargets',),
    '/vm/configsync/ports': ('portsConfig',),
    '/vm/volume/exportnbdvolumes': ('volumeInfos.nbdServer',),
    '/vm/volume/takecbtbackup': ('volumeInfos.nbdServer',),
}
ERROR_CODE = re.compile(r'^ORG_ZSTACK_[A-Z0-9_]+_\d{5}$')
JAR_VERSION = re.compile(r'^(.*?)-\d[\w.]*\.jar$')
ENTITY = 'Ljavax/persistence/Entity;'
REST_REQUEST = 'Lorg/zstack/header/rest/RestRequest;'
INVENTORY = 'Lorg/zstack/header/search/Inventory;'
LONG_JOB_FOR = 'Lorg/zstack/header/longjob/LongJobFor;'
RESOURCE_VO = 'org.zstack.header.vo.ResourceVO'
OWNED_BY_ACCOUNT = 'org.zstack.header.identity.OwnedByAccount'
PROGRESS_SERVICE = 'org.zstack.core.progress.ProgressReportService'
PROGRESS_RANGE_DESC = 'Lorg/zstack/header/core/progress/TaskProgressRange;'
PARALLEL_STAGE_DESC = 'Lorg/zstack/core/progress/ParallelTaskStage;'
PROGRESS_ALLOWED_MEMBERS = {
    ('reportProgress', '(Ljava/lang/String;)V'),
    ('reportProgress', '(Ljava/lang/String;[Ljava/lang/Object;)V'),
    ('getTaskStage', '()%s' % PROGRESS_RANGE_DESC),
    ('markTaskStage', '(%s)%s' % (PROGRESS_RANGE_DESC, PROGRESS_RANGE_DESC)),
    ('markTaskStage', '(%s%s)%s' % (PROGRESS_RANGE_DESC, PROGRESS_RANGE_DESC, PROGRESS_RANGE_DESC)),
    ('markParallelTaskStage', '(%s%sLjava/util/List;)%s' % (PROGRESS_RANGE_DESC, PROGRESS_RANGE_DESC, PARALLEL_STAGE_DESC)),
    ('markParallelTaskExactStage', '(%sLjava/util/List;)%s' % (PROGRESS_RANGE_DESC, PARALLEL_STAGE_DESC)),
    ('splitTaskStage', '(%sLjava/util/List;)Ljava/util/List;' % PROGRESS_RANGE_DESC),
}
# the collections of java.util a collection valueOf of an inventory takes and gives
COLLECTION_TYPES = frozenset('Ljava/util/%s;' % t for t in (
    'Collection', 'List', 'Set', 'SortedSet', 'NavigableSet', 'Queue', 'Deque', 'ArrayList', 'LinkedList', 'Vector',
    'HashSet', 'LinkedHashSet', 'TreeSet', 'ArrayDeque'))
# the upgrade gate holds and the UI channel lets through only writes under /<plugin id>/
WRITE_METHODS = ('POST', 'PUT', 'PATCH', 'DELETE')
# what the platform registers only when it starts, so no plugin can bring it, by super class or interface
STARTUP_ONLY_SUPERS = {RESOURCE_VO: 'resource',
                       'org.zstack.zwatch.namespace.AbstractNamespace': 'zwatch namespace',
                       'org.zstack.zwatch.datatype.Namespace': 'zwatch namespace'}
# Of RBAC a plugin has admin-only permissions, exact tenant API classes and named pre-defined role declarations;
# unrelated RBAC APIs and overloads remain outside the package contract.
RBAC_PACKAGE = 'org.zstack.header.identity.rbac.'
_RBAC_TYPE = re.compile(r'org/zstack/header/identity/rbac/[\w$/]+')
# types a plugin class may name; RBAC itself only as the outer class of PermissionBuilder (javac's InnerClasses)
RBAC_ALLOWED_TYPES = tuple(RBAC_PACKAGE + t for t in ('RBACDescription', 'RBAC', 'RBAC$PermissionBuilder',
                                                      'RBAC$Permission', 'RBAC$RoleBuilder', 'RBAC$Role'))
# Exact JVM descriptors keep a same-named overload from widening the package contract.
RBAC_CLASS = RBAC_PACKAGE + 'RBAC'
RBAC_PERMISSION_BUILDER = RBAC_CLASS + '$PermissionBuilder'
RBAC_DESCRIPTION = RBAC_PACKAGE + 'RBACDescription'
RBAC_ROLE_BUILDER = RBAC_PACKAGE + 'RBAC$RoleBuilder'
RBAC_CLASS_DESC = RBAC_CLASS.replace('.', '/')
RBAC_PERMISSION_BUILDER_DESC = RBAC_PERMISSION_BUILDER.replace('.', '/')
RBAC_ROLE_BUILDER_DESC = RBAC_ROLE_BUILDER.replace('.', '/')
RBAC_ALLOWED_MEMBERS = {
    (RBAC_PERMISSION_BUILDER, 'name', '(Ljava/lang/String;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_PERMISSION_BUILDER, 'adminOnlyAPIs', '([Ljava/lang/String;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_PERMISSION_BUILDER, 'adminOnlyAPIs', '([Ljava/lang/Class;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_PERMISSION_BUILDER, 'build', '()L%s$Permission;' % RBAC_CLASS_DESC),
    (RBAC_DESCRIPTION, 'permissionBuilder', '()L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_DESCRIPTION, 'permissions', '()V'),
    (RBAC_DESCRIPTION, 'contributeToRoles', '()V'),
    (RBAC_DESCRIPTION, 'roles', '()V'),
    (RBAC_DESCRIPTION, 'globalReadableResources', '()V'),
    (RBAC_PERMISSION_BUILDER, 'normalAPIs', '([Ljava/lang/Class;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_DESCRIPTION, 'roleBuilder', '()L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'name', '(Ljava/lang/String;)L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'uuid', '(Ljava/lang/String;)L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'permissionsByName', '([Ljava/lang/String;)L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'build', '()V'),
    # a no-argument constructor grants nothing by itself; unsafe RBAC subclasses are refused separately
    *((t, '<init>', '()V') for t in (RBAC_CLASS, RBAC_PERMISSION_BUILDER, RBAC_CLASS + '$Permission')),
}
# the only type of the package a plugin class may extend or implement
RBAC_ALLOWED_SUPER = RBAC_PACKAGE + 'RBACDescription'
# A plugin may reference the platform classes of contract_classes() and the services and extension
# interfaces this file lists by hand; a reference to any other platform class is refused.
CONTRACT_SERVICES = os.path.join(HERE, 'contract-services.txt')
METRIC_CATALOG_GENERATOR = os.path.join(HERE, 'MetricCatalogGenerator.java')
# in the order their rules are tried
CONTRACT_CATEGORIES = ('agent command definitions', 'messages', 'constants and settings', 'data structures')
MESSAGE = 'org.zstack.header.message.Message'
API_MESSAGE = 'org.zstack.header.message.APIMessage'
API_SYNC_CALL = 'org.zstack.header.message.APISyncCallMessage'
ACC_PUBLIC, ACC_PRIVATE, ACC_STATIC, ACC_INTERFACE, ACC_SYNTHETIC, ACC_ANNOTATION, ACC_ENUM = \
    0x0001, 0x0002, 0x0008, 0x0200, 0x1000, 0x2000, 0x4000
# what AspectJ weaving generates for an around advice; it calls into the woven implementation
AROUND_CLOSURE = 'org/aspectj/runtime/internal/AroundClosure'
# implementation classes, and the classes nested in them, by the simple name of the top-level class
IMPLEMENTATION_SUFFIXES = ('Impl', 'Base', 'Factory', 'Flow', 'Manager', 'Host')
CONSTANT_ANNOTATIONS = ('Lorg/zstack/core/config/GlobalConfigDefinition;', 'Lorg/zstack/core/GlobalPropertyDefinition;',
                        'Lorg/zstack/header/tag/TagDefinition;')
DATA_ANNOTATIONS = (ENTITY, 'Ljavax/persistence/metamodel/StaticMetamodel;', 'Ljavax/persistence/MappedSuperclass;',
                    'Lorg/zstack/header/search/Inventory;')


def load_allowlist(path, contract=None):
    allow, deny = [], []
    available = True
    with open(path) as f:
        for line in f:
            line = line.strip()
            if contract is not None and line.startswith('# @since '):
                major, minor = map(int, line[len('# @since '):].split('.'))
                available = contract[0] == major and contract[1] >= minor
            elif line and not line.startswith('#'):
                (deny if line.startswith('!') or not available else allow).append(line.lstrip('!'))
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


def _constant_pool(data, refs=None):
    """The UTF-8 and class entries of a class file's constant pool, and where the pool ends; refs, if given, gets
    the field, method and name-and-type entries: index -> (tag, first index, second index)."""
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


def platform_build_id(war_dir):
    """The build of the war: <version>@<the first 12 hex of the zstack commit git-commit names>."""
    with open(os.path.join(war_dir, 'VERSION')) as f:
        version = f.read()
    with open(os.path.join(war_dir, 'git-commit')) as f:
        commit = f.readline().split()[1]
    return '%s@%s' % (version.split()[-1], commit[:12])


def _u2(data, at):
    return struct.unpack('>H', data[at:at + 2])[0]


def _element_value(data, utf8, at, types=None):
    """The value of the annotation element at `at` of a class file and where it ends: a string, an enum constant's
    name, a class descriptor, a list, an annotation as _annotation gives it, None for others. types, if given, gets the descriptors of the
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
    return (utf8[_u2(data, at + 1)] if tag in ('s', 'c') else None), at + 3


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


def plugin_classes(stage, mn_supers=None, jobs=None):
    mn_jars = set(glob.glob(os.path.join(stage, 'lib', '*.jar'))) if mn_supers is not None else ()
    for jar in plugin_jars(stage):
        try:
            with zipfile.ZipFile(jar) as z:
                for entry in z.namelist():
                    if entry.endswith('.class'):
                        data = z.read(entry)
                        name, strings, supers = class_info(data)
                        if jar in mn_jars and entry == name.replace('.', '/') + '.class':
                            mn_supers[name] = supers
                        if jobs is not None and LONG_JOB_FOR in strings:
                            target = dict(class_annotations(data)).get(LONG_JOB_FOR)
                            if target is not None:
                                api = target.get('value') or ''
                                jobs[name] = api[1:-1].replace('/', '.') if api.startswith('L') else ''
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
    # through the plugin's own classes; extending a platform class outside the contract is a problem already
    for s in hierarchy.get(name, ()):
        if s in supers:
            return supers[s]
        if s in hierarchy and s not in seen:
            kind = _unsupported_kind(s, hierarchy, supers, seen + (name,))
            if kind:
                return kind
    return None


def class_files(stage):
    """The content of each class file in the plugin's jars."""
    for jar in plugin_jars(stage):
        if zipfile.is_zipfile(jar):
            with zipfile.ZipFile(jar) as z:
                for n in z.namelist():
                    if n.endswith('.class'):
                        yield z.read(n)


def uses_class(data, name):
    """Whether a class file uses a class. Of a nested class javac writes the outer one into the file too, that alone is
    no use."""
    names, type_of = _class_names(data), re.compile('L%s[;<]' % re.escape(name.replace('.', '/')))
    return name in names and not any(n.startswith(name + '$') for n in names) or \
        any(owner == name for _, owner, _, _ in member_references(data)) or \
        any(type_of.search(s) for s in class_info(data)[1])


def annotation_references(stage, platform_lib):
    """The platform classes the annotations of the plugin's classes name (annotated_classes), to be checked as the
    references jdeps reports are."""
    own, named = set(), set()
    for data in class_files(stage):
        own.add(class_info(data)[0])
        named.update(annotated_classes(data))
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
    roots = [os.path.join(stage, 'agent', part) for part in ('kvmagent', 'consoleproxy')]
    for dirpath, _, names in sorted(row for root in roots for row in os.walk(root)):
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
                    if isinstance(child.func, ast.Subscript) and isinstance(child.func.slice, ast.Constant):
                        func = child.func.slice.value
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


def _agent_import_allowed(module, allowed=AGENT_ALLOWED_MODULES):
    # sys.stdlib_module_names needs python 3.10
    if module.split('.')[0] in sys.stdlib_module_names:
        return True
    return any(module == m or module.startswith(m + '.') for m in allowed)


def contract_problems(references, classes, services, generated, exact_only, resources=frozenset()):
    """The platform classes a plugin uses outside the contract, and what it brings that the platform registers only when
    it starts. services: (allow, deny) of CONTRACT_SERVICES; generated: classes listed besides its allow patterns, the
    deny patterns take them off as well; exact_only: classes only an allow line without '*' admits."""
    allow, deny = services

    def listed(c):
        if any(fnmatch.fnmatchcase(c, p) for p in deny):
            return False
        return c in generated or services_admit(c, allow, exact_only)
    problems = ['contract-reference: %s' % c for c in sorted(references) if not listed(c)]
    hierarchy = dict((name, supers) for name, _, supers, _ in classes)
    for name, _, _, _ in classes:
        kind = _unsupported_kind(name, hierarchy, STARTUP_ONLY_SUPERS)
        if kind == 'resource' and name in resources:
            continue
        if kind:
            problems.append('contract-startup-registration: %s (%s)' % (name, kind))
    return problems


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


def metric_catalog_entries(text):
    entries = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line or line.startswith('#'):
            continue
        parts = line.split('\t')
        if len(parts) != 3 or not parts[0] or not parts[1]:
            raise ValueError('invalid metric catalog row %d' % number)
        key = (parts[0], parts[1])
        labels = set(filter(None, parts[2].split(',')))
        if key in entries and entries[key] != labels:
            raise ValueError('conflicting metric catalog rows for %s/%s' % key)
        entries[key] = labels
    return entries


def metric_catalog_problems(previous, current):
    old = metric_catalog_entries(previous)
    new = metric_catalog_entries(current)
    problems = []
    for namespace, metric in sorted(old):
        key = (namespace, metric)
        if key not in new:
            problems.append('metric-catalog-removed: %s/%s' % key)
            continue
        for label in sorted(old[key] - new[key]):
            problems.append('metric-catalog-label-removed: %s/%s label %s' % (namespace, metric, label))
    return problems


def metric_catalog_text(platform_lib):
    jars = sorted(glob.glob(os.path.join(platform_lib, '*.jar')))
    if not jars:
        raise ValueError('platform library has no jars: %s' % platform_lib)
    java_home = os.environ.get('JAVA_HOME')
    javac = os.path.join(java_home, 'bin', 'javac') if java_home else shutil.which('javac')
    java = os.path.join(java_home, 'bin', 'java') if java_home else shutil.which('java')
    if not javac or not java or not os.path.isfile(javac) or not os.path.isfile(java):
        raise ValueError('JDK 8 javac and java are required to generate the metric catalog')

    with tempfile.TemporaryDirectory(prefix='zpkg-metric-catalog-') as tmp:
        try:
            subprocess.check_call([javac, '-source', '8', '-target', '8', '-d', tmp, METRIC_CATALOG_GENERATOR],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            classpath = os.pathsep.join([tmp] + jars)
            output = subprocess.check_output([java, '-cp', classpath, 'MetricCatalogGenerator', platform_lib],
                                             stderr=subprocess.PIPE, universal_newlines=True)
        except subprocess.CalledProcessError as e:
            raise ValueError('cannot read metric definitions from the platform library') from e
    rows = []
    for line in output.splitlines():
        parts = line.split('\t')
        if len(parts) != 3:
            raise ValueError('metric catalog generator returned a malformed row')
        rows.append(line)
    return '# namespace\tmetric\tlabels (generated from ZWatch Namespace classes)\n' + \
        ('\n'.join(sorted(set(rows))) + '\n' if rows else '')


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
    annotations on the class, its fields and methods."""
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
                        for _, owner, member, descriptor in member_references(data):
                            if owner == PROGRESS_SERVICE and (member, descriptor) not in PROGRESS_ALLOWED_MEMBERS:
                                found.add('contract-progress: %s uses %s.%s' % (name, owner, member))
                            # a member of a type that is refused already is not listed again
                            if owner in RBAC_ALLOWED_TYPES and (owner, member, descriptor) not in RBAC_ALLOWED_MEMBERS:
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


def config_entries(stage):
    for path in sorted(glob.glob(os.path.join(stage, 'classes', 'globalConfig', '*.xml'))):
        for config in ET.parse(path).getroot().iter():
            if config.tag.split('}')[-1] != 'config':
                continue
            fields = {child.tag.split('}')[-1]: (child.text or '').strip() for child in config}
            yield path, fields


# What contract 1.9 added for CheckDecider and OperationCheck: a package answers it with a bean of that name.
CHECKS_1_9 = ('drs.cpuModel', 'drs.storageType', 'host.portDown', 'localStorage.liveMigrate.guestPlatform',
              'portForwarding.multipleVips')
OPERATIONS_1_9 = ('job.start', 'snapshot.delete', 'vm.expunge', 'volume.expunge')


def error_texts(root):
    """The words for errors by language and code."""
    texts = {}
    for path in glob.glob(os.path.join(root, 'classes', 'i18n', 'globalErrorCodeMapping', 'global-error-*.json')):
        with open(path, encoding='utf-8') as f:
            texts.setdefault(os.path.basename(path)[len('global-error-'):].split('.')[0], {}).update(json.load(f))
    return texts


def error_arguments(text):
    """The numbers of the arguments that the words for an error show, as the management node counts them."""
    found = [number for number, kind in re.findall(r'%(?:(\d+)\$)?[-#+0,(]*\d*(?:\.\d+)?([a-zA-Z%])', text) if kind not in '%n']
    return {int(number) for number in found if number} | set(range(1, found.count('') + 1))


def contract_19_problems(stage, contract, wars):
    """What contract 1.9 brought for the files of the management node part: a package that requires an earlier one has none
    of it, and its words for an error of the platform show the arguments of the platform's."""
    beans = {bean.get('id') or bean.get('name') for path in glob.glob(
        os.path.join(stage, 'classes', 'pluginSpringConfigXml', '**', '*.xml'), recursive=True)
        for bean in ET.parse(path).iter() if bean.tag.split('}')[-1] == 'bean'}
    used = ['check ' + name for name in CHECKS_1_9 if name in beans]
    used += ['operation check ' + name for name in OPERATIONS_1_9 if name in beans]
    used += sorted('guestOs/' + os.path.basename(p) for p in glob.glob(os.path.join(stage, 'classes', 'guestOs', '*.xml')))
    texts, unfit = error_texts(stage), []
    platforms = [error_texts(os.path.join(war, 'WEB-INF')) for war in wars] if texts else []
    for language in sorted(texts):
        for code, text in sorted(texts[language].items()):
            native = [platform[language][code] for platform in platforms if code in platform.get(language, {})]
            if native and code not in used:
                used.append('the text of ' + code)
            # where the words of two platforms differ, either will do
            if native and not (isinstance(text, str) and re.fullmatch(r'([^%]|%%|%(\d+\$)?s)*', text)
                               and error_arguments(text) in map(error_arguments, native)):
                unfit.append("the text of %s in %s has to show the arguments of the platform's, each as %%s or as %%2$s with "
                             'its number: %s' % (code, language, native[0]))
    return unfit if contract >= (1, 9) else ['%s requires contract >=1.9' % name for name in used]


# zvr reads plugin.yaml and the signed manifest of a cut up to 1 MiB each
ROUTER_METADATA_LIMIT = 1024 * 1024


@functools.lru_cache(maxsize=None)
def installer_rules(war):
    """What the zstack-ctl of a platform checks before it installs a package: its feature_plugin.py, loaded alone."""
    for path in glob.glob(os.path.join(war, 'WEB-INF', 'classes', 'tools', 'zstackctl-*.tar.gz')):
        with tarfile.open(path, 'r:gz') as tar:
            for member in tar:
                if member.name.endswith('/zstackctl/feature_plugin.py'):
                    rules = types.ModuleType('feature_plugin')
                    exec(compile(tar.extractfile(member).read(), member.name, 'exec'), rules.__dict__)
                    return rules
    raise SystemExit('no zstack-ctl that installs plugins in %s/WEB-INF/classes/tools, the check needs its rules' % war)


def installer_reasons(rules, stage, desc):
    """Why this zstack-ctl refuses the package on whatever node of its platform."""
    lifecycle = desc.get('lifecycle') or {}
    if not isinstance(lifecycle, dict):
        return ['lifecycle must be a map: %s' % (lifecycle,)]
    reasons = ['lifecycle.%s must be a list: %s' % (key, lifecycle[key]) for key in ('usedBy', 'inUseQueries', 'cleanup')
               if not isinstance(lifecycle.get(key) or [], list)] or rules.validate_descriptor(desc)
    if reasons:
        return reasons
    with tempfile.TemporaryDirectory() as tmp:
        package = pack(stage, tmp)
        with tarfile.open(package, 'r:gz') as tar:
            reasons = rules.validate_files(desc, [m.name for m in tar.getmembers() if m.isfile()],
                                           lambda name: tar.extractfile(name).read())
        if reasons:
            return reasons
        try:
            rules.read_package(package)
            if 'vrouter' in desc:
                rules.write_router_cuts(package, desc['id'], tmp)
        except rules.PluginError as e:
            return [str(e)]
        data = rules.plugin_data(package, desc['id'])
        return (rules.replaced_form_reasons(package, desc['id']) + data['reasons'] + rules.foreign_changes(package)
                + [r for r in (rules.cleanup_reason(sql, data['tables']) for sql in rules.cleanup_statements(desc)) if r])


def check(stage, platforms, jdeps_outputs=None):
    """platforms: platform build -> the root of its war, the plugin is checked against each; with more than one, a
    problem of one build is prefixed with it.
    jdeps_outputs: platform build -> a file of `jdeps -verbose:class` output to use instead of running jdeps.
    Returns the problems: those of zstack-ctl, and the packer's own of a package that zstack-ctl accepts."""
    with open(os.path.join(stage, DESCRIPTOR)) as f:
        desc = yaml.safe_load(f)
    marks = {build: '[%s] ' % build if len(platforms) > 1 else '' for build in platforms}
    problems = inner_module_problems(stage)
    for build, war in sorted(platforms.items()):
        rules = installer_rules(war)
        problems += [marks[build] + r for r in installer_reasons(rules, stage, desc)]
    if problems:
        return problems

    mn_supers, jobs = {}, {}
    classes = sorted(plugin_classes(stage, mn_supers, jobs))
    contract_version = tuple(map(int, desc['requires']['contract'][len('>='):].split('.')))
    mn, ui = desc.get('mn') or {}, desc.get('ui') or {}
    named = [('mn.' + key, name) for key in ('jars', 'config') for name in mn.get(key) or []]
    named += [('ui.' + key, ui[key]) for key in ('routes', 'menus', 'slots') if key in ui]
    problems += ['%s in %s is not in the package' % (name, key) for key, name in named
                 if not os.path.isfile(os.path.join(stage, name))]
    resources = {name for name, strings, supers, _ in classes
                 if ENTITY in strings and supers and supers[0] == RESOURCE_VO and name in mn_supers
                 and name in (mn.get('entities') or [])}
    # what the load refuses too, in its words
    owned, stored = [{name for name in mn.get('entities') or [] if _unsupported_kind(name, mn_supers, {kind: kind})}
                     for kind in (OWNED_BY_ACCOUNT, RESOURCE_VO)]
    problems += ['a plugin entity that implements OwnedByAccount must extend ResourceVO, the platform keeps an owner'
                 ' for resources only: %s' % name for name in sorted(owned - stored)]
    opens = any('normalAPIs' in strings and RBAC_PERMISSION_BUILDER_DESC in strings for _, strings, _, _ in classes)
    if opens and resources - owned:
        problems.append('the package opens APIs to projects and stores resources (%s): declare all its APIs in'
                        ' adminOnlyAPIs, or let every one of these resources implement'
                        ' OwnedByAccount' % ', '.join(sorted(name.rsplit('.', 1)[-1] for name in resources)))
    if 'longJobs' in mn or jobs:
        names = mn.get('longJobs')
        prefix = 'APIPlugin_' + desc['id'].replace('-', '_') + '_'
        if not isinstance(names, list) or not names or not all(isinstance(n, str) for n in names) or \
                len({n.rsplit('.', 1)[-1] for n in names}) != len(names) or sorted(names) != sorted(jobs.values()):
            problems.append('mn.longJobs must match the unique @LongJobFor API classes')
        for job, api in sorted(jobs.items()):
            simple = api.rsplit('.', 1)[-1]
            if job not in mn_supers or api not in mn_supers or len(simple) > 255 or not re.fullmatch(
                    re.escape(prefix) + '[A-Z][a-zA-Z0-9]*Msg', simple) or not _unsupported_kind(
                    job, mn_supers, {'org.zstack.header.longjob.LongJob': 'long job'}):
                problems.append('invalid plugin long job: %s for %s' % (job, api))
    services = load_allowlist(CONTRACT_SERVICES, contract_version)
    outside = set()
    for build, war in sorted(platforms.items()):
        platform_lib = os.path.join(war, 'WEB-INF', 'lib')
        if jdeps_outputs:
            with open(jdeps_outputs[build]) as f:
                output = f.read()
        else:
            output = run_jdeps(stage, platform_lib)
        references = jdeps_references(output, set(os.listdir(platform_lib))) | annotation_references(stage, platform_lib)
        # a nested class with a line of its own is open without its outer class
        references -= {c for c in {n.split('$')[0] for n in references if '$' in n and n in services[0]}
                       if not any(uses_class(data, c) for data in class_files(stage))}
        # an extension interface is in the contract only by a line of its own
        outside.update(contract_problems(references, classes, services, set(contract_classes(platform_lib)),
                                         extension_interfaces(platform_lib, references), resources))
        if jobs:
            apis = plugin_api_message_classes(mn_supers, [platform_lib])
            problems += ['long job target is not a plugin API: %s' % api for api in sorted(set(jobs.values()) - apis)]
        if desc.get('ui'):
            outside.update(ui_problems(stage, desc, contract_version, installer_rules(war), platform_lib, mn_supers))
        problems += [marks[build] + p for p in platform_problems(stage, classes, platform_lib)]
        if any(fields.get('category') == desc['id'] for _, fields in config_entries(os.path.join(war, 'WEB-INF'))):
            problems.append(marks[build] + 'platform-config-category: %s' % desc['id'])
    problems += sorted(outside)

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
    problems += non_admin_permissions(stage) + inventory_problems(stage)
    problems += contract_19_problems(stage, contract_version, platforms.values())

    for path, fields in config_entries(stage):
        category = fields.get('category')
        if category is not None and category != desc['id']:
            problems.append('config-category: %s: %s' % (os.path.basename(path), category))
        # read as the node's XML reader reads an xsd:boolean: 'true' or '1', whitespace aside, nothing else
        if fields.get('secret', '') in ('true', '1'):
            problems += config_secret_problems(os.path.basename(path), category, fields)

    problems += earlier_version_problems(stage, rules)

    if 'vrouter' in desc:
        files = package_files(stage)
        # the manifest pack() writes: one line per file
        manifest = sum(len('%s  %s\n' % ('0' * 64, n)) for n in files)
        if os.path.getsize(os.path.join(stage, DESCRIPTOR)) > ROUTER_METADATA_LIMIT or manifest > ROUTER_METADATA_LIMIT:
            problems.append('a router takes plugin.yaml and the manifest of at most 1 MiB each: the package has %d '
                            'files' % len(files))
    problems += ['kvmagent.commandFields: %s of the host command %s is not a field a plugin may change' % (name, uri)
                 for uri, names in sorted(((desc.get('kvmagent') or {}).get('commandFields') or {}).items())
                 for name in names if name not in COMMAND_FIELDS.get(uri, ())]
    for f, module in agent_imports(stage):
        allowed = ('zstacklib.utils.plugin', 'zstacklib.utils.jsonobject') if f.startswith('agent/consoleproxy/') else AGENT_ALLOWED_MODULES
        if not _agent_import_allowed(module, allowed):
            problems.append('disallowed-agent-import: %s in %s' % (module, f))
    problems += ['agent-path: %s in %s' % (path, f) for f, path in agent_paths(stage)
                 if not path.startswith('/plugin/%s/' % desc['id'])]
    return problems


# the same rules the management node applies to a config declared secret (GlobalConfigFacadeImpl's config loader): a
# secret config is of type java.lang.String and gives no default or value (the package would hold them in clear).
# identity is <category>.<name>.
def config_secret_problems(filename, category, fields):
    identity = '%s.%s' % (category or '', fields.get('name', ''))
    problems = []
    if fields.get('type') != 'java.lang.String':
        problems.append('config-secret: %s: the config %s is declared secret and must be of type java.lang.String'
                        % (filename, identity))
    if fields.get('defaultValue') or fields.get('value'):
        problems.append('config-secret: %s: the config %s is declared secret and may not give a default or a value:'
                        ' the package holds them in clear' % (filename, identity))
    return problems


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


def non_idempotent_statements(sql):
    """Statements that fail when run again, as a migration that stopped half way does. Tables are created with IF NOT
    EXISTS, columns and indexes added with CALL ADD_COLUMN / CALL CREATE_INDEX (conf/db/upgrade/beforeMigrate.sql)."""
    bad = []
    for text, plain in sql_statements(sql):
        if re.match(r'CREATE\s+TABLE\s+(?!IF\s+NOT\s+EXISTS\b)', plain) or re.match(r'ALTER\s+TABLE\b', plain) \
                or re.match(r'CREATE\s+(UNIQUE\s+)?INDEX\b', plain):
            bad.append(text)
    return bad


# what a version that does not know of it cannot run with: a table or column dropped or renamed, a column its rows leave
# empty, a key they may break. A MODIFY may narrow a column, which cannot be seen in it
BREAKING = r'(?:DROP (?:TABLE|VIEW)|RENAME TABLE|CREATE UNIQUE INDEX|CALL (?:ZSTACK ?\. ?)?DROP_COLUMN)\b'
BREAKING_CLAUSE = re.compile(
    r' ?(?:CHANGE|RENAME (?!INDEX|KEY)|DROP (?!INDEX|KEY|FOREIGN|PRIMARY|CONSTRAINT|CHECK|PARTITION)|'
    r'ADD (?:CONSTRAINT (?:\S+ )?)?(?:UNIQUE|PRIMARY)|ADD (?!.*\b(?:DEFAULT|AUTO_INCREMENT)\b).*\bNOT NULL)\b')


def earlier_version_problems(stage, rules):
    """The statements of the schema files after the first that the version before cannot run with. It does on every node
    that has not switched yet, and on all of them after an undone upgrade: nothing takes a schema file back."""
    problems = []
    for name in rules._schema_files(package_files(stage))[1:]:
        with open(os.path.join(stage, name)) as f:
            for text, plain in sql_statements(f.read()):
                alter = re.search(rules.START + r'ALTER (?:ONLINE |IGNORE )*TABLE \S+ (.*)$', plain)
                # without what stands in brackets each comma ends a clause
                clauses = re.sub(r'\([^()]*\)', '', alter.group(1)).split(',') if alter else []
                if re.search(rules.START + BREAKING, plain) or any(BREAKING_CLAUSE.match(c) for c in clauses):
                    problems.append('earlier-version: %s: the version before runs with these tables too, during an '
                                    'upgrade and after its undo: keep what it uses, add only tables, indexes and '
                                    'columns that may be null or have a default: %s' % (os.path.basename(name), text))
    return problems


def plugin_api_message_classes(supers, platform_libs=()):
    """The plugin's own mn APIMessage classes, following its and the platform's class hierarchy."""
    indexes = [platform_class_index(lib) for lib in platform_libs]
    platform_supers = {}

    def parents(name):
        if name in supers:
            return supers[name]
        if name in platform_supers:
            return platform_supers[name]
        path = name.replace('.', '/') + '.class'
        for index in indexes:
            jar_path = index.get(name)
            if not jar_path:
                continue
            try:
                with zipfile.ZipFile(jar_path) as z:
                    _, _, result = class_info(z.read(path))
                platform_supers[name] = result
                return result
            except (KeyError, zipfile.BadZipfile):
                continue
        platform_supers[name] = []
        return []

    def is_api_message(name, seen=()):
        if name == API_MESSAGE:
            return True
        if name in seen:
            return False
        return any(is_api_message(parent, seen + (name,)) for parent in parents(name))

    return {name for name in supers if is_api_message(name)}


# What the page server of a release calls its lists, detail pages and headings of settings, and what each one takes.
# gen-ui-exports reads it without a platform, so these three and ui_named_places() stand here as in zstack-ctl.
UI_PLACES = 'zstack-ui-server/ui-config/plugin-places.json'
# The kinds that name a thing of the platform at such a place, and where the file has the keys of a place.
UI_PLACE_KEYS = {'action.hide': 'actions', 'field.hide': 'fields', 'column.hide': 'columns', 'setting.hide': 'settings',
                 'list.filter': 'searchKeys', 'list.defaultOrder': 'sortKeys'}
# What a list can do for plugins beside showing them: its plugin columns in the export, its rows on a card, and to open in
# the order of a plugin's setting.
UI_LIST_FEATURES = ('export', 'count', 'list.defaultOrder')


def ui_named_places(places):
    """What the file UI_PLACES offers: (kind, name), (feature, name) for what a list can do beside, and (kind, name, key)
    for what a package may hide, the fields it may add to the search and the columns it may sort a list by.
    Lists that one query fills have the fields of the search once, at the list the others name in keysOf. The objects its
    rows belong to stand there in related, each with the list whose search has their fields, without those marked listOnly."""
    offered = {name: place['slots'] + [f for f in UI_LIST_FEATURES if place.get(UI_PLACE_KEYS.get(f, f))]
               for name, place in places.items()}

    def keys(name, field):
        place = places.get(name, {})
        return place.get(field) or places.get(place.get('keysOf'), {}).get(field, {})
    return ({(kind, name) for name, kinds in offered.items() for kind in kinds}
            | {(kind, name, key) for name in places
               for kind, field in UI_PLACE_KEYS.items() if kind in offered[name] for key in keys(name, field)}
            | {('list.filter', name, '%s.%s' % (relation, key)) for name in places if 'list.filter' in offered[name]
               for relation, other in keys(name, 'related').items()
               for key, search in keys(other, 'searchKeys').items() if not search.get('listOnly')})


def _resource_config_problems(entry, where):
    if 'resourceConfigs' not in entry:
        return []
    problems = []
    configs = entry['resourceConfigs']
    if not isinstance(configs, list) or not configs:
        return ['ui-resource-configs: %s must be a non-empty list of category/name pairs' % where]
    seen = set()
    for config in configs:
        if (not isinstance(config, dict) or set(config) != {'category', 'name'} or
                not isinstance(config.get('category'), str) or
                not re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9._~-]{0,127}', config['category']) or
                not isinstance(config.get('name'), str) or
                not re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9._~-]{0,127}', config['name'])):
            problems.append('ui-resource-configs: %s entries must contain only valid category and name strings' % where)
            continue
        key = (config['category'], config['name'])
        if key in seen:
            problems.append('ui-resource-configs: %s contains duplicate category/name pairs' % where)
        seen.add(key)
    return problems


def platform_operation_problems(names, platform_libs):
    """{class: what is wrong} for the classes platformActions names: an operation is an API message of the platform
    with a REST route that is answered by an event."""
    problems = {}
    for index in [platform_class_index(lib) for lib in platform_libs]:
        def read(name):
            with zipfile.ZipFile(index[name]) as z:
                return z.read(name.replace('.', '/') + '.class')

        for name in names:
            if name not in index:
                problems[name] = 'is not a class of the platform'
                continue
            supers = [name]
            while supers[-1] in index and supers[-1] != API_MESSAGE:
                supers.append(class_info(read(supers[-1]))[2][0])
            if supers[-1] != API_MESSAGE or API_SYNC_CALL in supers or not rest_requests(read(name)):
                problems[name] = 'is not an operation of the platform: an API message with a REST route, answered by an event'
    return problems


_JS_TOKEN = re.compile(r"""\s+|//[^\n]*|/\*.*?\*/|([\w$]+|"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'"""
                       r"""|=>|\.\.\.|\?\.|[=!]==?|[<>]=|.)""", re.S)
_JS_REGEX = re.compile(r'/(?:[^/\\\[\n]|\\.|\[(?:[^\]\\\n]|\\.)*\])+/\w*')
_JS_TEMPLATE = re.compile(r'(?:[^`\\$]|\\.|\$(?!\{))*(`|\$\{)', re.S)
_JS_NAME = re.compile(r'[A-Za-z_$][\w$]*')
_JS_PAIRS = {'(': ')', '[': ']', '{': '}'}
_JS_BEFORE_REGEX = ('return', 'typeof', 'case', 'in', 'of', 'delete', 'void', 'throw', 'new', 'else', 'do', 'yield', 'await')


class JsScopes:
    """The tokens of a minified script and where its short names are declared: enough to tell an import's name from
    the same letter reused by an inner function or another module."""

    def __init__(self, text):
        self.tokens, self.match, self.parent, opened, templates = [], {}, [], [], []
        tokens, pos = self.tokens, 0

        def add(token):
            if token in (')', ']', '}'):
                if not opened or _JS_PAIRS[tokens[opened[-1]]] != token:
                    raise ValueError('unbalanced %s' % token)
                self.match[len(tokens)] = opened[-1]
                self.match[opened.pop()] = len(tokens)
            self.parent.append(opened[-1] if opened else -1)
            if token in _JS_PAIRS:
                opened.append(len(tokens))
            tokens.append(token)

        def template(pos):
            part = _JS_TEMPLATE.match(text, pos)
            if not part:
                raise ValueError('unfinished template')
            if part.group(1) == '`':
                add('""')
            else:
                add('(')  # an expression inside a template
                templates.append(len(opened))
            return part.end()

        while pos < len(text):
            last = tokens[-1] if tokens else ';'
            if text[pos] == '`':
                pos = template(pos + 1)
                continue
            if text[pos] == '}' and templates and templates[-1] == len(opened):
                templates.pop()
                add(')')
                pos = template(pos + 1)
                continue
            value = last in (')', ']', '}') or (last[0] in '"\'/' and len(last) > 1) or (
                re.match(r'[\w$]', last) and last not in _JS_BEFORE_REGEX)
            regex = text[pos] == '/' and text[pos + 1:pos + 2] not in ('/', '*') and not value and _JS_REGEX.match(text, pos)
            found = regex or _JS_TOKEN.match(text, pos)
            if regex:
                add(found.group())
            elif found.group(1):
                add(found.group(1))
            pos = found.end()
        if opened:
            raise ValueError('unbalanced %s' % tokens[opened[-1]])
        self.names, self.requires = {}, {}
        self._declare()

    def _expression_end(self, i):
        while i < len(self.tokens) and self.tokens[i] not in (',', ';', ')', ']', '}', 'let', 'const', 'var'):
            i = self.match[i] + 1 if self.tokens[i] in _JS_PAIRS else i + 1
        return i

    def _pattern(self, i, end):
        """The names a parameter list or a destructuring pattern declares, without its default values."""
        while i < end:
            if self.tokens[i] == '=':
                i = self._expression_end(i + 1)
                continue
            if _JS_NAME.fullmatch(self.tokens[i]) and self.tokens[i + 1] != ':':
                yield self.tokens[i]
            i += 1

    def _declare(self):
        tokens, match, functions = self.tokens, self.match, set()

        def declare(names, start, end):
            for name in names:
                self.names.setdefault(name, []).append((start, end))

        for i, token in enumerate(tokens):
            if token == '=>':
                start = match[i - 1] if tokens[i - 1] == ')' else i - 1
                params = list(self._pattern(start, i))
                block = tokens[i + 1] == '{'
                end = match[i + 1] if block else self._expression_end(i + 1)
                functions.update([i + 1] if block else [])
            elif token == '{' and i and tokens[i - 1] == ')':
                start = match[i - 1]
                if tokens[start - 1] in ('if', 'for', 'while', 'switch', 'with'):
                    continue
                params, end = list(self._pattern(start, i)), match[i]
                if tokens[start - 1] != 'catch':
                    functions.add(i)
            else:
                continue
            declare(params, start, end)
            if len(params) == 3:  # a bundled module: (module, exports, require)
                self.requires[start, end] = params
        for i, token in enumerate(tokens):
            if token not in ('let', 'const', 'var', 'function', 'class') or i and tokens[i - 1] == '.' \
                    or i + 1 == len(tokens) or tokens[i + 1] in (':', '(', ',', '}', '='):
                continue
            scope = self.parent[i]
            if token == 'var':
                while scope != -1 and scope not in functions:
                    scope = self.parent[scope]
            end = match[scope] if scope != -1 else len(tokens)
            if scope != -1 and tokens[scope] == '(' and tokens[scope - 1] == 'for':
                end = match[end + 1] if tokens[end + 1] == '{' else self._expression_end(end + 1)
            i += 1
            if token in ('function', 'class'):
                i += tokens[i] == '*'
                declare([tokens[i]] if _JS_NAME.fullmatch(tokens[i]) and tokens[i] != 'extends' else [], scope, end)
                continue
            while True:
                after = match[i] + 1 if tokens[i] in _JS_PAIRS else i + 1
                declare(self._pattern(i, after), scope, end)
                if after < len(tokens) and tokens[after] == '=':
                    after = self._expression_end(after + 1)
                if after >= len(tokens) or tokens[after] != ',':
                    break
                i = after + 1

    def scope(self, name, i):
        """The innermost scope around token i that declares the name, None for a global one."""
        return min((s for s in self.names.get(name, ()) if s[0] <= i <= s[1]), key=lambda s: s[1] - s[0], default=None)

    def members(self, ids):
        """(id, name) of each member the script reads from a bundled module with one of these ids."""
        tokens, imports = self.tokens, {}
        for i in range(1, len(tokens) - 3):
            if tokens[i + 1] != '(' or tokens[i + 3] != ')' or tokens[i + 2].strip('"\'') not in ids:
                continue
            module = self.requires.get(self.scope(tokens[i], i))
            if not module or module[2] != tokens[i]:
                continue
            module_id = tokens[i + 2].strip('"\'')
            if tokens[i + 4:i + 5] == ['.']:
                yield module_id, tokens[i + 5]
            elif tokens[i - 1] == '=':
                imports[tokens[i - 2], self.scope(tokens[i - 2], i - 2)] = module_id
        names = {name for name, _ in imports}
        for i in range(1, len(tokens) - 2):
            if tokens[i] in names and tokens[i + 1] == '.' and tokens[i - 1] not in ('.', '?.'):
                module_id = imports.get((tokens[i], self.scope(tokens[i], i)))
                if module_id:
                    yield module_id, tokens[i + 2]

    def exports(self, module_id):
        """The names the bundled module exports; None when it is not in this script or re-exports a computed list."""
        tokens = self.tokens
        for i in range(len(tokens) - 1):
            if tokens[i].strip('"\'') != module_id or tokens[i + 1] != '(':
                continue
            body = self.match[i + 1] + 1
            params = self.requires.get((i + 1, self.match.get(body)))
            if tokens[body] != '{' or not params:
                continue
            found = None
            for j in range(body, self.match[body]):
                if tokens[j:j + 5] != [params[2], '.', 'd', '(', params[1]] \
                        or self.scope(params[2], j) != (i + 1, self.match[body]):
                    continue
                k = j + 5
                while tokens[k] == ',':
                    if tokens[k + 1] != '{':
                        return None
                    end, k = self.match[k + 1], k + 2
                    found = found or set()
                    while k < end:
                        found.add(tokens[k].strip('"\''))
                        k = self._expression_end(k + 1) + 1
                    k = end + 1
            return found
        return None


def load_ui_exports(path):
    """{(major, minor): {module: names}}"""
    exports = {}
    with open(path) as f:
        for line in f:
            if line.strip() and not line.startswith('#'):
                contract, module, *names = line.split()
                exports.setdefault(tuple(map(int, contract.split('.'))), {})[module] = set(names)
    return exports


def write_ui_exports(path, contract, modules):
    """Replace one contract's lists and keep the comments and the other contracts."""
    lines = []
    if os.path.exists(path):
        with open(path) as f:
            lines = [l for l in f if not l.startswith(contract + ' ')]
    lines += ['%s %s %s\n' % (contract, m, ' '.join(sorted(names))) for m, names in sorted(modules.items())]
    with open(path, 'w') as f:
        f.writelines(lines)


def shell_exports(releases):
    """{module: names} every given zstack_ui.tgz exports from the @zstack modules its shell shares, and {kind: names}
    of the places its page server has. A module that re-exports a computed list is left out."""
    result = None
    for release in releases:
        texts, places = [], {}
        with tarfile.open(release, 'r:gz') as tar:
            for m in tar:
                if re.fullmatch(r'(\./)?zstack-ui/[^/]+\.js', m.name):
                    texts.append(tar.extractfile(m).read().decode('utf-8', 'replace'))
                elif re.fullmatch(r'(\./)?' + re.escape(UI_PLACES), m.name):
                    places = json.loads(tar.extractfile(m).read().decode('utf-8'))
        ids = {}
        for text in texts:
            for name, module_id in re.findall(r'\{name:"(@zstack/[^"]+)",version:"[^"]*",factory:\(\)=>'
                                              r'(?:(?!factory:).)*?\(\)=>\(\)=>__webpack_require__\("?([^")]+)"?\)', text, re.S):
                ids.setdefault(name, module_id)
        found, scripts = {}, {}
        for name, module_id in ids.items():
            for n, text in enumerate(texts):
                if re.search(r'[{,]"?%s"?\(' % re.escape(module_id), text):
                    if n not in scripts:
                        scripts[n] = JsScopes(text)
                    names = scripts[n].exports(module_id)
                    if names:
                        found[name] = names
                        break
        if not found:
            raise ValueError('no shared @zstack module found in the shell')
        for kind, *name in ui_named_places(places):
            found.setdefault(kind, set()).add('/'.join(name))
        result = found if result is None else {m: result[m] & found[m] for m in result if m in found}
    return result


def release_texts(rules, release):
    """The Chinese and the English texts of the platform in a zstack_ui.tgz, {language: {key: text}}."""
    found = {}
    with tarfile.open(release, 'r:gz') as tar:
        for m in tar:
            for language in rules.UI_LOCALES:
                # the folder of the modules has a link to the file
                if m.isfile() and re.fullmatch(r'(\./)?node_modules/(\.pnpm/[^/]+/node_modules/)?' + re.escape(rules.UI_TEXTS % language), m.name):
                    found[language] = json.loads(tar.extractfile(m).read().decode('utf-8'))
            if len(found) == len(rules.UI_LOCALES):
                return {language: found[language] for language in rules.UI_LOCALES}
    raise ValueError('no texts of the Cloud UI in %s' % release)


def package_texts(stage):
    """The words a package has for texts of the platform."""
    path = os.path.join(stage, 'ui', 'terms.json')
    if not os.path.exists(path):
        return {}
    with open(path) as f:
        return json.load(f).get('texts', {})


def ui_contract_places():
    """{contract: what its page calls its lists, pages and headings, and what the lists can do}, from contract 1.8 on."""
    places = {contract: {(kind, *name.split('/')) for kind, names in lists.items() if not kind.startswith('@') for name in names}
              for contract, lists in load_ui_exports(UI_EXPORTS).items()}
    return {contract: named for contract, named in places.items() if named}


def ui_place_problems(rules, places, version):
    """Which of these places, see ui_entry_places() and ui_order_places(), the page of the lowest contract does not have.
    A contract without names of its own is held to those of the newest one before it, or to the oldest ones."""
    contracts = ui_contract_places()
    named = contracts[max((c for c in contracts if c <= version), default=min(contracts))]
    available, problems = rules.ui_places(named), []
    for place in rules.ui_places_lacking(places, named, available):
        later = [c for c in sorted(contracts) if c > version and place in contracts[c]]
        problems.append('ui-slot: ' + ('list %s does not support "%s"' % place[::-1]
                                       if len(place) == 2 and place[0] in UI_LIST_FEATURES else ' '.join(place))
                        + (' requires contract >=%d.%d' % later[0] if later else
                           ': there is no such key at this place' if len(place) == 3 else ''))
    return problems


def shared_modules(stage, part='shared'):
    """The modules the remote of a package takes from the shell, or its own (exposes), as its federation manifest
    declares them."""
    try:
        with open(os.path.join(stage, 'ui', 'remote', 'mf-manifest.json')) as f:
            return [m for m in json.load(f)[part] if isinstance(m, dict) and isinstance(m.get('name'), str)]
    except (OSError, ValueError, KeyError, TypeError):
        return []


def inner_module_problems(stage):
    # a document copied from these modules when the remote is built is no entry here
    return ['ui-shared: the remote binds %s of the platform, use %s of %s' % (m['name'], functions, UI_TOOLKIT)
            for m in shared_modules(stage) for inner, functions in UI_INNER_MODULES.items()
            if (m['name'] + '/').startswith(inner + '/')]


def ui_export_problems(version, shared, files, silent=False, operations=False):
    """What the remote reads from the shell's shared @zstack modules and the UI of its lowest contract does not export.
    A contract without a list of its own is held to the newest list before it, or to the oldest one.
    silent: a slot calls no interface of the plugin; operations: such a slot names operations of the platform."""
    lists = load_ui_exports(UI_EXPORTS)
    contract = max((c for c in lists if c <= version), default=min(lists))
    scripts = [(name, data.decode('utf-8', 'replace')) for name, data in files if name.endswith('.js')]
    ids = {}
    for _, text in scripts:
        ids.update(re.findall(r'[{,]"?([\w+/]+)"?:\{shareScope:"[^"]*",shareKey:"(@zstack/[^"]+)"', text))
    # A bundler that writes the shared modules another way must not turn this check off.
    problems = ['ui-export: cannot read how the remote uses %s' % m['name'] for m in shared
                if scripts and m['name'] in lists[contract] and m['name'] not in ids.values()]
    missing, calling = {}, {}
    for name, text in scripts:
        if not any(re.search(r'\(["\']?%s["\']?\)' % re.escape(i), text) for i in ids):
            continue
        try:
            members = set(JsScopes(text).members(ids))
        except ValueError as e:
            problems.append('ui-export: cannot read %s: %s' % (name, e))
            continue
        for module_id, member in members:
            module = ids[module_id]
            if module in lists[contract] and member not in lists[contract][module] | {'__esModule'}:
                missing.setdefault((module, member), name)
            if silent and module == UI_TOOLKIT and (
                    member in UI_OWN_API_EXPORTS or member in UI_OPERATION_EXPORTS and not operations):
                calling.setdefault(member, name)
    problems += ['ui-required-apis: a slot declares that it calls no interface, but the remote takes %s (%s)' % taken
                 for taken in sorted(calling.items())]
    return problems + ['ui-export: %s of %s is not in the UI of contract %d.%d (%s)' % ((member, module) + contract + (name,))
                       for (module, member), name in sorted(missing.items())]


def ui_problems(stage, desc, contract, rules, platform_lib, mn_supers):
    """What the rules of zstack-ctl leave open in the ui part: what the UI of the lowest contract does not have, the classes
    the entries name and the optional translations."""
    def load(name, default):
        path = os.path.join(stage, 'ui', *name.split('/'))
        if not os.path.exists(path):
            return default
        with open(path) as f:
            return json.load(f)

    def remote_files():
        for name in package_files(stage):
            if name.startswith('ui/remote/'):
                with open(os.path.join(stage, *name.split('/')), 'rb') as f:
                    yield name, f.read()

    routes, menus, slots = [load(name + '.json', []) for name in ('routes', 'menus', 'slots')]
    problems = ['ui-bff: ui/bff/'] if os.path.isdir(os.path.join(stage, 'ui', 'bff')) else []
    shared = shared_modules(stage)
    problems += ['ui-shared: %s must request a version range containing React %s' % (m['name'], UI_REACT) for m in shared
                 if m['name'] in rules.UI_REACT_MODULES
                 and not rules.version_in_range(UI_REACT, rules._react_range(m['requiredVersion']))]
    # a part the platform draws has no code in the remote
    silent = [s for s in slots if s.get('requiredApis') == [] and not rules.ui_platform_drawn(s)]
    problems += ui_export_problems(contract, shared, remote_files(), bool(silent), any(s.get('platformActions') for s in silent))
    settings = {fields.get('name'): fields for _, fields in config_entries(stage) if fields.get('category') == desc['id']}
    problems += ui_place_problems(rules, [p for s in slots for p in rules.ui_entry_places(s)] + rules.ui_order_places(settings), contract)

    entries = [(r['path'], r) for r in routes] + [('%s %s' % (s['slot'], s['resource']), s) for s in slots]
    apis = plugin_api_message_classes(mn_supers, [platform_lib]) if any('requiredApis' in e for _, e in entries) else set()
    operations = {n for _, e in entries for n in e.get('platformActions', ())}
    unusable = platform_operation_problems(operations, [platform_lib]) if operations else {}
    own = {m.get('path') for m in shared_modules(stage, 'exposes')}
    for where, entry in entries:
        if own and rules.ui_own_code(entry) and entry['module'] not in own:
            problems.append('ui-module: the remote does not have %s (%s)' % (entry['module'], where))
        problems += ['ui-required-apis: %s is not a plugin APIMessage class' % n for n in sorted(set(entry.get('requiredApis', ())) - apis)]
        problems += _resource_config_problems(entry, where)
        problems += ['ui-platform-actions: %s %s' % (n, unusable[n]) for n in entry.get('platformActions', ()) if n in unusable]
    problems += ['ui-menu-resource-configs: %s' % m['key'] for m in menus if 'resourceConfigs' in m]

    # Optional translations may omit keys. Every key still needs both primary texts.
    messages = [load('locale/%s.json' % l, {}) for l in rules.UI_LOCALES]
    for locale in OPTIONAL_UI_LOCALES:
        translations = load('locale/%s.json' % locale, {})
        if not isinstance(translations, dict):
            problems.append('ui-i18n: ui/locale/%s.json' % locale)
            continue
        problems += ['ui-i18n: %s' % k for k, v in translations.items() if not isinstance(v, str) or any(k not in m for m in messages)]
    return problems


def staging(plugin_dir, tmp, ui_dir=None):
    """Lays a plugin project out as a package; an unpacked package is used as it is. ui_dir: the plugin's UI package
    in zstack-ui-next, already built."""
    if not os.path.exists(os.path.join(plugin_dir, 'pom.xml')):
        if not ui_dir:
            return plugin_dir
        if os.path.isdir(os.path.join(plugin_dir, 'ui')):
            raise SystemExit('unpacked plugin already has ui/; use --ui-dir only when the package has no UI payload')
        stage = os.path.join(tmp, 'stage')
        shutil.copytree(plugin_dir, stage)
        _copy_ui(ui_dir, stage)
        return stage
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
        # a jar declared in drivers is hot loaded as a plugin driver
        folder = 'drivers' if 'drivers/%s' % os.path.basename(jar) in drivers else 'lib'
        os.makedirs(os.path.join(stage, folder), exist_ok=True)
        shutil.copy(jar, os.path.join(stage, folder))
    if ui_dir:
        _copy_ui(ui_dir, stage)
    return stage


def _copy_ui(ui_dir, stage):
    """Copy a built UI. UI-only unpacked packages keep every existing payload file."""
    ui_stage = os.path.join(stage, 'ui')
    os.makedirs(ui_stage, exist_ok=True)
    remote_dst = os.path.join(ui_stage, 'remote')
    dist = os.path.join(ui_dir, 'dist')
    shutil.copytree(dist, remote_dst)
    for name in ('routes.json', 'menus.json', 'slots.json'):
        source = os.path.join(ui_dir, name)
        target = os.path.join(ui_stage, name)
        if os.path.exists(source):
            shutil.copy(source, target)
    locale_src = os.path.join(ui_dir, 'locale')
    shutil.copytree(locale_src, os.path.join(ui_stage, 'locale'))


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
    ui_help = 'zstack_ui.tgz of each release the plugin is for; the texts ui/terms.json words anew are looked up there'
    b = sub.add_parser('build')
    b.add_argument('--plugin-dir', required=True)
    b.add_argument('--ui-dir')
    b.add_argument('--out', required=True)
    b.add_argument('--platform-war', action='append', required=True,
                   help='the unpacked war of a platform build the plugin is for, once for each build')
    b.add_argument('--key', help='private key to sign the package with; unsigned without it')
    b.add_argument('--mvn-args', default='', help='more arguments of mvn, e.g. "-o -Dmaven.repo.local=DIR"')
    b.add_argument('--ui', nargs='+', default=[], help=ui_help)
    c = sub.add_parser('check')
    c.add_argument('--plugin-dir', required=True)
    c.add_argument('--ui-dir')
    c.add_argument('--platform-war', action='append', required=True,
                   help='the unpacked war of a platform build the plugin is for, once for each build')
    c.add_argument('--jdeps-output', help='use this jdeps -verbose:class output instead of running jdeps, one war only')
    c.add_argument('--ui', nargs='+', default=[], help=ui_help)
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
    m = sub.add_parser('gen-metric-catalog', help='platform metrics and labels, checked as an additive contract')
    m.add_argument('--platform-lib', required=True, help="a platform war's WEB-INF/lib")
    m.add_argument('--out', help='file to write the catalog to; stdout without it')
    m.add_argument('--baseline', help='the catalog of an earlier release, whose metrics and labels must remain')
    u = sub.add_parser('gen-ui-exports', help="what the shared modules of shipped UI releases export, for one contract")
    u.add_argument('--contract', required=True, help='the contract these releases ship, X.Y')
    u.add_argument('--ui', required=True, nargs='+', help='zstack_ui.tgz of each release; only what all export is listed')
    u.add_argument('--out', default=UI_EXPORTS, help='the list to update')
    args = parser.parse_args()

    if args.command == 'gen-ui-exports':
        try:
            modules = shell_exports(args.ui)
        except (IOError, OSError, ValueError) as e:
            parser.error(str(e))
        write_ui_exports(args.out, args.contract, modules)
        return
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
    if args.command == 'gen-metric-catalog':
        try:
            text = metric_catalog_text(args.platform_lib)
            if args.baseline:
                with open(args.baseline, 'r') as f:
                    problems = metric_catalog_problems(f.read(), text)
                if problems:
                    for problem in problems:
                        print(problem, file=sys.stderr)
                    sys.exit(1)
        except (IOError, OSError, ValueError) as e:
            parser.error(str(e))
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
        has_pom = os.path.exists(os.path.join(args.plugin_dir, 'pom.xml'))
        if has_pom:
            subprocess.check_call(['mvn', '-B', '-q'] + shlex.split(args.mvn_args) + ['clean', 'package'], cwd=args.plugin_dir)
        elif not args.ui_dir:
            # A native UI control has neither a Java build nor a remote UI to compile.
            with open(os.path.join(args.plugin_dir, DESCRIPTOR)) as fd:
                ui = (yaml.safe_load(fd) or {}).get('ui')
            if ui != {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}:
                parser.error('a plugin project without pom.xml requires --ui-dir')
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
            problems = check(stage, platforms, dict((b, jdeps) for b in platforms) if jdeps else None)
            texts = {} if problems else package_texts(stage)
            try:
                for release in args.ui if texts else ():
                    rules = installer_rules(args.platform_war[0])
                    problems += ['%s (%s)' % (r, release) for r in rules.ui_text_reasons(texts, release_texts(rules, release))]
            except (OSError, ValueError, tarfile.TarError) as e:
                parser.error(str(e))
            if texts and not args.ui:
                print('ui/terms.json: text keys not checked, --ui names the zstack_ui.tgz they are for')
            for path in sorted(glob.glob(os.path.join(stage, 'db', '*.sql'))):
                with open(path) as f:
                    for text in non_idempotent_statements(f.read()):
                        print('db/%s: may fail when it runs again after a stop half way (a script that was delivered must '
                              'stay as it is): %s' % (os.path.basename(path), text))
            for problem in problems:
                print(problem)
            if problems or args.command == 'check':
                sys.exit(1 if problems else 0)
        package = pack(stage, args.out)
        if args.command == 'build' and args.key:
            sign(package, args.key)
        print(package)
    finally:
        shutil.rmtree(tmp)


if __name__ == '__main__':
    main()
