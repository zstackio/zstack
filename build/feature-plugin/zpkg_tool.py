#!/usr/bin/env python3
"""Build, check, pack and sign ZStack feature plugin packages (.zpkg).

  build --plugin-dir DIR [--ui-dir UI] --out DIR --platform-war WAR... [--key PRIVATE_KEY_PEM] [--mvn-args ARGS] [--ui ZSTACK_UI_TGZ...]
  check --plugin-dir DIR [--ui-dir UI] --platform-war WAR... [--jdeps-output FILE] [--hot-list FILE] [--ui ZSTACK_UI_TGZ...]
  gen-contract-list --platform-lib DIR [--out FILE]
  gen-metric-catalog --platform-lib DIR [--out FILE] [--baseline FILE]
  gen-ui-exports --contract X.Y --ui ZSTACK_UI_TGZ... [--out FILE]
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
import unicodedata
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
            'i18n': 'ui/locale/', 'defaults': 'ui/defaults.json', 'terms': 'ui/terms.json'}
UI_LOCALES = ('zh-CN', 'en-US')
OPTIONAL_UI_LOCALES = ('de-DE', 'fr-FR', 'id-ID', 'ja-JP', 'ko-KR', 'ru-RU', 'th-TH', 'zh-TW')
# The React of the Cloud UI shell; from contract 1.6 the shell shares it with remotes, which carry no copy of it.
UI_REACT = '19.3.1'
UI_REACT_MODULES = ('react', 'react/jsx-runtime', 'react-dom')
# The names the shared @zstack modules of the shipped UI releases export, by contract (gen-ui-exports).
UI_EXPORTS = os.path.join(HERE, 'ui-exports.txt')
# A bundled React 18 (its JSX runtime or React itself) reaches its owner through internals React 19 removed, so it
# fails when the shell's React 19 is shared to it. React 19 code may name the first one only, as a fallback.
REACT18_MARKERS = (b'__SECRET_INTERNALS_DO_NOT_USE_OR_YOU_WILL_BE_FIRED', b'ReactCurrentOwner')

# the page slots of the platform itself; a module package adds those its module declares (provides.uiSlots)
# Block targets belong to the host. Module packages cannot add replacement surfaces.
REPLACE_BLOCKS = ('L2Create.nicPicker', 'PerformanceAnalysis.exportFilters', 'Directory.siblingOrder')
UI_HIDEABLE_ACTIONS = {'L3Network': {'set.share.mode', 'cancel.share', 'share', 'revoke'}}
# Minimum Cloud toolkit version for each new extension point, independent of the node contract.
UI_TOOLKIT_SLOTS = {
    ('detail.field', 'BackupJob'): '1.6.1',
    ('form.field', 'CreateL2Network'): '1.6.1',
    ('form.field', 'CloneVmInstance'): '1.6.1',
}
# The toolkit that knows the entry forms of contract 1.8; an older page leaves out what it does not know.
UI_TOOLKIT_18 = '1.8.0'
# The creation forms contract 1.8 opened to the fields of plugins.
UI_CREATE_FORMS_18 = (
    'CreateVolume', 'CreateImage', 'CreateHost', 'CreateCluster', 'CreateFlatNetwork', 'CreateVpcNetwork', 'CreateVip',
    'CreateEip', 'CreateSecurityGroup', 'CreateLoadBalancer', 'CreateListener', 'CreateBackupJob',
    'CreateInstanceOffering', 'CreateDiskOffering')
UI_SLOTS = (('detail.tab', 'Host'), ('detail.tab', 'VmInstance'), ('detail.tab', 'IAM2Project'),
            ('list.column', 'SecurityGroupRule'), ('list.column', 'Host.VmInstance'), ('list.column', 'VmInstance'),
            ('list.column', 'Volume'), ('detail.field', 'VmInstance'),
            ('form.field', 'ResizeRootVolume'), ('form.field', 'ResizeDataVolume'),
            ('form.field', 'CreateVmInstance'), ('form.field', 'CreatePrimaryStorage'),
            ('form.variant', 'CreatePrimaryStorage'), ('detail.field', 'Cluster'), ('dashboard.card', 'Dashboard'),
            ('dashboard.card', 'Tenant'),
            ('list.toolbar', 'LocalBackupStorage'), ('list.toolbar', 'Snapshot'), ('list.toolbar', 'Host'), ('list.toolbar', 'Vip'),
            ('list.toolbar', 'PublicNetwork'), ('list.toolbar', 'BackupJob'), ('list.toolbar', 'VmInstance'),
            ('list.action', 'VmInstance'), ('search.resource', 'GlobalSearch'),
            ('wizard.step', 'CreateVmInstance'), ('wizard.step', 'CreatePrimaryStorage'),
            ('console.action', 'VmInstance'), ('globalConfig.field', 'VmInstance'), ('list.filter', 'VmInstance'),
            ('action.hide', 'L3Network'),
            *UI_TOOLKIT_SLOTS,
            *(('form.field', name) for name in UI_CREATE_FORMS_18),
            *(('replace.block', name) for name in REPLACE_BLOCKS))
SLOT_KINDS = ('detail.tab', 'list.column', 'detail.field', 'form.field', 'dashboard.card')
# Whose part may declare that it calls no interface of the plugin ("requiredApis": []), from contract 1.8.
UI_OPEN_KINDS = SLOT_KINDS + ('console.action', 'list.toolbar', 'list.action', 'list.filter')
UI_TOOLKIT = '@zstack/design-biz-cloud/feature-plugin-v1'
# How the platform's own pages ask the page server, and what the toolkit has in its place.
UI_INNER_MODULES = {'@apollo/client': 'gql, useFeaturePluginListQuery or useFeaturePluginListRead',
                    '@zstack/gql-cloud': 'useFeaturePluginListRead or useFeaturePluginAccount'}
# When a slot calls no interface of its plugin, its remote takes all of the toolkit but what calls that interface, and
# what runs operations of the platform only beside platformActions. A remote of contract 1.7 takes nothing but what
# only shows something.
UI_OWN_API_EXPORTS = frozenset(('FeaturePluginResourceFilter', 'useFeaturePluginQuery', 'useFeaturePluginRead'))
UI_OPERATION_EXPORTS = frozenset(('useFeaturePluginAction', 'useFeaturePluginImageUpload'))
UI_DISPLAY_EXPORTS = frozenset(('Alert', 'DetailLink', 'FeaturePluginStack', 'FeaturePluginText', 'HelperDoc', 'InlineStatus',
                                'Label', 'Link', 'Loader', 'Progress', 'Spin', 'Text'))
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
LONG_JOB_FOR = 'Lorg/zstack/header/longjob/LongJobFor;'
RESOURCE_VO = 'org.zstack.header.vo.ResourceVO'
OWNED_BY_ACCOUNT = 'org.zstack.header.identity.OwnedByAccount'
PROGRESS_SERVICE = 'org.zstack.core.progress.ProgressReportService'
# the collections of java.util a collection valueOf of an inventory takes and gives
COLLECTION_TYPES = frozenset('Ljava/util/%s;' % t for t in (
    'Collection', 'List', 'Set', 'SortedSet', 'NavigableSet', 'Queue', 'Deque', 'ArrayList', 'LinkedList', 'Vector',
    'HashSet', 'LinkedHashSet', 'TreeSet', 'ArrayDeque'))
# the upgrade gate holds and the UI channel lets through only writes under /<plugin id>/
WRITE_METHODS = ('POST', 'PUT', 'PATCH', 'DELETE')
# what the platform registers only when it starts, a plugin using it is laid into the war before a start (R):
# by super class or interface ...
STARTUP_ONLY_SUPERS = {'org.zstack.header.query.APIQueryMessage': 'query API',
                         RESOURCE_VO: 'resource',
                         'org.zstack.zwatch.namespace.AbstractNamespace': 'zwatch namespace',
                         'org.zstack.zwatch.datatype.Namespace': 'zwatch namespace'}
# ... and by annotation
STARTUP_ONLY_ANNOTATIONS = {'Lorg/zstack/header/search/Inventory;': 'inventory',
                              LONG_JOB_FOR: 'long job',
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
# Contract plugins start with admin-only RBAC. Contract 1.5 adds only exact tenant API classes and named
# pre-defined role declarations; unrelated RBAC APIs and overloads remain outside the package contract.
RBAC_PACKAGE = 'org.zstack.header.identity.rbac.'
# requires.contract of a plugin in contract mode, matched as a whole and with ASCII digits only; zstack-ctl's
# feature_plugin checks the same form
CONTRACT_SPEC = re.compile(r'^>=([0-9]+)\.([0-9]+)$')
_RBAC_TYPE = re.compile(r'org/zstack/header/identity/rbac/[\w$/]+')
# types a plugin class may name; RBAC itself only as the outer class of PermissionBuilder (javac's InnerClasses)
RBAC_ALLOWED_TYPES = tuple(RBAC_PACKAGE + t for t in ('RBACDescription', 'RBAC', 'RBAC$PermissionBuilder',
                                                      'RBAC$Permission'))
# Exact JVM descriptors keep a same-named overload from widening the package contract. The 1.5 additions below
# are gated separately; older contracts retain only the admin-only permission builder.
RBAC_CLASS = RBAC_PACKAGE + 'RBAC'
RBAC_PERMISSION_BUILDER = RBAC_CLASS + '$PermissionBuilder'
RBAC_DESCRIPTION = RBAC_PACKAGE + 'RBACDescription'
RBAC_ROLE_BUILDER = RBAC_PACKAGE + 'RBAC$RoleBuilder'
RBAC_ROLE = RBAC_PACKAGE + 'RBAC$Role'
RBAC_CLASS_DESC = RBAC_CLASS.replace('.', '/')
RBAC_PERMISSION_BUILDER_DESC = RBAC_PERMISSION_BUILDER.replace('.', '/')
RBAC_ROLE_BUILDER_DESC = RBAC_ROLE_BUILDER.replace('.', '/')
RBAC_ADMIN_MEMBERS = {
    (RBAC_PERMISSION_BUILDER, 'name', '(Ljava/lang/String;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_PERMISSION_BUILDER, 'adminOnlyAPIs', '([Ljava/lang/String;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_PERMISSION_BUILDER, 'adminOnlyAPIs', '([Ljava/lang/Class;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_PERMISSION_BUILDER, 'build', '()L%s$Permission;' % RBAC_CLASS_DESC),
    (RBAC_DESCRIPTION, 'permissionBuilder', '()L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_DESCRIPTION, 'permissions', '()V'),
    (RBAC_DESCRIPTION, 'contributeToRoles', '()V'),
    (RBAC_DESCRIPTION, 'roles', '()V'),
    (RBAC_DESCRIPTION, 'globalReadableResources', '()V'),
}
RBAC_ROLE_MEMBERS_V15 = {
    (RBAC_PERMISSION_BUILDER, 'normalAPIs', '([Ljava/lang/Class;)L%s;' % RBAC_PERMISSION_BUILDER_DESC),
    (RBAC_DESCRIPTION, 'roleBuilder', '()L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'name', '(Ljava/lang/String;)L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'uuid', '(Ljava/lang/String;)L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'permissionsByName', '([Ljava/lang/String;)L%s;' % RBAC_ROLE_BUILDER_DESC),
    (RBAC_ROLE_BUILDER, 'build', '()V'),
}
RBAC_ALLOWED_MEMBERS = RBAC_ADMIN_MEMBERS | {
    # a no-argument constructor grants nothing by itself; unsafe RBAC subclasses are refused separately
    (t, '<init>', '()V') for t in RBAC_ALLOWED_TYPES if t != RBAC_DESCRIPTION
}
# the only type of the package a plugin class may extend or implement
RBAC_ALLOWED_SUPER = RBAC_PACKAGE + 'RBACDescription'
# A plugin in contract mode may reference the platform classes of contract_classes() and the services and extension
# interfaces this file lists by hand; a reference to any other platform class is refused.
CONTRACT_SERVICES = os.path.join(HERE, 'contract-services.txt')
METRIC_CATALOG_BASELINE = os.path.join(HERE, 'metric-catalog-v1.5.txt')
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
# what would make a plugin R is a problem in contract mode
CONTRACT_REASONS = {'startup-reference': 'contract-reference', 'startup-registration': 'contract-startup-registration'}
ADDON_RESOURCE_USAGE = 'org.zstack.header.plugin.contract.AddonResourceUsage'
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
    problems = set('missing-class: %s' % with_replacement(c) for c in used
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


def plugin_classes(stage, mn_supers=None, jobs=None, mn_flags=None):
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
                            if mn_flags is not None:
                                mn_flags[name] = access_flags(data)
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
    # through the plugin's own classes; extending a platform class off the hot list is a startup reference already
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


def activation_reasons(references, classes, hot, generated=frozenset(), exact_only=frozenset(), contract=False,
                       contract_15=False, resources=frozenset()):
    """Why a plugin has to start with the platform (R); none means it can be hot loaded (H).
    hot: (allow, deny) of the hot load list; generated: classes listed besides its allow patterns (contract mode),
    the deny patterns take them off as well; exact_only: classes only an allow line without '*' admits; contract:
    whether the plugin is in contract mode, whose LOAD_TIME_ANNOTATIONS and LOAD_TIME_SUPERS the platform registers
    at load."""
    allow, deny = hot
    startup_only = dict((a, k) for a, k in STARTUP_ONLY_ANNOTATIONS.items()
                        if not (contract and (a in LOAD_TIME_ANNOTATIONS or contract_15 and a == LONG_JOB_FOR)))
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
        if kind == 'resource' and contract and contract_15 and name in resources:
            continue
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


def host_targets(desc):
    """None keeps arch-only packages on the existing architecture check. Never expand a cross product."""
    scope = desc.get('applicability', {})
    if not isinstance(scope, dict):
        raise ValueError('applicability must be a mapping')
    if 'hosts' not in scope and 'hostOs' not in scope:
        return None
    spec = contract_spec((desc.get('requires') or {}).get('contract'))
    if not spec or spec.group(1) != '1' or int(spec.group(2)) < 6:
        raise ValueError('host applicability requires contract >=1.6')
    if set(scope) != {'hosts'}:
        raise ValueError('use applicability.hosts alone, one entry such as ky10sp3.2403-x86_64 for each target')
    targets = scope['hosts']
    if (not isinstance(targets, list) or not targets or
            any(not isinstance(t, str) or not re.fullmatch(r'[a-z0-9][a-z0-9._]*-[a-z0-9][a-z0-9_]*', t)
                for t in targets) or len(set(targets)) != len(targets)):
        raise ValueError('applicability.hosts must contain unique release-architecture pairs')
    return set(targets)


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


def non_admin_permissions(stage, desc=None, adoption=None):
    """What a plugin uses of the RBAC package beyond an admin-only declaration. Types are read from every name and
    descriptor of the constant pool: class constants, casts and instanceof, member and generic signatures, and the
    annotations on the class, its fields and methods (as STARTUP_ONLY_ANNOTATIONS are)."""
    found, hierarchy = set(), {}
    contract = contract_spec(((desc or {}).get('requires') or {}).get('contract'))
    contract_version = tuple(map(int, contract.groups())) if contract else (0, 0)
    allowed_members = RBAC_ALLOWED_MEMBERS | (RBAC_ROLE_MEMBERS_V15 if contract_version[0] == 1 and contract_version[1] >= 5 else set())
    if (adoption or {}).get('role', {}).get('targetResources'):
        allowed_members = allowed_members | {
            (RBAC_PERMISSION_BUILDER, 'targetResources', '([Ljava/lang/Class;)L%s;' % RBAC_PERMISSION_BUILDER_DESC)}
    allowed_types = RBAC_ALLOWED_TYPES + ((RBAC_ROLE_BUILDER, RBAC_ROLE) if contract_version[0] == 1 and contract_version[1] >= 5 else ())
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
                                if t not in allowed_types:
                                    found.add('contract-non-admin-permission: %s uses %s' % (name, t))
                        for _, owner, member, descriptor in member_references(data):
                            if owner == PROGRESS_SERVICE and (member != 'reportProgress' or descriptor not in
                                    ('(Ljava/lang/String;)V', '(Ljava/lang/String;[Ljava/lang/Object;)V')):
                                found.add('contract-progress: %s uses %s.%s' % (name, owner, member))
                            # a member of a type that is refused already is not listed again
                            if owner in allowed_types and (owner, member, descriptor) not in allowed_members:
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


def error_codes(root):
    codes = set()
    for path in glob.glob(os.path.join(root, 'classes', 'i18n', 'globalErrorCodeMapping', '*.json')):
        with open(path, encoding='utf-8') as f:
            codes.update(json.load(f))
    return codes


def contract_19_problems(stage, contract, wars):
    """What the files of the management node part use of contract 1.9 when the package requires an earlier one."""
    if contract >= (1, 9):
        return []
    beans = {bean.get('id') or bean.get('name') for path in glob.glob(
        os.path.join(stage, 'classes', 'pluginSpringConfigXml', '**', '*.xml'), recursive=True)
        for bean in ET.parse(path).iter() if bean.tag.split('}')[-1] == 'bean'}
    used = ['check ' + name for name in CHECKS_1_9 if name in beans]
    used += ['operation check ' + name for name in OPERATIONS_1_9 if name in beans]
    used += sorted('guestOs/' + os.path.basename(p) for p in glob.glob(os.path.join(stage, 'classes', 'guestOs', '*.xml')))
    codes = error_codes(stage)
    if codes:
        platform = set().union(*(error_codes(os.path.join(war, 'WEB-INF')) for war in wars))
        used += ['the text of ' + code for code in sorted(codes & platform)]
    return ['%s requires contract >=1.9' % name for name in used]


ADOPTION_BASELINE = 'db/V1__adopted_baseline.sql'


def adoption_migrations(desc, tables, files, read):
    """Keep the platform tables and history together. Only additive changes on catalogued tables are supported."""
    lifecycle = desc.get('lifecycle') or {}
    if not tables or lifecycle.get('cleanup'):
        return ['adoption requires the tables of the module and no lifecycle.cleanup']
    if ADOPTION_BASELINE not in files or len(set(files)) != len(files):
        return ['adoption requires a unique %s' % ADOPTION_BASELINE]
    for path in files:
        try:
            text = read(path).decode('utf-8')
        except UnicodeDecodeError:
            return ['invalid adoption migration encoding: %s' % path]
        if path == ADOPTION_BASELINE:
            comments = re.sub(r'--[ \t][^\r\n]*|#[^\r\n]*|/\*(?![!]|[Mm]!).*?\*/', ' ', text, flags=re.S)
            if not text.strip() or comments.strip():
                return ['%s must contain only comments' % path]
            continue
        if not re.fullmatch(r'db/V(?:[2-9]|[1-9]\d+)(?:[._]\d+)*__[^/]+\.sql', path):
            return ['adoption migrations after the baseline must start at V2: %s' % path]
        # No executable comments, table creation, data changes, or other DDL hidden in a second clause.
        for sql in text.split(';'):
            if not sql.strip():
                continue
            name = r'(?:[A-Za-z][A-Za-z0-9_]*|`[A-Za-z][A-Za-z0-9_]*`)'
            add = re.fullmatch(r'\s*ALTER\s+TABLE\s+(%s)\s+ADD\s+(?:COLUMN\s+)?(%s)\s+'
                               r'(INT|BIGINT|TEXT|DATETIME|VARCHAR\(\d+\))(?:\s+NULL)?\s*' % (name, name), sql, re.I)
            index = re.fullmatch(r'\s*CREATE\s+INDEX\s+%s\s+ON\s+(%s)\s*\(\s*%s(?:\s*,\s*%s)*\s*\)\s*'
                                 % (name, name, name, name), sql, re.I)
            if not (add or index) or (add or index).group(1).strip('`') not in tables:
                return ['only nullable columns and indexes on adopted tables are supported: %s' % path]
    return []


def adopted_module(desc, platforms, signing_key=None):
    if 'adopts' not in desc:
        return {}
    spec = contract_spec((desc.get('requires') or {}).get('contract'))
    jars = (desc.get('mn') or {}).get('jars')
    if (not spec or int(spec.group(1)) != 1 or int(spec.group(2)) < 5 or 'module' in desc or
            desc.get('activation', 'H') != 'H' or not isinstance(jars, list) or not jars or
            not isinstance(desc['adopts'], str) or not desc['adopts']):
        raise ValueError('adopts requires a hot management node plugin with contract >=1.5')
    selected = None
    for war in platforms.values():
        folder = os.path.join(war, 'WEB-INF', 'classes')
        try:
            with open(os.path.join(folder, 'adoptableModules.yaml')) as fd:
                module = yaml.safe_load(fd)[desc['adopts']]
            if (module['id'] != desc['id'] or not re.fullmatch(r'[a-zA-Z0-9_-]+[.]pem', module['publisherKey'])
                    or (selected is not None and module != selected)):
                raise KeyError()
        except (OSError, KeyError, TypeError, yaml.YAMLError):
            raise ValueError('plugin is not authorized to adopt module %s' % desc['adopts'])
        if signing_key is not None:
            public = os.path.join(folder, 'featurePluginKeys', module['publisherKey'])
            try:
                if not signing_key or subprocess.check_output(
                        ['openssl', 'pkey', '-in', signing_key, '-pubout', '-outform', 'DER']) != subprocess.check_output(
                        ['openssl', 'pkey', '-pubin', '-in', public, '-outform', 'DER']):
                    raise ValueError('module adoption requires the platform signature')
            except (OSError, subprocess.CalledProcessError):
                raise ValueError('module adoption requires the platform signature')
        selected = module
    if not selected:
        raise ValueError('module adoption requires a platform catalog')
    return selected


VROUTER_GUEST_OS_TYPES = ('VyOS 1.2.0', 'openEuler 22.03')


ROUTER_CONTRACT_MINOR = 7
VROUTER_FIELDS = {'binary', 'guestOsTypes', 'runOn', 'limits', 'permissions', 'fillIns'}
# the ceilings of a program's resources, as zvr enforces them
VROUTER_LIMITS = {'memoryMiB': 128, 'cpuPercent': 20, 'pids': 64, 'dataMiB': 256}
VROUTER_PERMISSIONS = ('kernel-log', 'network')
VROUTER_FILL_INS = ('haproxy', 'firewall', 'dnsmasq')
# a router receives one cut in one command; zvr refuses more. The manifest and signature the cut adds get 1 MiB.
ROUTER_CUT_LIMIT = 16 * 1024 * 1024
ROUTER_CUT_HEADROOM = 1024 * 1024
# zvr reads plugin.yaml and the signed manifest of a cut up to 1 MiB each
ROUTER_METADATA_LIMIT = 1024 * 1024


def _valid_router_list(values, allowed):
    return (isinstance(values, list) and bool(values) and len(values) == len(set(map(str, values)))
            and all(isinstance(v, str) and v in allowed for v in values))


def valid_vrouter(router):
    """The router part as zvr's runtime takes it: a program or fill-ins, with fields from fixed lists and ceilings;
    the same rules as zstack-ctl."""
    if not isinstance(router, dict) or set(router) - VROUTER_FIELDS:
        return False
    if 'binary' in router and router['binary'] != 'agent/vrouter/{arch}/plugin':
        return False
    if 'binary' not in router and 'fillIns' not in router:
        return False
    if 'guestOsTypes' in router and not _valid_router_list(router['guestOsTypes'], VROUTER_GUEST_OS_TYPES):
        return False
    if 'runOn' in router and router['runOn'] not in ('both', 'master'):
        return False
    limits = router.get('limits', {})
    if not isinstance(limits, dict) or any(k not in VROUTER_LIMITS or type(v) is not int or not 1 <= v <= VROUTER_LIMITS[k]
                                           for k, v in limits.items()):
        return False
    if 'permissions' in router and not _valid_router_list(router['permissions'], VROUTER_PERMISSIONS):
        return False
    if 'fillIns' in router and not _valid_router_list(router['fillIns'], VROUTER_FILL_INS):
        return False
    return True


def router_cut_size(stage, arch):
    """The compressed size of a router cut without its manifest and signature: plugin.yaml and the program."""
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode='w:gz') as tar:
        tar.add(os.path.join(stage, DESCRIPTOR), arcname=DESCRIPTOR)
        tar.add(os.path.join(stage, 'agent', 'vrouter', arch, 'plugin'), arcname='agent/vrouter/%s/plugin' % arch)
    return len(out.getvalue())


VROUTER_MACHINES = {'x86_64': 62, 'aarch64': 183, 'loongarch64': 258}


def vrouter_elf_machine(stream):
    header = stream.read(64)
    if (len(header) != 64 or header[:7] != b'\x7fELF\x02\x01\x01'
            or int.from_bytes(header[16:18], 'little') not in (2, 3)
            or int.from_bytes(header[52:54], 'little') != 64):
        return None
    return int.from_bytes(header[18:20], 'little')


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
    license_spec = desc.get('license')
    if license_spec is not None and (not isinstance(license_spec, dict) or (
            'addon' in license_spec and (not isinstance(license_spec['addon'], str) or not license_spec['addon'].strip()))):
        problems.append('license.addon must be a non-empty string')
    # zstack-ctl refuses any other sign (VERSION_PATTERN)
    if not re.match(r'^[0-9A-Za-z.\-]+$', str(desc.get('version'))):
        problems.append('version: %s: only letters, digits, dots and hyphens' % desc.get('version'))
    try:
        host_targets(desc)
    except ValueError as e:
        problems.append(str(e))
    try:
        adoption = adopted_module(desc, platforms)
        if adoption:
            migrations = [os.path.relpath(f, stage) for f in
                          glob.glob(os.path.join(stage, 'db', '**', '*.sql'), recursive=True)]

            def read_migration(path):
                with open(os.path.join(stage, path), 'rb') as fd:
                    return fd.read()
            problems += adoption_migrations(desc, adoption.get('tables'), migrations, read_migration)
    except ValueError as e:
        problems.append(str(e))
        adoption = {}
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

    mn_supers, jobs, mn_flags = {}, {}, {}
    classes = sorted(plugin_classes(stage, mn_supers, jobs, mn_flags))
    spec = contract_spec(requires.get('contract'))
    contract_version = tuple(map(int, spec.groups())) if spec else (0, 0)
    contract_15 = bool(spec and int(spec.group(1)) == 1 and int(spec.group(2)) >= 5)
    contract_16 = bool(spec and int(spec.group(1)) == 1 and int(spec.group(2)) >= 6)
    has_addon_resource_usage = any(
        _unsupported_kind(name, mn_supers, {ADDON_RESOURCE_USAGE: 'add-on resource usage provider'})
        for name in mn_supers)
    if has_addon_resource_usage:
        addon = license_spec.get('addon') if isinstance(license_spec, dict) else None
        if not isinstance(addon, str) or not addon.strip():
            problems.append('AddonResourceUsage requires a non-empty license.addon')
        if not contract_16:
            problems.append('AddonResourceUsage requires contract >=1.6')
    mn = desc.get('mn') or {}
    problems += ['%s in mn.%s is not in the package' % (name, key) for key in ('jars', 'config')
                 for name in mn.get(key) or [] if not os.path.isfile(os.path.join(stage, name))]
    if 'longJobs' in mn and not contract_15:
        problems.append('mn.longJobs requires contract >=1.5')
    if 'gc' in mn and not contract_15:
        problems.append('mn.gc requires contract >=1.5')
    if 'gc' in mn:
        gc_names = mn.get('gc')
        own_gc = []
        roots = {'org.zstack.core.gc.GarbageCollector': 'garbage collector',
                 'org.zstack.core.gc.EventBasedGarbageCollector': 'garbage collector',
                 'org.zstack.core.gc.TimeBasedGarbageCollector': 'garbage collector',
                 'org.zstack.core.gc.CycleBasedGarbageCollector': 'garbage collector'}
        if not isinstance(gc_names, list) or not gc_names or any(not isinstance(n, str) for n in gc_names) \
                or len(set(gc_names)) != len(gc_names):
            problems.append('mn.gc must be a non-empty list of unique plugin GarbageCollector class names')
        else:
            prefix = 'org.zstack.plugin.' + desc['id'].replace('-', '') + '.'
            own_names = {name for name, _, _, _ in classes}
            for name in gc_names:
                if (not name.startswith(prefix) or '$' in name or len(name) > 512
                        or name not in mn_supers or name not in own_names
                        or mn_flags.get(name, 0) & (0x0200 | 0x0400)
                        or not _unsupported_kind(name, mn_supers, roots)):
                    problems.append('invalid plugin mn.gc class: %s' % name)
                else:
                    own_gc.append(name)
    resources = {name for name, strings, supers, _ in classes
                 if ENTITY in strings and supers and supers[0] == RESOURCE_VO and name in mn_supers
                 and name in (mn.get('entities') or [])}
    if contract_15:
        # what the load refuses too, in its words
        owned, stored = [{name for name in mn.get('entities') or [] if _unsupported_kind(name, mn_supers, {kind: kind})}
                         for kind in (OWNED_BY_ACCOUNT, RESOURCE_VO)]
        problems += ['a plugin entity that implements OwnedByAccount must extend ResourceVO, the platform keeps an owner'
                     ' for resources only: %s' % name for name in sorted(owned - stored)]
        opens = any('normalAPIs' in strings and RBAC_PERMISSION_BUILDER_DESC in strings for _, strings, _, _ in classes)
        if resources and opens and not adoption and (contract_version < (1, 8) or resources - owned):
            problems.append('the package opens APIs to projects and stores resources (%s): declare all its APIs in'
                            ' adminOnlyAPIs, or require contract >=1.8 and let every one of these resources implement'
                            ' OwnedByAccount' % ', '.join(sorted(name.rsplit('.', 1)[-1] for name in resources)))
    if contract_15 and ('longJobs' in mn or jobs):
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
    if contract_mode(desc):
        floor = tuple(map(int, spec.groups())) if spec else (0, 0)
        hot = load_allowlist(CONTRACT_SERVICES, floor)
    else:
        hot = load_allowlist(hot_list)
    reasons = set()
    api_platform_libs = []
    tmp = tempfile.mkdtemp()
    try:
        for build, war in sorted(platforms.items()):
            platform_lib = os.path.join(war, 'WEB-INF', 'lib')
            if module_packages:
                platform_lib = module_lib(platform_lib, module_packages, tmp)
            api_platform_libs.append(platform_lib)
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
                generated.update(adoption.get('compatibilityClasses', []))
                # a nested class with a line of its own is open without its outer class
                references -= {c for c in {n.split('$')[0] for n in references if '$' in n and n in hot[0]}
                               if not any(uses_class(data, c) for data in class_files(stage))}
            reasons.update(activation_reasons(references, classes, hot, generated, exact_only, contract_mode(desc),
                                              contract_15, resources))
            if contract_15 and jobs:
                apis = plugin_api_message_classes(mn_supers, [platform_lib])
                problems += ['long job target is not a plugin API: %s' % api
                             for api in sorted(set(jobs.values()) - apis)]
            mark = '[%s] ' % build if len(platforms) > 1 else ''
            problems += [mark + p for p in platform_problems(stage, classes, platform_lib)]
            if any(fields.get('category') == desc['id'] for _, fields in config_entries(os.path.join(war, 'WEB-INF'))):
                problems.append(mark + 'platform-config-category: %s' % desc['id'])
    finally:
        shutil.rmtree(tmp)
    reasons = sorted(reasons)
    if contract_mode(desc):
        # no contract plugin takes effect with a restart: what would make it R is refused
        problems += ['%s: %s' % (CONTRACT_REASONS[k], with_replacement(rest))
                     for k, rest in (r.split(': ', 1) for r in reasons)]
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
                             if p != '/' + desc['id'] and not p.startswith('/%s/' % desc['id'])
                             and p not in adoption.get('writePaths', [])]
        for s in strings:
            if (ERROR_CODE.match(s) and not s.startswith(prefix)
                    and not (adoption.get('errorPrefix') and s.startswith(adoption['errorPrefix']))):
                problems.append('error-code-prefix: %s' % s)
        if ENTITY in strings and name not in entities:
            problems.append('undeclared-entity: %s' % name)
    if contract_mode(desc):
        problems += non_admin_permissions(stage, desc, adoption) + inventory_problems(stage)
        problems += contract_19_problems(stage, contract_version, platforms.values())

    for path, fields in config_entries(stage):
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
    if isinstance(lifecycle, dict) and 'inUse' in lifecycle:
        problems.append('lifecycle.inUse is no longer supported, declare lifecycle.inUseQueries')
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
    # an adoption changes the tables of its module, adoption_migrations() checks how
    problems += [] if 'adopts' in desc else foreign_changes(stage)

    if 'vrouter' in desc or os.path.isdir(os.path.join(stage, 'agent', 'vrouter')):
        programs = [n for n in package_files(stage) if n.startswith('agent/vrouter/')]
        router = desc.get('vrouter')
        binary = isinstance(router, dict) and 'binary' in router
        files = package_files(stage)
        # the manifest pack() writes: one line per file
        manifest = sum(len('%s  %s\n' % ('0' * 64, n)) for n in files)
        if os.path.getsize(os.path.join(stage, DESCRIPTOR)) > ROUTER_METADATA_LIMIT or manifest > ROUTER_METADATA_LIMIT:
            problems.append('a router takes plugin.yaml and the manifest of at most 1 MiB each: the package has %d '
                            'files' % len(files))
        if (not spec or int(spec.group(1)) != 1 or int(spec.group(2)) < ROUTER_CONTRACT_MINOR or activation != 'H'
                or desc.get('activation', 'H') != 'H' or not valid_vrouter(router) or bool(programs) != binary):
            problems.append('vrouter requires a hot contract >=1.%d plugin with agent/vrouter/{arch}/plugin for a '
                            'declared binary, or fill-ins only' % ROUTER_CONTRACT_MINOR)
        for name in programs:
            path = os.path.join(stage, name)
            if (not re.fullmatch(r'agent/vrouter/[^/]+/plugin', name) or os.path.islink(path)
                    or not os.path.isfile(path) or not os.stat(path).st_mode & 0o100):
                problems.append('invalid vrouter executable: %s' % name)
                continue
            with open(path, 'rb') as stream:
                arch = name.split('/')[2]
                if arch not in VROUTER_MACHINES or vrouter_elf_machine(stream) != VROUTER_MACHINES[arch]:
                    problems.append('vrouter executable does not match its architecture: %s' % name)
                    continue
            size = router_cut_size(stage, arch)
            if size > ROUTER_CUT_LIMIT - ROUTER_CUT_HEADROOM:
                problems.append('the router part for %s is %.1f MB compressed, over the %d MB a router takes with '
                                'its manifest' % (arch, size / 1024.0 / 1024, (ROUTER_CUT_LIMIT - ROUTER_CUT_HEADROOM) >> 20))
    if 'consoleproxy' in desc or os.path.isdir(os.path.join(stage, 'agent', 'consoleproxy')):
        spec = contract_spec((desc.get('requires') or {}).get('contract'))
        if (not spec or spec.group(1) != '1' or int(spec.group(2)) < 5 or activation != 'H'
                or desc.get('activation', 'H') != 'H' or desc.get('consoleproxy') != {'plugins': 'agent/consoleproxy/'}
                or not any(p.startswith('agent/consoleproxy/') and p.endswith('.py') for p in package_files(stage))):
            problems.append('consoleproxy requires a hot contract >=1.5 plugin with Python under agent/consoleproxy/')
    for f, module in agent_imports(stage):
        allowed = ('zstacklib.utils.plugin', 'zstacklib.utils.jsonobject') if f.startswith('agent/consoleproxy/') else AGENT_ALLOWED_MODULES
        if not _agent_import_allowed(module, allowed):
            problems.append('disallowed-agent-import: %s in %s' % (module, f))
    problems += ['agent-path: %s in %s' % (path, f) for f, path in agent_paths(stage)
                 if not path.startswith('/plugin/%s/' % desc['id'])]
    size = agent_archive_size(stage)
    if size > AGENT_ARCHIVE_LIMIT:
        problems.append('agent-too-large: %.1f MB > 10 MB' % (size / 1024.0 / 1024))
    slots = set()
    for m in modules:
        slots.update((s['slot'], s['resource']) for s in (m.get('provides') or {}).get('uiSlots') or [])
    return problems + ui_problems(stage, desc, slots, api_platform_libs, mn_supers), activation, reasons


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


def non_idempotent_statements(sql):
    """Statements that fail when run again: a migration that stopped half way does, and a module's migration when the
    next platform release brings the same statements in its upgrade script. Tables are created with IF NOT
    EXISTS, columns and indexes added with CALL ADD_COLUMN / CALL CREATE_INDEX (conf/db/upgrade/beforeMigrate.sql)."""
    bad = []
    for text, plain in sql_statements(sql):
        if re.match(r'CREATE\s+TABLE\s+(?!IF\s+NOT\s+EXISTS\b)', plain) or re.match(r'ALTER\s+TABLE\b', plain) \
                or re.match(r'CREATE\s+(UNIQUE\s+)?INDEX\b', plain):
            bad.append(text)
    return bad


# where a statement starts, also in the body of a procedure and after another delimiter, one space between two words.
# zstack-ctl has the same patterns.
START = r'(?:^|\b(?:BEGIN|THEN|ELSE|DO) |(?:\$\$|/ ?/) ?)'
# what changes a table or its rows: the last group is the table, or the list of tables
TABLE_CHANGE = re.compile(
    START + r'(?:ALTER (?:ONLINE |IGNORE )*TABLE|(?:DROP|RENAME) TABLE|TRUNCATE(?: TABLE)?|'
    r'UPDATE(?: LOW_PRIORITY| IGNORE)*|'
    r'(?:INSERT|REPLACE|DELETE)(?: (?:LOW_PRIORITY|HIGH_PRIORITY|DELAYED|QUICK|IGNORE|INTO|FROM))*|'
    r'(?:CREATE|DROP) [^(]*?\b(?:INDEX|TRIGGER) [^(]*? ON) (?:IF EXISTS )?([\w$]+(?: ?[.,] ?[\w$]+)*)', re.I)
# the tables an UPDATE joins to its first one stand between these two words
JOINED_UPDATE = re.compile(START + r'UPDATE (.*?) SET ', re.I)
CREATED_TABLE = re.compile(r'\bCREATE (?:OR REPLACE )?(?:TEMPORARY )?TABLE (?:IF NOT EXISTS )?(?:ZSTACK ?\. ?)?([\w$]+)', re.I)
CREATED_PROCEDURE = re.compile(r'\bCREATE [^(;]*?\bPROCEDURE (?:IF NOT EXISTS )?(?:ZSTACK ?\. ?)?([\w$]+)', re.I)
CALLED = re.compile(START + r"CALL (?:ZSTACK ?\. ?)?([\w$]+(?: ?\. ?[\w$]+)?)(?: ?\( ?'([\w$.]+)')?", re.I)
# the platform's procedures that get the table they change first, see conf/db/upgrade/beforeMigrate.sql. RENAME_TABLE does
# too, but an uninstall could not follow the new name
TABLE_PROCEDURES = ('ADD_COLUMN', 'ADD_CONSTRAINT', 'CREATE_INDEX', 'DELETE_INDEX', 'DROP_COLUMN')


def joined_tables(statement):
    """The tables an UPDATE joins to its first one, without those a subquery in brackets reads."""
    found = []
    for tables in JOINED_UPDATE.findall(statement):
        brackets = 1
        while brackets:
            tables, brackets = re.subn(r'\([^()]*\)', '#', tables)
        found += re.findall(r'(?:, ?|\b(?:STRAIGHT_)?JOIN )([\w$]+(?: ?\. ?[\w$]+)?)', tables, re.I)
    return found


def table_of(name, statement):
    """The table an alias stands for in a DELETE over several tables, as in DELETE t FROM NetTaskVO t JOIN ..., or name."""
    found = re.search(r'\bDELETE .*?(?: FROM| USING| JOIN|,) ?([\w$]+(?: ?\. ?[\w$]+)?) (?:AS )?%s(?![\w$])' % re.escape(name),
                      statement, re.I)
    return found.group(1).replace(' ', '') if found else name


def foreign_changes(stage):
    """The statements of the schema files that change a table none of them creates, or its rows, and those that call a
    procedure none of them creates, but for a TABLE_PROCEDURES one on a table of theirs. zstack-ctl refuses them too: an
    uninstall drops the plugin's tables and would leave such a change."""
    scripts = []
    for path in sorted(glob.glob(os.path.join(stage, 'db', '*.sql'))):
        with open(path) as f:
            scripts += [(os.path.basename(path), text, plain) for text, plain in sql_statements(f.read())]
    created = set(name for _, _, plain in scripts for name in CREATED_TABLE.findall(plain))
    own = set(name for _, _, plain in scripts for name in CREATED_PROCEDURE.findall(plain))
    problems = []
    for name, text, plain in scripts:
        tables = TABLE_CHANGE.findall(plain)
        # the string literals are emptied in plain
        for procedure, table in CALLED.findall(text.upper().replace('`', '').replace('"', "'")) if CALLED.search(plain) else []:
            if procedure in TABLE_PROCEDURES and table:
                tables.append(table)
            elif procedure not in own:
                problems.append('foreign-procedure: %s: %s' % (name, text))
        for names, way in ((tables, ''), (joined_tables(plain), 'an UPDATE may read it only in a subquery in brackets: ')):
            if any(re.sub(r'^ZSTACK\.', '', table_of(table, plain)) not in created
                   for table in ','.join(names).replace(' ', '').split(',') if table):
                problems.append('foreign-table: %s: %s%s' % (name, way, text))
                break
    return problems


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


# The entry forms of contract 1.8. feature_plugin.py of zstack-ctl and zpkg_tool.py hold this part word for word, and
# the lists of page slots above; test_zpkg_tool.py compares them, and the slots with those of the page.
# Forms of an earlier contract and what took their place.
UI_REPLACED_SLOTS = {
    'list.exportColumn': 'list.column with "export": true',
    'list.columnFilter': 'list.column with "filter": true',
    'form.requiredField': 'form.field with "required": true',
    'monitor.widget': 'dashboard.card on Tenant with the module count',
}
# The types contract 1.8 no longer has.
REPLACED_TYPES = dict(('org.zstack.header.plugin.contract.' + former, now) for former, now in (
    ('DeclaredDefault$ByteThresholds', 'DeclaredDefault'), ('DeclaredDefault$KvmAgentMemory', 'DeclaredDefault'),
    ('ListenerBackendPolicy', 'RouterFillIns'), ('LoginResultHook', 'AuditRecordHook'),
    ('NetworkLinkHealthPolicy', 'VmHealthCheck'), ('VmMigrationCheck', 'OperationCheck under the name vm.migrate')))
# From contract 1.8 every list, detail page and heading of settings has a name; this file of the page server says what
# each one takes. UI_SLOTS has the places of these kinds that earlier contracts knew, and all of the other kinds.
UI_PLACES = 'zstack-ui-server/ui-config/plugin-places.json'
# The texts of the platform by language, in the page server's folder of modules: it reads these files itself.
UI_TEXTS = '@zstack/i18n/src/zstack/cloud/locale/%s.json'
# Those of the login page, which everybody can read.
UI_PUBLIC_TEXTS = ('project.login', 'enterprise.management')
UI_NAMED_KINDS = ('list.toolbar', 'list.action', 'list.column', 'list.filter', 'detail.tab', 'detail.field',
                  'globalConfig.field', 'action.hide')
# The kinds that name a thing of the platform at such a place, and where the file has the keys of a place.
UI_PLACE_KEYS = {'action.hide': 'actions', 'list.filter': 'searchKeys', 'list.defaultOrder': 'sortKeys'}
# What a list can do for plugins beside showing them: its plugin columns in the export and as a filter, its rows on a card,
# and to open in the order of a plugin's setting.
UI_LIST_FEATURES = ('export', 'filter', 'count', 'list.defaultOrder')
UI_COUNT_OPERATORS = ('=', '!=', '>', '>=', '<', '<=', 'like', 'not like', 'in', 'not in', 'is null', 'not null')
UI_KEY = r'[a-z][A-Za-z0-9]*'
UI_LANGUAGES = ('zh-CN', 'en-US', 'de-DE', 'fr-FR', 'id-ID', 'ja-JP', 'ko-KR', 'ru-RU', 'th-TH', 'zh-TW')
SETTING_TYPES = ('java.lang.Boolean', 'java.lang.Integer', 'java.lang.Long', 'java.lang.String')
# a setting of the platform whose name ends so holds a secret, as the management node decides it
SECRET_SETTING = re.compile(r'(?:password|secret|token)\Z', re.I)
# The one operation of the platform contracts 1.5 to 1.7 knew: slot, resource and class.
UI_PLATFORM_ACTION_BEFORE_18 = ('detail.field', 'Cluster', 'org.zstack.header.network.l2.APIAttachL2NetworkToClusterMsg')


def ui_own_code(entry):
    """module ./Name is page code of the package; any other one is the key of a thing of the platform or of the
    plugin's server part, which the platform draws."""
    return isinstance(entry.get('module'), str) and entry['module'].startswith('./')


def ui_platform_drawn(entry):
    return entry.get('slot') in ('globalConfig.field', 'list.filter', 'action.hide') or \
        entry.get('slot') in ('console.action', 'list.column', 'dashboard.card') and not ui_own_code(entry)


def ui_server_column(entry):
    """The column of the plugin's server part a list.column shows, None when it is all page code of the package."""
    return entry.get('column') if ui_own_code(entry) else entry.get('module')


def ui_form_of_18(entry):
    """Whether an entry of ui/slots.json has a form that contract 1.8 brought."""
    kind, own = entry.get('slot'), ui_own_code(entry)
    return (kind == 'list.column' and (not own or any(k in entry for k in ('column', 'export', 'filter')))
            or kind == 'form.field' and ('required' in entry or entry.get('resource') in UI_CREATE_FORMS_18)
            or kind == 'dashboard.card' and (not own or 'count' in entry or entry.get('resource') == 'Tenant')
            or kind == 'console.action' and own)


def _ui_condition(condition):
    # a field of the rows, an operator of a list request and its value
    if not isinstance(condition, dict) or condition.get('op') not in UI_COUNT_OPERATORS \
            or not isinstance(condition.get('key'), str) or not re.fullmatch(UI_KEY, condition['key']):
        return False
    if condition['op'] in ('is null', 'not null'):
        return set(condition) == {'key', 'op'}
    values = condition.get('value')
    if condition['op'] not in ('in', 'not in'):
        values = [values]
    return (set(condition) == {'key', 'op', 'value'} and isinstance(values, list) and 0 < len(values) <= 50
            and all(type(v) in (str, int, bool) for v in values))


def _ui_count(count):
    if not isinstance(count, dict) or not {'lists'} <= set(count) <= {'lists', 'conditions', 'groups'}:
        return False
    lists, groups = count['lists'], count.get('groups', [])
    if (not isinstance(lists, list) or not 1 <= len(lists) <= 3 or any(not isinstance(l, str) for l in lists)
            or len(set(lists)) != len(lists) or not isinstance(groups, list) or len(groups) > 4
            or any(not isinstance(g, dict) or set(g) != {'title', 'conditions'} or not g['conditions'] for g in groups)):
        return False
    return all(isinstance(conditions, list) and all(_ui_condition(c) for c in conditions)
               for conditions in [count.get('conditions', [])] + [g['conditions'] for g in groups])


def ui_form_reasons(entry, version):
    """What is wrong with an entry in a form of contract 1.8."""
    kind, own = entry['slot'], ui_own_code(entry)
    if version < (1, 8):
        return ['ui slot %s %s in this form requires contract >=1.8' % (kind, entry['resource'])]
    if kind == 'list.column':
        layout, named = entry.get('columnLayout', {'size': 80}), ui_server_column(entry)
        right = (all(type(entry.get(k, False)) is bool for k in ('export', 'filter'))
                 and isinstance(layout, dict) and set(layout) == {'size'} and type(layout['size']) is int
                 and 80 <= layout['size'] <= 480 and (own or 'column' not in entry)
                 and (isinstance(named, str) and bool(re.fullmatch(UI_KEY, named))
                      or own and 'column' not in entry and not entry.get('export') and not entry.get('filter')))
    elif kind == 'form.field':
        right = type(entry.get('required', False)) is bool
    elif kind == 'dashboard.card':
        right = 'count' not in entry if own else entry.get('module') == 'count' and _ui_count(entry.get('count'))
    else:
        right = True
    return [] if right else ['invalid or duplicate %s: %s' % (kind, entry['resource'])]


def ui_replaced_forms(plugin_id, slots, texts, defaults):
    """The forms of an earlier contract a package declares, each with the one to declare instead."""
    kinds = [s.get('slot') for s in slots if isinstance(s, dict)]
    forms = [('ui slot ' + kind, UI_REPLACED_SLOTS[kind]) for kind in UI_REPLACED_SLOTS if kind in kinds]
    if any(key.startswith(plugin_id + '.term.') for m in texts if isinstance(m, dict) for key in m):
        forms.append(('ui texts %s.term.*' % plugin_id, 'ui/terms.json'))
    if isinstance(defaults, dict) and 'sso.landingProject' in defaults:
        forms.append(('ui default sso.landingProject', 'iam2.uniqueContext'))
    return [no_longer_supported(*form) for form in forms]


def no_longer_supported(former, now):
    return '%s is no longer supported, declare %s' % (former, now)


def ui_entry_titles(entry):
    """The keys of the texts an entry shows: its title and those of the groups of a card that counts."""
    groups = entry['count'].get('groups') if isinstance(entry.get('count'), dict) else None
    return [entry.get('title')] + [g['title'] for g in groups or []]


def ui_entry_places(entry):
    """What an entry occupies or uses on the page: its slot, with the key of a native control, which one package may
    hold, and what it asks of a list."""
    kind, resource = entry['slot'], entry['resource']
    if kind in UI_REPLACED_SLOTS:
        return []
    places = [(kind, resource)]
    if ui_platform_drawn(entry) and kind not in ('list.column', 'dashboard.card'):
        places = [(kind, resource, entry['module'])]
    if kind == 'list.column':
        places += [(feature, resource) for feature in ('export', 'filter') if entry.get(feature) is True]
    if kind == 'dashboard.card' and 'count' in entry:
        places += [('count', name) for name in entry['count']['lists']]
    return places


def ui_order_places(settings):
    """The orders a package sets for lists: its settings list.defaultOrder.<list>, given with their fields by name, each
    with the column the list opens by, or with the whole value when that is not <column>.asc or <column>.desc."""
    orders = [(name.split('.', 2)[2], fields.get('defaultValue') or '') for name, fields in settings.items()
              if (name or '').startswith('list.defaultOrder.')]
    return [('list.defaultOrder', name, value.rsplit('.', 1)[0] if re.fullmatch(r'\w+\.(?:asc|desc)', value) else repr(value))
            for name, value in orders]


def ui_named_places(places):
    """What the file UI_PLACES offers: (kind, name), (feature, name) for what a list can do beside, and (kind, name, key)
    for the native buttons a package may hide, the fields it may add to the search and the columns it may sort a list by.
    Lists that one query fills have the fields of the search once, at the list the others name in keysOf."""
    offered = {name: place['slots'] + [f for f in UI_LIST_FEATURES if place.get(UI_PLACE_KEYS.get(f, f))]
               for name, place in places.items()}
    return ({(kind, name) for name, kinds in offered.items() for kind in kinds}
            | {(kind, name, key) for name, place in places.items()
               for kind, field in UI_PLACE_KEYS.items() if kind in offered[name]
               for key in place.get(field) or places.get(place.get('keysOf'), {}).get(field, ())})


def ui_places(named):
    """The places of a page with these names; None as named: a page of before contract 1.8, which has none and knows an
    order for the list of VMs only."""
    return ({slot for slot in UI_SLOTS if named is None or slot[0] not in UI_NAMED_KINDS}
            | ({('list.defaultOrder', 'VmInstance')} if named is None else named))


def ui_places_lacking(places, named, available):
    """Which of these places, see ui_entry_places(), a page does not have: (kind, name), or with the key when the name is
    there without it. named: what the page calls its places; one of before contract 1.8 has no list of the keys."""
    named = named or ()
    return list(dict.fromkeys(place if place[:2] in named else place[:2] for place in places if place[:2] not in available
                              or place[0] in UI_PLACE_KEYS and place[:2] in named and place not in named))


def ui_platform_action_reason(name):
    """Why a page of a plugin may not name this API of the platform, None when it may."""
    simple = name.rsplit('.', 1)[-1]
    if simple in ('APISubmitLongJobMsg', 'APIRerunLongJobMsg'):
        return 'name the operation itself, it may also run as a long job'
    if simple in ('APIUpdateGlobalConfigMsg', 'APIResetGlobalConfigMsg', 'APIUpdateResourceConfigMsg',
                  'APIUpdateResourceConfigsMsg', 'APIDeleteResourceConfigMsg'):
        return 'use resourceConfigs for one resource, globalConfig.field for the global value'
    if (not name.startswith('org.zstack.') or name.startswith(('org.zstack.plugin.', 'org.zstack.header.core.external.plugin.'))
            or re.fullmatch(r'API(?:LogIn|Login|LogOut|RenewSession|ValidateSession)\w*Msg', simple)):
        return 'it is not an operation of the platform for plugins'
    return None


def ui_terms_problem(terms):
    """The first place of ui/terms.json that is wrong, None when it is right: texts of the platform by their key, and
    title, cause and solution of its events, each in Chinese and English at least."""
    def lacking(value):
        """The language without a text or unknown to the platform, '' where no texts are, None when all is right."""
        if not isinstance(value, dict):
            return ''
        return next((language for language in ['zh-CN', 'en-US'] + sorted(value) if language not in UI_LANGUAGES
                     or not isinstance(value.get(language), str) or not value[language].strip()), None)
    if not isinstance(terms, dict) or not terms or not set(terms) <= {'texts', 'events'}:
        return 'terms'
    texts, events = terms.get('texts'), terms.get('events')
    if 'texts' in terms and (not isinstance(texts, dict) or not texts):
        return 'texts'
    for key, value in (texts or {}).items():
        language = lacking(value)
        if not key.strip() or language is not None:
            return ('texts %s %s' % (key, language or '')).strip()
        for language, text in value.items() if key in UI_PUBLIC_TEXTS else ():
            if len(text) > 48 or not all(c in ' ()_-' or unicodedata.category(c)[0] in 'LMN' for c in text):
                return 'texts %s %s, not a plain label of up to 48 characters' % (key, language)
    if 'events' in terms and (not isinstance(events, list) or not events):
        return 'events'
    seen = []
    for event in events or []:
        if not isinstance(event, dict) or any(not isinstance(event.get(k), str) or not event[k].strip()
                                              for k in ('namespace', 'name')):
            return 'events'
        labels = event.get('labels', {})
        where, identity = 'events %s/%s' % (event['namespace'], event['name']), (event['namespace'], event['name'], labels)
        if (set(event) - {'labels'} != {'namespace', 'name', 'title', 'cause', 'solution'} or not isinstance(labels, dict)
                or any(not isinstance(v, str) for v in labels.values()) or identity in seen):
            return where
        for part in ('title', 'cause', 'solution'):
            language = lacking(event[part])
            if language is not None:
                return ('%s %s %s' % (where, part, language)).strip()
        seen.append(identity)
    return None


def text_placeholders(text):
    """The arguments and the tags of a text of the platform: {name}, {count, plural, other {# 行}}, <link>…</link>."""
    names, inside = {'<%s>' % tag for tag in re.findall(r'</?([A-Za-z][A-Za-z0-9_-]*)\s*/?>', text)}, ['text']
    for name, end, brace in re.findall(r'\{\s*([^\s,{}]+)\s*([,}])|([{}])', text):
        # the branches of plural and select hold words in braces that are no arguments
        branch = inside[-1] == 'choice'
        if name and not branch:
            names.add('{%s}' % name)
        if end == ',':
            inside.append('text' if branch else 'choice')
        elif brace == '{':
            inside.append('text')
        elif brace and len(inside) > 1:
            inside.pop()
    return names


def ui_text_reasons(texts, platform):
    """Why these words of ui/terms.json cannot stand for texts of the platform. platform: its Chinese and its English
    texts by language and key; where the placeholders of the two differ, either will do."""
    def shown(names):
        return ' '.join(sorted(names)) or 'none'
    reasons = []
    for key, words in texts.items():
        absent = [language for language, own in platform.items() if key not in own]
        if absent:
            reasons.append('ui/terms.json: the Cloud UI has no text %s in %s' % (key, ', '.join(absent)))
            continue
        needed = [text_placeholders(own[key]) for own in platform.values()]
        reasons += ['ui/terms.json: %s in %s has the placeholders %s, the text of the Cloud UI %s'
                    % (key, language, shown(text_placeholders(text)), ' or '.join(dict.fromkeys(map(shown, needed))))
                    for language, text in words.items() if text_placeholders(text) not in needed]
    return reasons


def setting_reason(pid, module, own, version):
    """Why a globalConfig.field entry cannot show this setting, None when it can. own: the fields of the settings the
    package declares itself, by name. No colon behind the name: the page server hides what follows "password:"."""
    if not isinstance(module, str) or not re.fullmatch(r'[A-Za-z][A-Za-z0-9_-]*\.[A-Za-z0-9_][A-Za-z0-9._-]*', module):
        return 'globalConfig.field takes <category>.<name> of a setting, not %s' % module
    category, name = module.split('.', 1)
    if category != pid:
        return ('globalConfig.field %s is a secret setting of the platform, which a plugin cannot show' % module
                if SECRET_SETTING.search(name) else None)
    fields = own.get(name, {})
    if fields.get('type') not in SETTING_TYPES:
        return ('globalConfig.field %s is no setting of type Boolean, Integer, Long or String that this package declares'
                % module)
    if version < (1, 8) and (fields['type'] != 'java.lang.Boolean' or fields.get('secret', 'false') not in ('false', '0')):
        return ('globalConfig.field %s needs requires.contract >=1.8: before it a page shows only the true/false '
                'settings of a plugin' % module)
    return None


def native_labels(labels, titles, settings, version):
    """Whether these are the texts of a package without remote code: every title, and from contract 1.8 the optional
    ones of a setting, its unit, the names of its values and the text shown when it is empty."""
    return (isinstance(labels, dict) and titles <= set(labels)
            and all(isinstance(v, str) and v.strip() for v in labels.values())
            and all(version >= (1, 8) and any(re.fullmatch(re.escape(t) + r'\.(?:unit|empty|value\..+)', key) for t in settings)
                    for key in set(labels) - titles))
# The end of the part both files hold.


def with_replacement(name):
    """A class by its name, with the form to declare instead for one the contract no longer has."""
    return no_longer_supported(name, REPLACED_TYPES[name]) if name in REPLACED_TYPES else name


def _required_api_problems(entry, where, contract, api_classes, slot=False):
    version = tuple(map(int, contract.groups())) if contract else (0, 0)
    if 'iam2Identities' in entry:
        identities = entry['iam2Identities']
        if ('requiredApis' not in entry or 'resourceConfigs' in entry or 'platformActions' in entry and version < (1, 8)
                or not isinstance(identities, list) or not identities
                or any(identity not in ('ProjectNormalUser', 'OrganizationOperator') for identity in identities)
                or len(set(identities)) != len(identities)):
            return ['ui-iam2-identities: %s requires distinct supported IAM2 identities and only requiredApis' % where]
    if 'requiredApis' not in entry:
        return []
    if version[0] != 1 or version[1] < 5:
        return ['ui-required-apis: %s requires contract >=1.5' % where]
    names = entry['requiredApis']
    # Contract 1.7: the part calls no interface, every signed-in user who can open the page sees it.
    # From 1.8 it may call operations of the platform, in the rights of that user. The texts of a column of the server
    # part come through the plugin's own interface.
    if (names == [] and slot and version[1] >= 7 and entry.get('slot') in (UI_OPEN_KINDS if version[1] >= 8 else SLOT_KINDS)
            and not (entry['slot'] == 'list.column' and ui_server_column(entry))
            and 'resourceConfigs' not in entry and ('platformActions' not in entry or version[1] >= 8)):
        return []
    if not isinstance(names, list) or not names or any(not isinstance(n, str) or not re.fullmatch(
            r'(?:[A-Za-z_$][A-Za-z0-9_$]*\.)+[A-Za-z_$][A-Za-z0-9_$]*', n) for n in names):
        return ['ui-required-apis: %s must be a non-empty list of fully qualified API class names' % where]
    problems = []
    if len(set(names)) != len(names):
        problems.append('ui-required-apis: %s contains duplicate API names' % where)
    problems += ['ui-required-apis: %s is not a plugin APIMessage class' % n for n in sorted(set(names) - api_classes)]
    return problems


def _resource_config_problems(entry, where, contract):
    if 'resourceConfigs' not in entry:
        return []
    version = tuple(map(int, contract.groups())) if contract else (0, 0)
    problems = []
    if version[0] != 1 or version[1] < 5:
        problems.append('ui-resource-configs: %s requires contract >=1.5' % where)
    configs = entry['resourceConfigs']
    if not isinstance(configs, list) or not configs:
        return problems + ['ui-resource-configs: %s must be a non-empty list of category/name pairs' % where]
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
    if 'platformActions' in entry and version < (1, 8):
        problems.append('ui-resource-configs: %s cannot be combined with platformActions' % where)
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


def _platform_action_problems(entry, where, contract, unusable):
    if 'platformActions' not in entry:
        return []
    version = tuple(map(int, contract.groups())) if contract else (0, 0)
    if version[0] != 1 or version[1] < 5:
        return ['ui-platform-actions: %s requires contract >=1.5' % where]
    names = entry['platformActions']
    if not isinstance(names, list) or not names or any(not isinstance(n, str) or not re.fullmatch(
            r'(?:[A-Za-z_$][A-Za-z0-9_$]*\.)+[A-Za-z_$][A-Za-z0-9_$]*', n) for n in names):
        return ['ui-platform-actions: %s must be a non-empty list of fully qualified action names' % where]
    problems = []
    if len(set(names)) != len(names):
        problems.append('ui-platform-actions: %s contains duplicate action names' % where)
    if version < (1, 8):
        if ((entry.get('slot'), entry.get('resource')) + tuple(sorted(set(names))) != UI_PLATFORM_ACTION_BEFORE_18
                or 'requiredApis' in entry):
            problems.append('ui-platform-actions: %s requires contract >=1.8' % where)
        return problems
    for name in sorted(set(names)):
        reason = ui_platform_action_reason(name)
        if reason:
            problems.append('ui-platform-actions: %s: %s' % (name, reason))
        elif name in unusable:
            problems.append('ui-platform-actions: %s %s' % (name, unusable[name]))
    return problems


def _static_action_route(slot, routes, pid, version):
    # A list action or search result may only navigate to its own, unambiguous page. From contract 1.8 a list action
    # whose module has no page opens in place. A page opens through a role, so its button cannot do without one.
    matches = [r for r in routes if isinstance(r, dict) and r.get('module') == slot['module']]
    if not matches and slot['slot'] == 'list.action' and version >= (1, 8):
        return True
    if len(matches) != 1 or slot.get('requiredApis') == []:
        return False
    route = matches[0]
    path = route.get('path')
    if not isinstance(path, str) or not re.fullmatch(r'/plugin/%s(?:/[A-Za-z0-9_-]+)+' % re.escape(pid), path):
        return False
    if sum(1 for r in routes if isinstance(r, dict) and r.get('path') == path) != 1:
        return False
    fields = ('requiredApis', 'iam2Identities') if slot['slot'] == 'search.resource' else ('requiredApis',)
    for field in fields:
        values = [item.get(field, []) for item in (route, slot)]
        if not all(isinstance(a, list) and all(isinstance(v, str) for v in a) for a in values):
            return False
        if set(values[0]) != set(values[1]):
            return False
    return True


def react_range(required):
    """A Module Federation version range (^19.3.1) as comparisons version_satisfies reads, None for another form."""
    parts = []
    for part in required.split() if isinstance(required, str) else ():
        caret = re.fullmatch(r'\^([1-9][0-9]*)\.[0-9]+\.[0-9]+', part)
        if caret:
            parts += ['>=' + part[1:], '<%d.0.0' % (int(caret.group(1)) + 1)]
        elif _CONSTRAINT.match(part):
            parts.append(part)
        else:
            return None
    return ' '.join(parts) or None


def react18_file(files):
    """files: (name, content) of the remote; the first that carries React 18, or None."""
    return next((name for name, data in files if all(m in data for m in REACT18_MARKERS)), None)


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


def release_texts(release):
    """The Chinese and the English texts of the platform in a zstack_ui.tgz, {language: {key: text}}."""
    found = {}
    with tarfile.open(release, 'r:gz') as tar:
        for m in tar:
            for language in UI_LOCALES:
                # the folder of the modules has a link to the file
                if m.isfile() and re.fullmatch(r'(\./)?node_modules/(\.pnpm/[^/]+/node_modules/)?' + re.escape(UI_TEXTS % language), m.name):
                    found[language] = json.loads(tar.extractfile(m).read().decode('utf-8'))
            if len(found) == len(UI_LOCALES):
                return {language: found[language] for language in UI_LOCALES}
    raise ValueError('no texts of the Cloud UI in %s' % release)


def package_texts(stage):
    """The words a package has for texts of the platform; none when ui_problems() refuses the file."""
    path = os.path.join(stage, *UI_PATHS['terms'].split('/'))
    if not os.path.exists(path):
        return {}
    with open(path) as f:
        terms = json.load(f)
    return {} if ui_terms_problem(terms) else terms.get('texts', {})


def ui_contract_places():
    """{contract: what its page calls its lists, pages and headings, and what the lists can do}, from contract 1.8 on."""
    places = {contract: {(kind, *name.split('/')) for kind in UI_NAMED_KINDS + UI_LIST_FEATURES for name in lists.get(kind, ())}
              for contract, lists in load_ui_exports(UI_EXPORTS).items()}
    return {contract: named for contract, named in places.items() if named}


def ui_place_problems(places, module_slots, version):
    """Which of these places, see ui_entry_places() and ui_order_places(), the page of the lowest contract does not have.
    A contract without names of its own is held to those of the newest one before it."""
    contracts = ui_contract_places()
    named = contracts.get(max((c for c in contracts if c <= version), default=None))
    available, problems = ui_places(named) | set(module_slots), []
    for place in ui_places_lacking(places, named, available):
        later = [c for c in sorted(contracts) if c > version and place in contracts[c]]
        problems.append('ui-slot: ' + ('list %s does not support "%s"' % place[::-1]
                                       if len(place) == 2 and place[0] in UI_LIST_FEATURES else ' '.join(place))
                        + (' requires contract >=%d.%d' % later[0] if later else
                           ': there is no such key at this place' if len(place) == 3 else ''))
    return problems


def ui_export_problems(version, manifest, files, silent=False, operations=False):
    """What the remote reads from the shell's shared @zstack modules and the UI of its lowest contract does not export.
    A contract without a list of its own is held to the newest list before it, or to the oldest one.
    silent: a slot calls no interface of the plugin; operations: such a slot names operations of the platform."""
    lists = load_ui_exports(UI_EXPORTS)
    contract = max((c for c in lists if c <= version), default=min(lists))
    scripts = [(name, data.decode('utf-8', 'replace')) for name, data in files if name.endswith('.js')]
    ids = {}
    for _, text in scripts:
        ids.update(re.findall(r'[{,]"?([\w+/]+)"?:\{shareScope:"[^"]*",shareKey:"(@zstack/[^"]+)"', text))
    shared = manifest.get('shared') if isinstance(manifest, dict) else None
    # A bundler that writes the shared modules another way must not turn this check off.
    problems = ['ui-export: cannot read how the remote uses %s' % m['name'] for m in shared or ()
                if scripts and isinstance(m, dict) and m.get('name') in lists[contract] and m['name'] not in ids.values()]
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
                    member not in UI_DISPLAY_EXPORTS | {'__esModule'} if version < (1, 8) else
                    member in UI_OWN_API_EXPORTS or member in UI_OPERATION_EXPORTS and not operations):
                calling.setdefault(member, name)
    problems += ['ui-required-apis: a slot declares that it calls no interface, but the remote takes %s (%s)' % taken
                 for taken in sorted(calling.items())]
    return problems + ['ui-export: %s of %s is not in the UI of contract %d.%d (%s)' % ((member, module) + contract + (name,))
                       for (module, member), name in sorted(missing.items())]


def _ui_shared_problems(version, manifest):
    # The shell provides the toolkit. Older remotes still use their original singletons.
    shared = manifest.get('shared') if isinstance(manifest, dict) else None
    # a document copied from these modules when the remote is built is no entry here
    for name in [m.get('name') for m in shared if isinstance(m, dict)] if isinstance(shared, list) else []:
        for inner, functions in UI_INNER_MODULES.items():
            if isinstance(name, str) and (name + '/').startswith(inner + '/'):
                return ['ui-shared: the remote binds %s of the platform, use %s of %s' % (name, functions, UI_TOOLKIT)]
    if version < (1, 6):
        if isinstance(shared, list) and any(isinstance(m, dict) and m.get('name') == UI_TOOLKIT for m in shared):
            return ['ui-shared: toolkit requires contract >=1.6']
        return []

    invalid = ['ui-shared: invalid shared modules']
    if not isinstance(shared, list):
        return invalid
    seen = set()
    for module in shared:
        if not isinstance(module, dict) or module.get('singleton') is not True:
            return invalid
        name = module.get('name')
        if not isinstance(name, str) or not name or name in seen:
            return invalid
        if name not in UI_REACT_MODULES + ('react-intl', UI_TOOLKIT):
            return ['ui-shared: unsupported module %s' % name]
        required = module.get('requiredVersion')
        spec = react_range(required) if name in UI_REACT_MODULES else None
        if name in UI_REACT_MODULES and not (spec and version_satisfies(UI_REACT, spec)):
            return ['ui-shared: %s must request a version range containing React %s' % (name, UI_REACT)]
        if name == UI_TOOLKIT and required is not None and required is not False and required not in ('', '*'):
            if not isinstance(required, str) or not required.strip() or not all(
                    _CONSTRAINT.fullmatch(part) for part in required.split()):
                return ['ui-shared: invalid version range for %s' % UI_TOOLKIT]
        seen.add(name)
    return []


def ui_problems(stage, desc, slots=(), platform_libs=(), mn_supers=None):
    """Format problems of the ui part, the same rules zstack-ctl applies before installing. slots: the page slots
    of the module packages it is checked with, which the plugin may use beside those of the platform."""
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

    required = ['ui/locale/%s.json' % l for l in UI_LOCALES]
    spec = contract_spec((desc.get('requires') or {}).get('contract'))
    version = tuple(map(int, spec.groups())) if spec else (0, 0)
    if 'defaults' in ui:
        # A data-only declaration, never a remote module on the login page.
        path = UI_PATHS['defaults']
        if version[0] != 1 or version[1] < 5:
            problems.append('ui-defaults: requires contract >=1.5')
        if ui != {'defaults': path} or [n for n in package_files(stage) if n.startswith('ui/')] != [path]:
            return problems + ['ui-defaults: expected only ui/defaults.json']
        value = load(path, None)
        if isinstance(value, dict) and 'iam2.uniqueContext' in value and version < (1, 6):
            problems.append('ui-defaults: iam2.uniqueContext requires contract >=1.6')
        replaced = ui_replaced_forms(pid, [], [], value)
        if replaced:
            return problems + ['ui-defaults: ' + r for r in replaced]
        if value not in (
                {'iam2.uniqueContext': ['project']},
                {'iam2.uniqueContext': ['zone']},
                {'iam2.uniqueContext': ['project', 'zone']},
                {'iam2.uniqueContext': ['zone', 'project']}):
            problems.append('ui-defaults: unsupported declaration')
        return problems
    terms = [UI_PATHS['terms']] if 'terms' in ui or os.path.exists(os.path.join(stage, *UI_PATHS['terms'].split('/'))) else []
    if terms and version < (1, 8):
        problems.append('ui/terms.json requires contract >=1.8')
    parts = set(ui) - {'terms'}
    required = (required if parts else []) + terms
    translations_only = (parts <= {'i18n'} and version >= (1, 4)
                         and all(re.fullmatch(r'ui/locale/[a-z]{2}-[A-Z]{2}\.json', n) or n in terms
                                 for n in package_files(stage) if n.startswith('ui/')))
    # Native controls accept declarations and text only, never remote code.
    native = parts == {'slots', 'i18n'}
    if native:
        allowed = set(required + [UI_PATHS['slots']])
        if version[0] != 1 or version[1] < 5 or {n for n in package_files(stage) if n.startswith('ui/')} != allowed:
            return ['native UI controls require contract >=1.5 and only slots and primary locales']
    if not (translations_only or native):
        required.append('ui/remote/mf-manifest.json')
    problems += ['ui-missing: %s' % n for n in required if not os.path.exists(os.path.join(stage, *n.split('/')))]

    manifest = 'ui/remote/mf-manifest.json'
    shared = None
    if manifest in required and os.path.isfile(os.path.join(stage, manifest)):
        try:
            shared = load(manifest, None)
        except ValueError:
            pass  # Legacy packages did not validate the federation manifest.
        problems += _ui_shared_problems(version, shared)

    def remote_files():
        for name in package_files(stage):
            if name.startswith(UI_PATHS['remote']):
                with open(os.path.join(stage, *name.split('/')), 'rb') as f:
                    yield name, f.read()
    bundled = react18_file(remote_files())
    if bundled:
        problems.append('ui-shared: remote built for React 18 (%s)' % bundled)

    if terms and terms[0] not in [p[len('ui-missing: '):] for p in problems]:
        problem = ui_terms_problem(load(terms[0], None))
        problems += ['ui/terms.json: invalid ' + problem] if problem else []
    routes = load('ui/routes.json', [])
    slot_entries = load('ui/slots.json', [])
    # a part the platform draws has no code in the remote
    silent = [s for s in slot_entries if isinstance(s, dict) and s.get('requiredApis') == [] and not ui_platform_drawn(s)] \
        if isinstance(slot_entries, list) else []
    problems += ui_export_problems(version, shared, remote_files(), bool(silent),
                                   any(s.get('platformActions') for s in silent))
    if not isinstance(routes, list) or not isinstance(slot_entries, list):
        return problems + ['ui routes and slots must be lists']
    if any(not isinstance(s, dict) or not isinstance(s.get('slot'), str)
           or not isinstance(s.get('resource'), str) for s in slot_entries):
        return problems + ['ui-slot: invalid entry']
    has_required_apis = any(isinstance(entry, dict) and 'requiredApis' in entry
                            for entry in routes + slot_entries)
    api_classes = plugin_api_message_classes(mn_supers or {}, platform_libs) if has_required_apis else set()
    operations = {n for e in routes + slot_entries if isinstance(e, dict) and isinstance(e.get('platformActions'), list)
                  for n in e['platformActions'] if isinstance(n, str)}
    unusable = platform_operation_problems(operations, platform_libs) if operations and version >= (1, 8) else {}
    for route in routes:
        where = str(route.get('path', '<unknown>')) if isinstance(route, dict) else '<invalid>'
        if not isinstance(route, dict):
            problems.append('ui-route: invalid entry')
            continue
        if not isinstance(route.get('path'), str) or not route['path'].startswith('/plugin/%s/' % pid):
            problems.append('ui-route: %s' % where)
        problems += _required_api_problems(route, where, spec, api_classes)
        problems += _resource_config_problems(route, where, spec)
        problems += _platform_action_problems(route, where, spec, unusable)
    paths = set(r['path'] for r in routes if isinstance(r, dict) and isinstance(r.get('path'), str))
    menus = load('ui/menus.json', [])
    problems += ['ui-menu: %s' % m['key'] for m in menus
                 if isinstance(m, dict) and (not m.get('key', '').startswith(pid + '.') or m.get('route') not in paths)]
    problems += ['ui-iam2-identities: menu %s inherits its route' % m.get('key', '<unknown>')
                 for m in menus if isinstance(m, dict) and 'iam2Identities' in m]
    problems += ['ui-menu-required-apis: %s' % m.get('key', '<unknown>') for m in menus
                 if isinstance(m, dict) and 'requiredApis' in m]
    problems += ['ui-menu-platform-actions: %s' % m.get('key', '<unknown>') for m in menus
                 if isinstance(m, dict) and 'platformActions' in m]
    problems += ['ui-menu-resource-configs: %s' % m.get('key', '<unknown>') for m in menus
                 if isinstance(m, dict) and 'resourceConfigs' in m]
    messages = [load('ui/locale/%s.json' % l, {}) for l in UI_LOCALES]
    replaced = ui_replaced_forms(pid, slot_entries, messages, None)
    if replaced:
        return problems + replaced
    own = {fields.get('name'): fields for _, fields in config_entries(stage) if fields.get('category') == pid}
    drawn = any(ui_platform_drawn(s) for s in slot_entries)
    # Contract 1.6: a package with remote modules may also declare native controls, each checked as below.
    beside_remote = not native and version >= (1, 6)
    if native or drawn:
        actions, titles, settings = set(), set(), set()
        if not (native or beside_remote) or not slot_entries:
            return problems + ['invalid native UI declaration']
        for entry in slot_entries:
            action, title = entry.get('module'), entry.get('title')
            kind, resource = entry.get('slot'), entry.get('resource')
            if not native and not ui_platform_drawn(entry):
                continue  # the remote module slots are checked below
            # a button or a search field is the one of its list, all others are there once
            binding = (kind, resource, action) if kind in UI_PLACE_KEYS else (kind, action)
            fields, optional = {'slot', 'resource', 'module', 'title'}, set()
            if ui_platform_drawn(entry) and ui_form_of_18(entry):
                form = ui_form_reasons(entry, version)
                if form:
                    return problems + form
                # columns are compared below with those of the drawn cells, every card has the same module
                binding = (kind, resource, title if kind == 'dashboard.card' else action)
                optional = {'columnLayout', 'export', 'filter', 'requiredApis', 'iam2Identities'} if kind == 'list.column' else {'count'}
            elif kind == 'list.filter' and version >= (1, 8):
                optional = {'requiredApis'}
            if (not fields <= set(entry) <= fields | optional
                    or not ui_platform_drawn(entry) or not isinstance(action, str) or binding in actions
                    or not isinstance(title, str)
                    or not re.fullmatch(re.escape(pid) + r'\.[A-Za-z][A-Za-z0-9_-]*', title)):
                return problems + ['invalid native UI declaration']
            if kind == 'console.action':
                if not re.fullmatch(r'[a-z][A-Za-z0-9]*(?:\.[a-z][A-Za-z0-9]*)+', action):
                    return problems + ['invalid console.action declaration']
            elif kind in ('list.column', 'dashboard.card'):
                if any(not isinstance(t, str) or not re.fullmatch(re.escape(pid) + r'\.[A-Za-z][A-Za-z0-9_-]*', t)
                       for t in ui_entry_titles(entry)):
                    return problems + ['invalid native UI declaration']
                titles.update(ui_entry_titles(entry))
            elif kind == 'action.hide':
                # the page has a list of them from contract 1.8 on
                if version < (1, 8) and action not in UI_HIDEABLE_ACTIONS.get(resource, ()):
                    return problems + ['unpublished action.hide binding']
            elif kind == 'list.filter':
                if not re.fullmatch(UI_KEY, action):
                    return problems + ['invalid %s field' % kind]
            else:
                reason = setting_reason(pid, action, own, version)
                if reason:
                    return problems + [reason]
                titles.add(title + '.description')
                settings.add(title)
            actions.add(binding)
            titles.add(title)
    if not native and drawn and any(
            not isinstance(m, dict) or any(not isinstance(m.get(t), str) or not m[t].strip() for t in titles)
            for m in messages):
        return problems + ['invalid native UI label']
    asked = [p for s in slot_entries if ui_platform_drawn(s) or 'count' not in s for p in ui_entry_places(s)]
    problems += ui_place_problems(asked + ui_order_places(own), slots, version)
    replacements = set()
    scoped_modules = set()
    # a column of the server part is one column on the page, drawn by the platform or by the package
    columns = [(s['resource'], ui_server_column(s)) for s in slot_entries
               if s['slot'] == 'list.column' and ('column' in s or not ui_own_code(s))]
    problems += ['invalid or duplicate list.column: %s' % resource for n, (resource, column) in enumerate(columns)
                 if (resource, column) in columns[:n]]
    for slot in slot_entries:
        where = '%s %s' % (slot['slot'], slot['resource'])
        if ui_platform_drawn(slot):
            pass
        elif slot.get('slot') == 'replace.block':
            block, module = slot.get('resource'), slot.get('module')
            if (version[0] != 1 or version[1] < 5 or block not in REPLACE_BLOCKS or block in replacements
                    or not isinstance(module, str) or not re.fullmatch(r'[.]/[A-Za-z][A-Za-z0-9_]*', module)):
                problems.append('invalid or duplicate replace.block: %s' % block)
            else:
                replacements.add(block)
        elif ui_form_of_18(slot) and ui_form_reasons(slot, version):
            problems += ui_form_reasons(slot, version)
        elif (slot['slot'] in ('wizard.step', 'list.toolbar', 'list.action', 'form.variant', 'search.resource')
              or (slot['slot'], slot['resource']) in UI_TOOLKIT_SLOTS or ui_form_of_18(slot)):
            kind = slot['slot']
            resource, module = slot['resource'], slot['module']
            title = slot.get('title')
            if (version[0] != 1 or version[1] < (5 if kind in ('wizard.step', 'list.toolbar', 'list.action') else 6)
                    or not isinstance(module, str) or not re.fullmatch(r'[.]/[A-Za-z][A-Za-z0-9_]*', module)
                    or not isinstance(title, str) or not title.startswith(pid + '.')
                    or any(not isinstance(m, dict) or not isinstance(m.get(title), str)
                           or not m[title].strip() for m in messages)
                    or (kind in ('list.action', 'search.resource') and not _static_action_route(slot, routes, pid, version))
                    or (kind == 'search.resource' and any(key[0] == kind for key in scoped_modules))
                    or (kind, resource, module) in scoped_modules):
                problems.append('invalid or duplicate %s: %s' % (kind, resource))
            else:
                scoped_modules.add((kind, resource, module))
        problems += _required_api_problems(slot, where, spec, api_classes, slot=True)
        problems += _resource_config_problems(slot, where, spec)
        problems += _platform_action_problems(slot, where, spec, unusable)

    # Optional translations may omit keys. Every key still needs both primary texts.
    labels = list(messages)
    if native and any(not native_labels(m, titles, settings, version) for m in messages):
        return ['invalid native UI label']
    keys = set().union(*messages)
    for locale in OPTIONAL_UI_LOCALES:
        path = 'ui/locale/%s.json' % locale
        translations = load(path, {})
        if not isinstance(translations, dict):
            problems.append('ui-i18n: %s' % path)
            continue
        labels.append(translations)
        keys.update(translations)
        problems += ['ui-i18n: %s' % k for k, v in translations.items() if not isinstance(v, str)]
    problems += ['ui-i18n: %s' % k for k in sorted(keys)
                 if not k.startswith(pid + '.') or any(k not in m for m in messages)]
    prefix = pid + '.auditApi.'
    audit_keys = [k for k in sorted(keys) if k.startswith(prefix)]
    if audit_keys:
        package = 'org.zstack.plugin.' + pid.replace('-', '') + '.'
        declared = set()
        for path in glob.glob(os.path.join(stage, 'classes', 'serviceConfig', '*.xml')):
            for message in ET.parse(path).getroot().iter():
                if message.tag.split('}')[-1] == 'message':
                    declared.update((c.text or '').strip() for c in message if c.tag.split('}')[-1] == 'name')
        classes = set()
        for path in glob.glob(os.path.join(stage, 'lib', '*.jar')):
            with zipfile.ZipFile(path) as jar:
                classes.update(jar.namelist())
        for key in audit_keys:
            api = key[len(prefix):]
            if (api not in declared or not api.startswith(package) or not re.fullmatch(r'API\w+Msg', api.split('.')[-1])
                    or api.replace('.', '/') + '.class' not in classes
                    or any(not isinstance(m[key], str) or not m[key].strip() for m in labels if key in m)):
                problems.append('ui-audit-api: ' + api)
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
        # a jar declared in drivers is hot loaded as a plugin driver, the others go to WEB-INF/lib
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
    b.add_argument('--module-package', action='append', default=[],
                   help='a module package the plugin requires, installed on the platform builds; once for each')
    b.add_argument('--ui', nargs='+', default=[], help=ui_help)
    c = sub.add_parser('check')
    c.add_argument('--plugin-dir', required=True)
    c.add_argument('--ui-dir')
    c.add_argument('--platform-war', action='append', required=True,
                   help='the unpacked war of a platform build the plugin is for, once for each build')
    c.add_argument('--jdeps-output', help='use this jdeps -verbose:class output instead of running jdeps, one war only')
    c.add_argument('--hot-list', default=HOTLOAD_LIST, help='platform classes hot loading is verified with')
    c.add_argument('--module-package', action='append', default=[],
                   help='a module package the plugin requires, installed on the platform builds; once for each')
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
    m.add_argument('--baseline', default=METRIC_CATALOG_BASELINE,
                   help='an earlier catalog whose metrics and labels must remain; defaults to contract 1.5')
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
            if ui != {'slots': UI_PATHS['slots'], 'i18n': UI_PATHS['i18n']}:
                parser.error('a plugin project without pom.xml requires --ui-dir')
        if args.ui_dir:
            subprocess.check_call(['pnpm', 'run', 'build'], cwd=args.ui_dir)
    tmp = tempfile.mkdtemp()
    try:
        stage = staging(args.plugin_dir, tmp, args.ui_dir)
        if args.command == 'build' and stage == args.plugin_dir:
            # Never stamp activation into the source tree.
            stage = shutil.copytree(stage, os.path.join(tmp, 'stage'))
        if args.command in ('build', 'check'):
            platforms = dict((platform_build_id(w), w) for w in args.platform_war)
            jdeps = getattr(args, 'jdeps_output', None)
            if jdeps and len(platforms) > 1:
                parser.error('--jdeps-output goes with one --platform-war')
            problems, activation, reasons = check(stage, platforms, getattr(args, 'hot_list', None) or HOTLOAD_LIST,
                                                  dict((b, jdeps) for b in platforms) if jdeps else None,
                                                  args.module_package)
            texts = package_texts(stage)
            try:
                for release in args.ui if texts else ():
                    problems += ['%s (%s)' % (r, release) for r in ui_text_reasons(texts, release_texts(release))]
            except (OSError, ValueError, tarfile.TarError) as e:
                parser.error(str(e))
            print('activation: %s' % activation)
            if texts and not args.ui:
                print('ui/terms.json: text keys not checked, --ui names the zstack_ui.tgz they are for')
            for path in sorted(glob.glob(os.path.join(stage, 'db', '*.sql'))):
                with open(path) as f:
                    for text in non_idempotent_statements(f.read()):
                        print('db/%s: may fail when it runs again after a stop half way (a script that was delivered must '
                              'stay as it is): %s' % (os.path.basename(path), text))
            for reason in reasons:
                print('  %s' % reason)
            for problem in problems:
                print(problem)
            if problems or args.command == 'check':
                sys.exit(1 if problems else 0)
            with open(os.path.join(stage, DESCRIPTOR)) as fd:
                descriptor = yaml.safe_load(fd)
            if 'adopts' in descriptor:
                try:
                    adopted_module(descriptor, platforms, args.key or '')
                except ValueError as e:
                    parser.error(str(e))
            stamp_activation(stage, activation)
        package = pack(stage, args.out)
        if args.command == 'build' and args.key:
            sign(package, args.key)
        print(package)
    finally:
        shutil.rmtree(tmp)


if __name__ == '__main__':
    main()
