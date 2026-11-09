import json
import os
import shutil
import tempfile
import unittest

import yaml

import module_tool
from module_tool import ModuleError, RELEASE_ONLY, UI_SHARED, load_modules, owner_of, ownership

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


if __name__ == '__main__':
    unittest.main()
