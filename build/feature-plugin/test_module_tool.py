import io
import json
import os
import shutil
import subprocess
import tarfile
import tempfile
import unittest
import zipfile

import yaml

import module_tool
from module_tool import (ModuleError, RELEASE_ONLY, UI_SHARED, change_ids, load_modules, non_idempotent_statements,
                         owner_of, ownership, pack_modules, register, release_check)
from test_zpkg_tool import compile_jar, groovy_jar

POM = '''<project xmlns="http://maven.apache.org/POM/4.0.0">
    <parent><artifactId>%s</artifactId><version>5.5.0</version></parent>
    <artifactId>%s</artifactId>
</project>
'''

MF_CONFIG = '''export const cloudConfig = {
  devMfFallbackServer: "http://localhost:3000",
  globalShared: {
    react: {
      singleton: true,
    },
    "@zstack/design-biz-cloud": {
      singleton: true,
    },
  },
};
'''

MODULES = {
    'releaseOnly': ['zstack/sdk/', '**/*Doc_zh_cn.groovy', 'zstack-ui-next/packages/products/cloud/shared/types/'],
    'uiShared': 'zstack-ui-next/packages/products/cloud/shared/',
    'uiRuntimeShared': 'zstack-ui-next/packages/products/cloud/shared/mf-hub/src/mf-config.ts',
    'modules': {
        'compute': {
            'name': 'compute',
            'maven': ['zstack/compute', 'zstack/plugin/kvm'],
            'conf': ['zstack/conf/springConfigXml/Kvm.xml'],
            'agent': ['zstack-utility/kvmagent/kvmagent/plugins/vm_plugin.py'],
            'ui': ['virtual-orchestration'],
            'bff': ['virtual-resource/', 'api/zstack/SetVmCleanTrafficAction.ts'],
        },
        'iam2': {
            'name': 'iam2',
            'maven': ['zstack/premium/iam2'],
            'conf': ['zstack/premium/conf/springConfigXml/iam2.xml'],
            'ui': ['tenant-management'],
            'bff': ['advanced/project-management/'],
        },
    },
}


def write(path, text=''):
    if not os.path.isdir(os.path.dirname(path)):
        os.makedirs(os.path.dirname(path))
    with open(path, 'w') as f:
        f.write(text)


def workspace(root):
    """A workspace and a war with the modules of MODULES."""
    ws, war = os.path.join(root, 'ws'), os.path.join(root, 'war')
    write(os.path.join(ws, 'zstack/compute/pom.xml'), POM % ('zstack', 'compute'))
    write(os.path.join(ws, 'zstack/plugin/kvm/pom.xml'), POM % ('plugin', 'kvm'))
    write(os.path.join(ws, 'zstack/premium/iam2/pom.xml'), POM % ('premium', 'zstack-iam2'))
    write(os.path.join(ws, 'zstack/conf/springConfigXml/Kvm.xml'))
    write(os.path.join(ws, 'zstack/premium/conf/springConfigXml/iam2.xml'))
    write(os.path.join(ws, MODULES['uiRuntimeShared']), MF_CONFIG)
    for d, name in (('mf-hub', '@zstack/mf-hub'), ('design-biz', '@zstack/design-biz-cloud'), ('gql', '@zstack/gql-cloud')):
        write(os.path.join(ws, 'zstack-ui-next/packages/products/cloud/shared', d, 'package.json'), json.dumps({'name': name}))
    for f in ('WEB-INF/lib/compute-5.5.0.jar', 'WEB-INF/lib/kvm-5.5.0.jar', 'WEB-INF/lib/zstack-iam2-5.5.0.jar',
              'WEB-INF/classes/springConfigXml/Kvm.xml', 'WEB-INF/classes/springConfigXml/iam2.xml'):
        write(os.path.join(war, f), 'x')
    return ws, war


class TestOwnership(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.ws, self.war = workspace(self.tmp)
        self.modules = json.loads(json.dumps(MODULES))

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def test_load_modules(self):
        path = os.path.join(self.tmp, 'modules.yaml')
        write(path, yaml.safe_dump(MODULES))
        self.assertEqual(['compute', 'iam2'], sorted(load_modules(path)['modules']))

    def test_jar_of_maven_module_is_owned(self):
        own = ownership(self.modules, self.ws, self.war, '5.5.48@aaaaaaaaaaaa')
        compute = own['modules']['compute']
        self.assertEqual('5.5.48@aaaaaaaaaaaa', own['platformBuild'])
        self.assertIn('WEB-INF/lib/compute-5.5.0.jar', compute['mn'])
        self.assertIn('WEB-INF/lib/kvm-5.5.0.jar', compute['mn'])
        self.assertIn('WEB-INF/classes/springConfigXml/Kvm.xml', compute['mn'])
        self.assertIn('WEB-INF/classes/db/modules/compute/', compute['mn'])
        self.assertEqual(['kvmagent/plugins/vm_plugin.py'], compute['agent'])
        self.assertEqual(['zstack-ui/virtual-orchestration/'], compute['ui'])
        self.assertEqual(['zstack-ui-server/virtual-resource/', 'zstack-ui-server/api/zstack/SetVmCleanTrafficAction.js'],
                         compute['bff'])
        self.assertIn('WEB-INF/lib/zstack-iam2-5.5.0.jar', own['modules']['iam2']['mn'])
        self.assertIn('WEB-INF/classes/springConfigXml/iam2.xml', own['modules']['iam2']['mn'])

    def test_missing_jar_is_refused(self):
        os.remove(os.path.join(self.war, 'WEB-INF/lib/compute-5.5.0.jar'))
        with self.assertRaises(ModuleError) as e:
            ownership(self.modules, self.ws, self.war, '5.5.48@aaaaaaaaaaaa')
        self.assertIn('compute-5.5.0.jar', str(e.exception))

    def test_file_owned_twice_is_refused(self):
        self.modules['modules']['iam2']['conf'].append('zstack/conf/springConfigXml/Kvm.xml')
        with self.assertRaises(ModuleError) as e:
            ownership(self.modules, self.ws, self.war, '5.5.48@aaaaaaaaaaaa')
        self.assertIn('compute', str(e.exception))
        self.assertIn('iam2', str(e.exception))

    def test_owner_of_source_paths(self):
        m, ws = self.modules, self.ws
        self.assertEqual('compute', owner_of(m, ws, 'zstack/compute/src/main/java/A.java'))
        self.assertEqual('compute', owner_of(m, ws, 'zstack-utility/kvmagent/kvmagent/plugins/vm_plugin.py'))
        self.assertEqual('compute', owner_of(m, ws, 'zstack-ui-next/packages/products/cloud/apps/virtual-orchestration/src/a.tsx'))
        self.assertEqual('compute', owner_of(m, ws, 'zstack-ui-next/packages/products/cloud/bff/src/virtual-resource/a.ts'))
        self.assertEqual('iam2', owner_of(m, ws, 'zstack/conf/db/modules/iam2/V1__x.sql'))
        self.assertEqual('iam2', owner_of(m, ws, 'zstack/premium/conf/springConfigXml/iam2.xml'))
        self.assertIsNone(owner_of(m, ws, 'zstack/header/src/main/java/B.java'))
        self.assertIsNone(owner_of(m, ws, 'zstack-utility/kvmagent/kvmagent/plugins/host_plugin.py'))
        self.assertEqual(RELEASE_ONLY, owner_of(m, ws, 'zstack/sdk/src/main/java/C.java'))
        self.assertEqual(RELEASE_ONLY, owner_of(m, ws, 'zstack/premium/iam2/src/main/java/D/APIXMsgDoc_zh_cn.groovy'))
        self.assertEqual(UI_SHARED, owner_of(m, ws, 'zstack-ui-next/packages/products/cloud/shared/gql/src/vm.ts'))
        self.assertIsNone(owner_of(m, ws, 'zstack-ui-next/packages/products/cloud/shared/mf-hub/src/mf-config.ts'))

    def test_runtime_shared_ui_package_is_core(self):
        self.assertIsNone(owner_of(self.modules, self.ws,
                                   'zstack-ui-next/packages/products/cloud/shared/design-biz/src/table.tsx'))

    def test_ownership_command_writes_the_table_into_the_war(self):
        path = os.path.join(self.tmp, 'modules.yaml')
        write(path, yaml.safe_dump(MODULES))
        write(os.path.join(self.war, 'VERSION'), 'ZStack 5.5.48\n')
        write(os.path.join(self.war, 'git-commit'), 'commit %s\n' % ('f' * 40))
        module_tool.main(['ownership', '--modules', path, '--workspace', self.ws, '--war', self.war])
        with open(os.path.join(self.war, 'WEB-INF/classes/modules/ownership.json')) as f:
            own = json.load(f)
        self.assertEqual('5.5.48@ffffffffffff', own['platformBuild'])
        self.assertEqual(['compute', 'iam2'], sorted(own['modules']))


GIT = ['git', '-c', 'user.name=t', '-c', 'user.email=t@t', '-c', 'commit.gpgsign=false']
REPOS = {'zstack': 'zstack', 'premium': 'zstack/premium', 'zstack-utility': 'zstack-utility',
         'zstack-ui-next': 'zstack-ui-next'}
UI = 'zstack-ui-next/packages/products/cloud/'
VM_BASE = {'org/zstack/compute/Vm.java': 'package org.zstack.compute;\npublic class Vm { }\n'}
VM_NEW = {'org/zstack/compute/Vm.java': 'package org.zstack.compute;\npublic class Vm { }\n',
          'org/zstack/compute/Helper.java': 'package org.zstack.compute;\npublic class Helper { public static void help() {} }\n'}
API_BASE = {'org/zstack/mevoco/Api.java': 'package org.zstack.mevoco;\npublic class Api { }\n'}
API_NEW = {'org/zstack/mevoco/Api.java': 'package org.zstack.mevoco;\n'
                                          'public class Api { void f() { org.zstack.compute.Helper.help(); } }\n'}


def git(repo, *args):
    return subprocess.check_output(GIT + list(args), cwd=repo).decode()


def tgz_members(path, members):
    with tarfile.open(path, 'w:gz') as tar:
        for name, text in sorted(members.items()):
            data = text.encode()
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mode = 0o644
            tar.addfile(info, io.BytesIO(data))


def compile_bytes(tmp):
    """org.zstack.compute.Gone without the method an older compile of it had."""
    jar = os.path.join(tmp, 'gone.jar')
    compile_jar(tmp, {'org/zstack/compute/Gone.java': 'package org.zstack.compute;\npublic class Gone { }\n'}, jar)
    with zipfile.ZipFile(jar) as z:
        return z.read('org/zstack/compute/Gone.class')


class FourRepos(unittest.TestCase):
    """Four git repos at a base commit, the war of that commit, and a new build of the commits made by a test."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.ws, self.base_war = workspace(self.tmp)
        self.modules = json.loads(json.dumps(MODULES))
        self.modules['modules']['mevoco'] = {'name': 'mevoco', 'maven': ['zstack/premium/mevoco']}
        ws = self.ws
        write(os.path.join(ws, 'zstack/.gitignore'), 'premium/\n')
        write(os.path.join(ws, 'zstack/premium/mevoco/pom.xml'), POM % ('premium', 'mevoco'))
        for f in ('zstack/compute/src/main/java/A.java', 'zstack/header/src/main/java/H.java',
                  'zstack/sdk/src/main/java/S.java', 'zstack/premium/iam2/src/main/java/I.java',
                  'zstack-utility/kvmagent/kvmagent/plugins/vm_plugin.py',
                  'zstack-utility/kvmagent/kvmagent/plugins/host_plugin.py',
                  UI + 'apps/virtual-orchestration/src/a.tsx', UI + 'shared/gql/src/vm.ts', UI + 'bff/src/virtual-resource/a.ts'):
            write(os.path.join(ws, f), 'base\n')
        for app in ('virtual-orchestration', 'network-resource'):
            write(os.path.join(ws, UI + 'apps', app, 'package.json'),
                  json.dumps({'name': app, 'dependencies': {'@zstack/gql-cloud': 'workspace:*'}}))
        for repo in ('zstack/premium', 'zstack', 'zstack-utility', 'zstack-ui-next'):
            git(os.path.join(ws, repo), 'init', '-q')
            git(os.path.join(ws, repo), 'add', '-A')
            git(os.path.join(ws, repo), 'commit', '-q', '-m', 'base')
        lib = os.path.join(self.base_war, 'WEB-INF/lib')
        compile_jar(self.tmp, VM_BASE, os.path.join(lib, 'compute-5.5.0.jar'))
        compile_jar(self.tmp, API_BASE, os.path.join(lib, 'mevoco-5.5.0.jar'))
        write(os.path.join(self.base_war, 'VERSION'), 'ZStack 5.5.48.157\n')
        write(os.path.join(self.base_war, 'platform-commits'), self.heads())
        self.agent = {'kvmagent-5.5.0/setup.py': 'setup\n', 'kvmagent-5.5.0/kvmagent/plugins/vm_plugin.py': 'base\n',
                      'kvmagent-5.5.0/kvmagent/plugins/host_plugin.py': 'base\n'}
        os.makedirs(os.path.join(self.base_war, 'WEB-INF/classes/ansible/kvm'))
        tgz_members(os.path.join(self.base_war, 'WEB-INF/classes/ansible/kvm/kvmagent-5.5.0.tar.gz'), self.agent)
        self.out = os.path.join(self.tmp, 'out')
        os.makedirs(self.out)

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def heads(self):
        return ''.join('%s %s\n' % (r, git(os.path.join(self.ws, d), 'rev-parse', 'HEAD').strip())
                       for r, d in sorted(REPOS.items()))

    def commit(self, files, message='change'):
        """Writes {workspace path: text} and commits each repo they are in."""
        touched = set()
        for path, text in files.items():
            write(os.path.join(self.ws, path), text)
            repo = 'zstack/premium' if path.startswith('zstack/premium/') else path.split('/')[0]
            touched.add(repo)
        for repo in touched:
            git(os.path.join(self.ws, repo), 'add', '-A')
            git(os.path.join(self.ws, repo), 'commit', '-q', '-m', message)

    def build(self, compute=None, mevoco=None, agent=None, migration=None):
        """The new war of the workspace heads: the base war with the given jars, kvmagent files and iam2 migration;
        and the UI package of the new build."""
        war = os.path.join(self.tmp, 'new-war')
        shutil.rmtree(war, ignore_errors=True)
        shutil.copytree(self.base_war, war)
        lib = os.path.join(war, 'WEB-INF/lib')
        if compute:
            compile_jar(self.tmp, compute, os.path.join(lib, 'compute-5.5.0.jar'), classpath=None)
        if mevoco:
            classes = os.path.join(self.tmp, 'cp')
            shutil.rmtree(classes, ignore_errors=True)
            with zipfile.ZipFile(os.path.join(lib, 'compute-5.5.0.jar')) as z:
                z.extractall(classes)
            compile_jar(self.tmp, mevoco, os.path.join(lib, 'mevoco-5.5.0.jar'), classpath=classes)
        members = dict(self.agent)
        members.update(dict(('kvmagent-5.5.0/' + k, v) for k, v in (agent or {}).items()))
        tgz_members(os.path.join(war, 'WEB-INF/classes/ansible/kvm/kvmagent-5.5.0.tar.gz'), members)
        if migration:
            write(os.path.join(war, 'WEB-INF/classes/db/modules/iam2/V1__x.sql'), migration)
        write(os.path.join(war, 'platform-commits'), self.heads())
        ui = os.path.join(self.tmp, 'ui.tgz')
        tgz_members(ui, {'zstack-ui/virtual-orchestration/index.js': 'new\n',
                         'zstack-ui/network-resource/index.js': 'new\n',
                         'zstack-ui/tenant-management/index.js': 'new\n',
                         'zstack-ui-server/advanced/project-management/a.js': 'new\n',
                         'zstack-ui-server/virtual-resource/a.js': 'new\n',
                         'zstack-ui-server/virtual-resource/a.js.map': '{}\n',
                         'zstack-ui-server/api/zstack/SetVmCleanTrafficAction.js': 'new\n',
                         'zstack-ui-server/main.js': 'new\n'})
        return war, ui

    def pack(self, names, war, ui):
        return pack_modules(self.modules, self.ws, self.base_war, war, ui, names, 1, self.out)

    @staticmethod
    def package(path):
        with tarfile.open(path, 'r:gz') as tar:
            files = dict((m.name, tar.extractfile(m).read()) for m in tar.getmembers() if m.isfile())
        return yaml.safe_load(files['plugin.yaml']), files



class TestPack(FourRepos):
    def test_change_outside_module_is_refused(self):
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/header/src/main/java/H.java': 'x\n'})
        with self.assertRaises(ModuleError) as e:
            self.pack(['compute'], *self.build())
        self.assertIn('zstack/header/src/main/java/H.java', str(e.exception))

    def test_change_of_other_module_needs_its_package(self):
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/premium/iam2/src/main/java/I.java': 'x\n'})
        with self.assertRaises(ModuleError) as e:
            self.pack(['compute'], *self.build())
        self.assertIn('iam2', str(e.exception))

    def test_release_only_change_is_reported_not_packed(self):
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/sdk/src/main/java/S.java': 'x\n'})
        (path,), report = self.pack(['compute'], *self.build())
        self.assertTrue(any('zstack/sdk/src/main/java/S.java' in r for r in report))
        _, files = self.package(path)
        self.assertFalse([n for n in files if 'sdk' in n])

    def test_ui_shared_change_lists_apps_of_other_modules(self):
        self.commit({UI + 'shared/gql/src/vm.ts': 'x\n'})
        _, report = self.pack(['compute'], *self.build())
        self.assertTrue(any('network-resource' in r for r in report))
        self.assertFalse(any('virtual-orchestration' in r for r in report))

    def test_package_carries_all_owned_files(self):
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n'}, 'compute change\n\nChange-Id: I%s' % ('1' * 40))
        (path,), _ = self.pack(['compute'], *self.build(compute=VM_NEW))
        desc, files = self.package(path)
        self.assertIn('mn/WEB-INF/lib/kvm-5.5.0.jar', files)
        self.assertIn('mn/WEB-INF/lib/compute-5.5.0.jar', files)
        self.assertIn('mn/WEB-INF/classes/springConfigXml/Kvm.xml', files)
        self.assertIn('ui/zstack-ui/virtual-orchestration/index.js', files)
        self.assertIn('ui/zstack-ui-server/virtual-resource/a.js.map', files)
        self.assertIn('ui/zstack-ui-server/api/zstack/SetVmCleanTrafficAction.js', files)
        self.assertNotIn('ui/zstack-ui-server/main.js', files)
        self.assertNotIn('ui/zstack-ui/network-resource/index.js', files)
        self.assertEqual(('compute-module', 'module', 'compute', '5.5.48.157.1', 'R'),
                         (desc['id'], desc['type'], desc['module'], desc['version'], desc['activation']))
        with open(os.path.join(self.base_war, 'platform-commits')) as f:
            base = dict(l.split() for l in f.read().splitlines())
        self.assertEqual([module_tool.zpkg_tool.platform_commits_build('5.5.48.157', ''.join(
            '%s %s\n' % kv for kv in base.items()))], desc['platform']['builds'])
        self.assertEqual(['I' + '1' * 40], desc['source']['zstack']['changes'])
        self.assertEqual(base['zstack'], desc['source']['zstack']['base'])
        self.assertIn('WEB-INF/lib/compute-5.5.0.jar', desc['owns']['mn'])
        self.assertEqual(path, os.path.join(self.out, 'compute-module-5.5.48.157.1.zpkg'))

    def test_module_package_carries_the_ui_slots_its_module_declares(self):
        self.modules['modules']['compute']['uiSlots'] = [{'slot': 'detail.tab', 'resource': 'VmInstance'}]
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/premium/iam2/src/main/java/I.java': 'x\n'})
        paths, _ = self.pack(['compute', 'iam2'], *self.build(compute=VM_NEW))
        descs = dict((d['module'], d) for d in (self.package(p)[0] for p in paths))
        self.assertEqual({'uiSlots': [{'slot': 'detail.tab', 'resource': 'VmInstance'}]}, descs['compute']['provides'])
        self.assertNotIn('provides', descs['iam2'])
        self.modules['modules']['compute']['uiSlots'] = [{'slot': 'detail.tab'}]
        with self.assertRaises(ModuleError) as e:
            self.pack(['compute'], *self.build(compute=VM_NEW))
        self.assertIn('uiSlots', str(e.exception))

    def test_ui_package_links_and_unowned_files_are_left_alone(self):
        # the product UI package is made with tar -C root ., and carries node_modules links pointing outside it
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n'})
        war, ui = self.build()
        with tarfile.open(ui, 'r:gz') as tar:
            members = [(m, tar.extractfile(m).read()) for m in tar.getmembers()]
        with tarfile.open(ui, 'w:gz') as tar:
            for m, data in members:
                m.name = './' + m.name
                tar.addfile(m, io.BytesIO(data))
            link = tarfile.TarInfo('./node_modules/.pnpm/node_modules/dashboard')
            link.type = tarfile.SYMTYPE
            link.linkname = '../../../../packages/products/cloud/apps/dashboard'
            tar.addfile(link)
        (path,), _ = self.pack(['compute'], war, ui)
        _, files = self.package(path)
        self.assertIn('ui/zstack-ui/virtual-orchestration/index.js', files)
        self.assertFalse([n for n in files if 'node_modules' in n])

    def test_references_inside_a_module_are_not_checked(self):
        # AspectJ leaves inner classes of the javac pass in the jar, referring to accessors the woven outer class no
        # longer has; they are never loaded, only references out of the module matter
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n'})
        war, ui = self.build(compute=VM_NEW)
        old = os.path.join(self.tmp, 'old.jar')
        compile_jar(self.tmp, {'org/zstack/compute/Gone.java': 'package org.zstack.compute;\n'
                                                               'public class Gone { public static void gone() {} }\n',
                               'org/zstack/compute/Stale.java': 'package org.zstack.compute;\n'
                                                                'class Stale { void s() { Gone.gone(); } }\n'}, old)
        jar = os.path.join(war, 'WEB-INF/lib/compute-5.5.0.jar')
        with zipfile.ZipFile(old) as z:
            stale = z.read('org/zstack/compute/Stale.class')
        with zipfile.ZipFile(jar, 'a') as z:
            z.writestr('org/zstack/compute/Stale.class', stale)
            z.writestr('org/zstack/compute/Gone.class', compile_bytes(self.tmp))
        (path,), _ = self.pack(['compute'], war, ui)
        self.assertTrue(path.endswith('compute-module-5.5.48.157.1.zpkg'))

    def test_agent_files_taken_from_war_kvmagent_tarball(self):
        self.commit({'zstack-utility/kvmagent/kvmagent/plugins/vm_plugin.py': 'new\n'})
        (path,), _ = self.pack(['compute'], *self.build(agent={'kvmagent/plugins/vm_plugin.py': 'new\n'}))
        _, files = self.package(path)
        self.assertEqual(b'new\n', files['agent/kvmagent/plugins/vm_plugin.py'])
        self.assertFalse([n for n in files if 'host_plugin' in n])

    def test_change_ids_and_patch_ids(self):
        repo = os.path.join(self.ws, 'zstack-ui-next')
        base = git(repo, 'rev-parse', 'HEAD').strip()
        self.commit({UI + 'apps/virtual-orchestration/src/a.tsx': 'one\n'}, 'with id\n\nChange-Id: I%s' % ('a' * 40))
        self.commit({UI + 'apps/virtual-orchestration/src/a.tsx': 'two\n'}, 'without id')
        head = git(repo, 'rev-parse', 'HEAD').strip()
        patch = subprocess.check_output('git show HEAD | git patch-id --stable', shell=True, cwd=repo).decode().split()[0]
        self.assertEqual(['I' + 'a' * 40, 'patch:' + patch], change_ids(repo, base, head))

    def test_non_idempotent_migration_is_refused(self):
        self.assertEqual([], non_idempotent_statements(
            'CALL ADD_COLUMN(\'A\', \'b\', \'int\', 1, NULL); CREATE TABLE IF NOT EXISTS `A` (x int);'))
        self.assertEqual(2, len(non_idempotent_statements('ALTER TABLE A ADD COLUMN b int; CREATE TABLE B (x int);')))
        self.commit({'zstack/conf/db/modules/iam2/V1__x.sql': 'CREATE TABLE B (x int);\n'})
        with self.assertRaises(ModuleError) as e:
            self.pack(['iam2'], *self.build(migration='CREATE TABLE B (x int);\n'))
        self.assertIn('CREATE TABLE B', str(e.exception))

    def test_requires_module_whose_new_members_are_used(self):
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/premium/mevoco/src/main/java/M.java': 'x\n'})
        paths, _ = self.pack(['compute', 'mevoco'], *self.build(compute=VM_NEW, mevoco=API_NEW))
        descs = dict((self.package(p)[0]['module'], self.package(p)[0]) for p in paths)
        self.assertEqual([{'module': 'compute', 'version': '>=5.5.48.157.1'}], descs['mevoco']['requires']['modules'])
        self.assertFalse((descs['compute'].get('requires') or {}).get('modules'))

    def test_requires_module_whose_class_is_only_in_a_signature(self):
        # Groovy closures and plain method parameters name a class in descriptors only
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/premium/mevoco/src/main/java/M.java': 'x\n'})
        signature = {'org/zstack/mevoco/Api.java': 'package org.zstack.mevoco;\n'
                                                   'public class Api { public void on(org.zstack.compute.Helper h) { } }\n'}
        paths, _ = self.pack(['compute', 'mevoco'], *self.build(compute=VM_NEW, mevoco=signature))
        descs = dict((self.package(p)[0]['module'], self.package(p)[0]) for p in paths)
        self.assertEqual([{'module': 'compute', 'version': '>=5.5.48.157.1'}], descs['mevoco']['requires']['modules'])

    def pack_groovy_reader(self, prop):
        """compute's Data gains accountUuid; mevoco's Groovy Reader reads data.<prop>. The descriptors by module."""
        if not groovy_jar():
            self.skipTest('no groovy-all under ZPKG_TEST_M2_REPO')
        old_data = {'org/zstack/compute/Data.java': 'package org.zstack.compute;\npublic class Data {\n'
                    '    public String name;\n}\n'}
        new_data = {'org/zstack/compute/Data.java': 'package org.zstack.compute;\npublic class Data {\n'
                    '    public String name;\n    private String accountUuid;\n'
                    '    public String getAccountUuid() { return accountUuid; }\n}\n'}
        compile_jar(self.tmp, dict(VM_BASE, **old_data), os.path.join(self.base_war, 'WEB-INF/lib/compute-5.5.0.jar'))
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/premium/mevoco/src/main/java/M.java': 'x\n'})
        reader = {'org/zstack/mevoco/Reader.groovy': 'package org.zstack.mevoco\nimport org.zstack.compute.Data\n'
                  'class Reader {\n    String read(Data data) { return data.%s }\n}\n' % prop}
        paths, _ = self.pack(['compute', 'mevoco'], *self.build(compute=dict(VM_BASE, **new_data), mevoco=reader))
        return dict((self.package(p)[0]['module'], self.package(p)[0]) for p in paths)

    def test_requires_module_whose_new_field_a_groovy_class_reads(self):
        # a Groovy class reads a property by name at run time: data.accountUuid needs compute's new Data
        descs = self.pack_groovy_reader('accountUuid')
        self.assertEqual([{'module': 'compute', 'version': '>=5.5.48.157.1'}], descs['mevoco']['requires']['modules'])

    def test_groovy_class_reading_a_property_the_platform_has_requires_nothing(self):
        self.assertFalse((self.pack_groovy_reader('name')['mevoco'].get('requires') or {}).get('modules'))

    UNINSTALL = {'inUseQueries': [{'sql': "SELECT name FROM IAM2ProjectVO WHERE retire LIKE '% lifetime %'",
                                   'message': 'change the policy of {rows} first'}],
                 'cleanup': ["DELETE FROM EventSubscriptionVO WHERE name = 'project retire'"]}

    def pack_iam2_with_uninstall(self, spec):
        self.commit({'zstack/conf/db/modules/iam2/uninstall.yaml': yaml.safe_dump(spec)})
        war, ui = self.build()
        write(os.path.join(war, 'WEB-INF/classes/db/modules/iam2/uninstall.yaml'), yaml.safe_dump(spec))
        return self.pack(['iam2'], war, ui)

    def test_module_uninstall_yaml_goes_into_lifecycle(self):
        paths, _ = self.pack_iam2_with_uninstall(self.UNINSTALL)
        self.assertEqual(self.UNINSTALL, self.package(paths[0])[0]['lifecycle'])

    def test_bad_uninstall_yaml_refuses_pack(self):
        for spec in (dict(self.UNINSTALL, cleanup=["UPDATE EventSubscriptionVO SET name = 'x'"]),
                     dict(self.UNINSTALL, inUseQueries=[{'sql': 'DELETE FROM IAM2ProjectVO', 'message': 'm'}]),
                     dict(self.UNINSTALL, inUseQueries=[{'sql': 'SELECT `name` FROM IAM2ProjectVO', 'message': 'm'}]),
                     {'inUse': ['IAM2ProjectVO']}):
            with self.assertRaises(ModuleError) as e:
                self.pack_iam2_with_uninstall(spec)
            self.assertIn('uninstall.yaml', str(e.exception))

    def test_requires_module_the_author_declares(self):
        # what no scan sees (a Groovy def, a property of a super class) is declared when packing
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/premium/mevoco/src/main/java/M.java': 'x\n'})
        war, ui = self.build(compute=VM_NEW)
        paths, _ = pack_modules(self.modules, self.ws, self.base_war, war, ui, ['compute', 'mevoco'], 1, self.out,
                                declared={'mevoco': ['compute']})
        descs = dict((self.package(p)[0]['module'], self.package(p)[0]) for p in paths)
        self.assertEqual([{'module': 'compute', 'version': '>=5.5.48.157.1'}], descs['mevoco']['requires']['modules'])
        for declared in ({'mevoco': ['iam2']}, {'iam2': ['compute']}):
            with self.assertRaises(ModuleError) as e:
                pack_modules(self.modules, self.ws, self.base_war, war, ui, ['compute', 'mevoco'], 1, self.out,
                             declared=declared)
            self.assertIn('pack', str(e.exception))

    def test_modules_requiring_each_other_are_refused(self):
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n', 'zstack/premium/mevoco/src/main/java/M.java': 'x\n'})
        war, ui = self.build()
        # compute's new jar refers to a class only mevoco's new jar has, and mevoco's to one only compute's has
        compile_jar(self.tmp, {'org/zstack/mevoco/Tool.java': 'package org.zstack.mevoco;\npublic class Tool { public static void t() {} }\n',
                               'org/zstack/mevoco/Api.java': 'package org.zstack.mevoco;\npublic class Api { }\n'},
                    os.path.join(self.tmp, 'tool.jar'))
        classes = os.path.join(self.tmp, 'cp2')
        for jar in (os.path.join(self.tmp, 'tool.jar'),):
            with zipfile.ZipFile(jar) as z:
                z.extractall(classes)
        compile_jar(self.tmp, dict(VM_NEW, **{'org/zstack/compute/Use.java': 'package org.zstack.compute;\n'
                                              'public class Use { void u() { org.zstack.mevoco.Tool.t(); } }\n'}),
                    os.path.join(war, 'WEB-INF/lib/compute-5.5.0.jar'), classpath=classes)
        compile_jar(self.tmp, dict(API_NEW, **{'org/zstack/mevoco/Tool.java': 'package org.zstack.mevoco;\n'
                                               'public class Tool { public static void t() {} }\n'}),
                    os.path.join(war, 'WEB-INF/lib/mevoco-5.5.0.jar'), classpath=os.path.join(war, 'WEB-INF/lib/compute-5.5.0.jar'))
        with self.assertRaises(ModuleError) as e:
            self.pack(['compute', 'mevoco'], war, ui)
        self.assertIn('each other', str(e.exception))


class TestRelease(FourRepos):
    def entry_package(self, changes, base=None):
        """A module package whose source lists the changes {repo: [change]}."""
        source = {}
        for repo, d in REPOS.items():
            head = git(os.path.join(self.ws, d), 'rev-parse', 'HEAD').strip()
            source[repo] = {'base': (base or {}).get(repo, head), 'head': head, 'changes': changes.get(repo, [])}
        desc = {'id': 'compute-module', 'type': 'module', 'module': 'compute', 'version': '5.5.48.157.1',
                'platform': {'builds': ['5.5.48.157@aaaaaaaaaaaa']}, 'source': source}
        path = os.path.join(self.out, 'compute-module-%d.zpkg' % len(os.listdir(self.out)))
        tgz_members(path, {'plugin.yaml': yaml.safe_dump(desc)})
        return path

    def refs(self):
        return dict((r, 'HEAD') for r in REPOS)

    def test_register_is_idempotent(self):
        registry = os.path.join(self.tmp, 'delivered.yaml')
        path = self.entry_package({})
        self.assertTrue(register(registry, path, 'acme'))
        self.assertFalse(register(registry, path, 'acme'))
        with open(registry) as f:
            entries = yaml.safe_load(f)['packages']
        self.assertEqual(1, len(entries))
        self.assertEqual(('compute', '5.5.48.157.1', 'acme', module_tool.zpkg_tool.sha256_of(path)),
                         (entries[0]['module'], entries[0]['version'], entries[0]['customer'], entries[0]['sha256']))

    def test_release_check_passes_when_change_ids_present(self):
        self.commit({'zstack/compute/src/main/java/A.java': 'x\n'}, 'compute\n\nChange-Id: I%s' % ('2' * 40))
        registry = os.path.join(self.tmp, 'delivered.yaml')
        register(registry, self.entry_package({'zstack': ['I' + '2' * 40]}), 'acme')
        included, missing = release_check(registry, self.ws, self.refs())
        self.assertEqual([], missing)
        self.assertEqual(['compute'], [p['module'] for p in included])

    def test_cherry_picked_ui_commit_matches_by_patch_id(self):
        repo = os.path.join(self.ws, 'zstack-ui-next')
        base = git(repo, 'rev-parse', 'HEAD').strip()
        git(repo, 'checkout', '-q', '-b', 'dev')
        self.commit({UI + 'apps/virtual-orchestration/src/a.tsx': 'page\n'}, 'feat: page')
        picked = git(repo, 'rev-parse', 'HEAD').strip()
        ids = change_ids(repo, base, picked)
        git(repo, 'checkout', '-q', '-')
        self.commit({UI + 'shared/gql/src/vm.ts': 'other\n'}, 'other change first')
        git(repo, *['cherry-pick', picked])
        self.assertNotEqual(picked, git(repo, 'rev-parse', 'HEAD').strip())
        registry = os.path.join(self.tmp, 'delivered.yaml')
        register(registry, self.entry_package({'zstack-ui-next': ids}, base={'zstack-ui-next': base}), 'acme')
        included, missing = release_check(registry, self.ws, self.refs())
        self.assertEqual([], missing)
        self.assertEqual(1, len(included))

    def test_missing_change_fails_and_names_package(self):
        registry = os.path.join(self.tmp, 'delivered.yaml')
        register(registry, self.entry_package({'premium': ['I' + '3' * 40]}), 'acme')
        included, missing = release_check(registry, self.ws, self.refs())
        self.assertEqual([], included)
        self.assertEqual(1, len(missing))
        for word in ('compute', '5.5.48.157.1', 'acme', 'premium', 'I' + '3' * 40):
            self.assertIn(word, missing[0])

    def test_release_keeps_original_migration_and_excludes_transferred_tables(self):
        registry = os.path.join(self.tmp, 'delivered.yaml')
        original = 'CREATE TABLE KeyVO (uuid CHAR(32));'
        catalog = {'keys': {'id': 'keys', 'tables': {'KeyVO': {'uuid': 'char(32)'}},
                            'platformMigrations': {'V1__schema.sql': module_tool.hashlib.sha256(original.encode()).hexdigest()}}}
        self.commit({'zstack/conf/adoptableModules.yaml': yaml.safe_dump(catalog),
                     'zstack/conf/db/upgrade/V1__schema.sql': original})
        self.assertEqual(([], []), release_check(registry, self.ws, self.refs()))
        self.commit({'zstack/conf/db/upgrade/V1__schema.sql': original + ' DROP TABLE KeyVO;',
                     'zstack/conf/db/upgrade/V2__schema.sql': "CALL ADD_COLUMN('KeyVO', 'n', 'int');"})
        _, missing = release_check(registry, self.ws, self.refs())
        self.assertEqual(2, len(missing))
        self.assertIn('changed platform migration', missing[0])
        self.assertIn('adopted by keys', missing[1])

    def test_unmerged_module_migration_fails(self):
        self.commit({'zstack/conf/db/modules/iam2/V1__x.sql': 'CREATE TABLE IF NOT EXISTS `A` (\n  `x` int\n);\n'})
        registry = os.path.join(self.tmp, 'delivered.yaml')
        _, missing = release_check(registry, self.ws, self.refs())
        self.assertEqual(1, len(missing))
        self.assertIn('V1__x.sql', missing[0])
        self.commit({'zstack/conf/db/upgrade/V5.5.48.4__schema.sql': 'CREATE TABLE IF NOT EXISTS `A` ( `x` int );\n'})
        self.assertEqual(([], []), release_check(registry, self.ws, self.refs()))


if __name__ == '__main__':
    unittest.main()
