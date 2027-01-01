import glob
import hashlib
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
import unittest.mock as mock
import xml.etree.ElementTree as ET
import zipfile

import yaml

import zpkg_tool

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
BUILD = '5.5.0@000000000000'


def make_class(name, strings=(), supers=(), flags=0x21, annotations=(), methods=()):
    """A class file with just enough of a constant pool for zpkg_tool to read; supers: the super class, then the
    interfaces; flags: its access flags; annotations: the descriptors of the annotations on the class, or
    (descriptor, the class its value names) or (descriptor, {element: text}); methods:
    (access flags, name, descriptor) of its methods, without code."""
    pool = []

    def utf8(text):
        data = text.replace('.', '/').encode('utf-8')
        pool.append(b'\x01' + struct.pack('>H', len(data)) + data)
        return len(pool)

    def cls(text):
        index = utf8(text)
        pool.append(b'\x07' + struct.pack('>H', index))
        return len(pool)
    this = cls(name)
    refs = [cls(n) for n in supers]
    for s in strings:
        data = s.encode('utf-8')
        pool.append(b'\x01' + struct.pack('>H', len(data)) + data)
    members = b''.join(struct.pack('>HHHH', f, utf8(n), utf8(d), 0) for f, n, d in methods)
    attributes = b''
    if annotations:
        body = struct.pack('>H', len(annotations))
        for a in annotations:
            if isinstance(a, tuple) and isinstance(a[1], dict):
                body += struct.pack('>HH', utf8(a[0]), len(a[1]))
                body += b''.join(struct.pack('>HcH', utf8(key), b's', utf8(text)) for key, text in a[1].items())
            elif isinstance(a, tuple):
                body += struct.pack('>HHHcH', utf8(a[0]), 1, utf8('value'), b'c', utf8('L%s;' % a[1]))
            else:
                body += struct.pack('>HH', utf8(a), 0)
        attributes = struct.pack('>HI', utf8('RuntimeVisibleAnnotations'), len(body)) + body
    head = b'\xca\xfe\xba\xbe' + struct.pack('>HHH', 0, 52, len(pool) + 1)
    interfaces = refs[1:]
    return head + b''.join(pool) + struct.pack('>HHH', flags, this, refs[0] if refs else 0) + \
        struct.pack('>H', len(interfaces)) + b''.join(struct.pack('>H', i) for i in interfaces) + \
        struct.pack('>HH', 0, len(methods)) + members + struct.pack('>H', 1 if annotations else 0) + attributes


def plugin_class(name, annotation, methods, base):
    """A class file of the plugin with an annotation (or none), the methods given and a super class."""
    return make_class(name, (), (base,), annotations=(annotation,) if annotation else (), methods=methods)




def beside(test, variable, *names):
    """A repository beside this one, or where the variable says; the test is skipped without it."""
    for path in [os.environ.get(variable)] + [os.path.join(os.path.dirname(REPO), name) for name in names]:
        if path and os.path.isdir(path):
            return path
    test.skipTest('%s is not checked out beside this repository, name it in %s' % (names[0], variable))


def add_installer(test, war):
    """Puts the zstack-ctl of zstack-utility, and the modules a plugin may use on the hosts, into a platform, as the build
    of the platform does."""
    utility = beside(test, 'ZPKG_TEST_UTILITY_REPO', 'zstack-utility')
    files = ['zstackctl/feature_plugin.py', 'zstacklib/utils/__init__.py', 'zstacklib/utils/plugin.py']
    files += [name.replace('.', '/') + '.py' for name in zpkg_tool.AGENT_ALLOWED_MODULES]
    for project, folder in (('zstackctl', 'tools'), ('kvmagent', 'ansible/kvm'), ('zstacklib', 'ansible/zstacklib')):
        folder = os.path.join(war, 'WEB-INF', 'classes', folder)
        os.makedirs(folder)
        with tarfile.open(os.path.join(folder, project + '-5.7.0.tar.gz'), 'w:gz', compresslevel=1) as tar:
            for f in (f for f in files if f.startswith(project + '/')):
                tar.add(os.path.join(utility, project, f), '%s-5.7.0/%s' % (project, f))


def add_page(war):
    """Puts a page into a platform: one style class, and a page server that answers for the uuid of a VM."""
    rules = zpkg_tool.installer_rules(war)
    with open(os.path.join(war, 'WEB-INF', 'classes', 'tools', 'zstack_ui.bin'), 'wb') as out:
        out.write(b'#!/bin/bash\nexit 1\n')
        with tarfile.open(fileobj=out, mode='w:gz') as tar:
            for name, text in ((rules.UI_PLACES, '{}'),
                               ('zstack-ui/mf-manifest.json', json.dumps({'shared': [{'name': 'react', 'version': '19.3.1'}]})),
                               ('zstack-ui/0c.a8.css', '.flex{display:flex}'),
                               (rules.UI_SCHEMA, 'type Query {\n  vm(id: ID!): Vm\n}\n\ntype Vm {\n  uuid: ID!\n}\n')):
                zpkg_tool._add_bytes(tar, './' + name, text.encode())
    zpkg_tool.platform_page.cache_clear()


class CheckCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.war = os.path.join(self.tmp, 'war')
        self.platform = os.path.join(self.war, 'WEB-INF', 'lib')
        os.makedirs(self.platform)
        for jar in ('header-5.5.0.jar', 'compute-5.5.0.jar', 'gson-2.8.5.jar'):
            open(os.path.join(self.platform, jar), 'w').close()
        add_installer(self, self.war)

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def platform_has(self, *names):
        jar = os.path.join(self.platform, 'header-5.5.0.jar')
        with zipfile.ZipFile(jar, 'a' if zipfile.is_zipfile(jar) else 'w') as z:
            for n in names:
                z.writestr(n.replace('.', '/') + '.class', make_class(n))

    def platform_classes(self, classes):
        """{name: (strings, supers, flags[, annotations[, methods]])} into the platform's header jar."""
        jar = os.path.join(self.platform, 'header-5.5.0.jar')
        with zipfile.ZipFile(jar, 'a' if zipfile.is_zipfile(jar) else 'w') as z:
            for n, spec in classes.items():
                z.writestr(n.replace('.', '/') + '.class', make_class(n, *spec))

    def run_check(self, refs=(), classes=None, desc=None, plugin_jars=(), global_configs=None, supers=None,
                  class_files=None, migrations=None, files=None):
        stage = os.path.join(self.tmp, 'stage')
        shutil.rmtree(stage, ignore_errors=True)
        os.makedirs(os.path.join(stage, 'lib'))
        d = {'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.0'}, 'mn': {'entities': []}}
        d.update(desc or {})
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump(d, f)
        with zipfile.ZipFile(os.path.join(stage, 'lib', 'tpm-1.0.0.jar'), 'w') as jar:
            for name, strings in (classes or {'org.zstack.tpm.TpmManager': ()}).items():
                jar.writestr(name.replace('.', '/') + '.class', make_class(name, strings, (supers or {}).get(name, ())))
            for name, data in (class_files or {}).items():
                jar.writestr(name.replace('.', '/') + '.class', data)
        for j in plugin_jars:
            open(os.path.join(stage, 'lib', j), 'w').close()
        for name, content in (migrations or {}).items():
            os.makedirs(os.path.join(stage, 'db'), exist_ok=True)
            with open(os.path.join(stage, 'db', name), 'w') as f:
                f.write(content)
        for name, content in (global_configs or {}).items():
            os.makedirs(os.path.join(stage, 'classes', 'globalConfig'), exist_ok=True)
            with open(os.path.join(stage, 'classes', 'globalConfig', name), 'w') as f:
                f.write(content)
        for path, content in (files or {}).items():
            os.makedirs(os.path.dirname(os.path.join(stage, path)), exist_ok=True)
            with open(os.path.join(stage, path), 'w') as f:
                f.write(content)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        with open(jdeps, 'w') as f:
            f.write('tpm-1.0.0.jar -> %s/header-5.5.0.jar\n   org.zstack.tpm.TpmManager (tpm-1.0.0.jar)\n' % self.platform)
            f.write('      -> java.lang.Object\n')
            for r in refs:
                jar = 'compute-5.5.0.jar' if r.startswith('org.zstack.compute') else 'header-5.5.0.jar'
                f.write('      -> %s    %s\n' % (r, jar))
        return zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps})


class TestCheck(CheckCase):
    def test_the_rules_of_the_platforms_zstack_ctl_apply(self):
        # one for each step of what it looks at before it installs a package
        agent = {'agent/kvmagent/tpm.py': '# ' + os.urandom(12 << 20).hex()}
        for reason, desc, more in (
                ('plugin.yaml is missing requires.contract', {'requires': {}}, {}),
                ('the package has files under ui/ but plugin.yaml declares no ui part', {}, {'files': {'ui/slots.json': '[]'}}),
                ('compressed, over the 10 MB limit', {'kvmagent': {'plugins': 'agent/kvmagent/'}}, {'files': agent}),
                ('lifecycle.inUse is no longer supported', {'lifecycle': {'inUse': ['TpmVO']}}, {}),
                ('creates a table outside the zstack database', {}, {'migrations': {'V1.sql': 'CREATE TABLE other.TpmVO (x int);'}}),
                ('changes table HostEO, which the package does not create', {}, {'migrations': {'V1.sql': 'DROP TABLE HostEO;'}}),
                ('lifecycle.cleanup takes one DELETE', {'lifecycle': {'cleanup': ['DELETE FROM SystemTagVO']}}, {})):
            problems = self.run_check(desc=desc, **more)
            self.assertEqual([True], [reason in problem for problem in problems], (reason, problems))

    def test_a_platform_without_an_installer_of_plugins_is_named(self):
        shutil.rmtree(os.path.join(self.war, 'WEB-INF', 'classes'))
        with self.assertRaisesRegex(SystemExit, 'no zstack-ctl that installs plugins in .*/war/WEB-INF/classes/tools'):
            self.run_check()

    def test_a_problem_names_the_platform_when_there_are_two(self):
        self.run_check(desc={'activation': 'R'})
        stage, builds = os.path.join(self.tmp, 'stage'), {BUILD: self.war, '5.6.0@111111111111': self.war}
        self.assertEqual(['[%s] activation must be H' % build for build in sorted(builds)], zpkg_tool.check(stage, builds))

    def test_later_migrations_leave_the_version_before_working(self):
        # it runs on the new tables until its node has switched, and again after an undone upgrade
        added = """-- DROP TABLE TpmVO;
CREATE TABLE IF NOT EXISTS TpmKeyVO (uuid varchar(32) NOT NULL, PRIMARY KEY (uuid), UNIQUE KEY (uuid));
CREATE TEMPORARY TABLE Seen AS SELECT uuid FROM TpmVO; DROP TEMPORARY TABLE Seen;
ALTER TABLE `TpmVO` ADD COLUMN `name` varchar(255) DEFAULT NULL, ADD COLUMN state varchar(32) NOT NULL DEFAULT 'On';
ALTER TABLE TpmVO ADD INDEX idxName (name), DROP INDEX idxOld, DROP FOREIGN KEY fkOld, MODIFY note varchar(2048) NOT NULL;
ALTER TABLE TpmVO ADD CONSTRAINT fkKey FOREIGN KEY (`keyUuid`) REFERENCES TpmKeyVO (`uuid`) ON DELETE CASCADE;
CALL ADD_COLUMN('TpmVO', 'z', 'varchar(32)', 1, NULL);
CALL CREATE_INDEX('TpmVO', 'idxZ', 'z');
INSERT INTO TpmVO (uuid, name) VALUES ('a', 'DROP TABLE x; rename table y');
"""
        bad = ['DROP TABLE TpmVO', 'drop view if exists TpmVO', 'ALTER TABLE TpmVO DROP COLUMN name',
               'ALTER TABLE TpmVO ADD COLUMN a int, DROP name',
               'ALTER TABLE TpmVO RENAME COLUMN name TO label', 'ALTER TABLE TpmVO CHANGE name name varchar(64)',
               'ALTER TABLE `TpmVO` ADD COLUMN `size` bigint NOT NULL', 'ALTER TABLE TpmVO ADD size decimal(10, 2) NOT NULL',
               'ALTER TABLE TpmVO ADD UNIQUE KEY (name)', 'ALTER TABLE TpmVO ADD CONSTRAINT ukName UNIQUE (name)',
               'CREATE UNIQUE INDEX ukName ON TpmVO (name)', "CALL DROP_COLUMN('TpmVO', 'name')",
               'CREATE PROCEDURE p() BEGIN ALTER TABLE TpmVO DROP name', 'END']
        first = 'CREATE TABLE IF NOT EXISTS TpmVO (uuid varchar(32));\n'
        script = ';\n'.join(bad) + ';\n'
        self.assertEqual([], self.run_check(migrations={'V1__tpm.sql': first + script, 'V2__tpm.sql': added}))
        # flyway runs V2 before V10
        problems = self.run_check(migrations={'V10__tpm.sql': script, 'V2__tpm.sql': first})
        self.assertEqual([('earlier-version: V10__tpm.sql', s) for s in bad if s != 'END'],
                         [(p.rsplit(': the version before', 1)[0], p.rsplit('have a default: ', 1)[1]) for p in problems])

    def test_a_malformed_lifecycle_is_a_problem(self):
        for lifecycle, problem in ((['inUseQueries'], "lifecycle must be a map: ['inUseQueries']"),
                                   ('cleanup', 'lifecycle must be a map: cleanup'),
                                   ({'inUseQueries': 'SELECT 1'}, 'lifecycle.inUseQueries must be a list: SELECT 1'),
                                   ({'inUseQueries': 3}, 'lifecycle.inUseQueries must be a list: 3'),
                                   ({'usedBy': 'SELECT 1'}, 'lifecycle.usedBy must be a list: SELECT 1'),
                                   ({'cleanup': 'DELETE FROM TpmVO'}, 'lifecycle.cleanup must be a list: DELETE FROM TpmVO'),
                                   ({'cleanup': 3}, 'lifecycle.cleanup must be a list: 3')):
            self.assertEqual([problem], self.run_check(desc={'lifecycle': lifecycle}), lifecycle)

    def test_jdk_reference_is_not_checked(self):
        self.assertEqual([], self.run_check())

    def test_error_code_prefix(self):
        classes = {'org.zstack.tpm.TpmErrors': ('ORG_ZSTACK_PLUGIN_TPM_10000', 'ORG_ZSTACK_CORE_PLUGIN_10002')}
        self.assertEqual(['error-code-prefix: ORG_ZSTACK_CORE_PLUGIN_10002'], self.run_check(classes=classes))

    def test_the_files_plugin_yaml_names_are_in_the_package(self):
        jar, config = 'lib/tpm-1.0.0.jar', 'classes/pluginSpringConfigXml/tpm.xml'
        self.assertEqual([], self.run_check(desc={'mn': {'jars': [jar]}}))
        self.assertEqual(['lib/gone.jar in mn.jars is not in the package', config + ' in mn.config is not in the package'],
                         self.run_check(desc={'mn': {'jars': [jar, 'lib/gone.jar'], 'config': [config]}}))

    def test_error_code_prefix_of_hyphenated_id(self):
        classes = {'org.zstack.fm.Errors': ('ORG_ZSTACK_PLUGIN_FLOW_METER_10000',)}
        self.assertEqual([], self.run_check(classes=classes, desc={'id': 'flow-meter'}))

    def test_id_cannot_claim_a_platform_config_category(self):
        folder = os.path.join(self.war, 'WEB-INF', 'classes', 'globalConfig')
        os.makedirs(folder)
        with open(os.path.join(folder, 'unrelated-name.xml'), 'w') as f:
            f.write(self._secret_config(category='  tpm  '))
        self.assertEqual(['platform-config-category: tpm'], self.run_check())
        self.assertEqual([], self.run_check(desc={'id': 'another'}))

    def test_config_category(self):
        xml = ('<globalConfig xmlns="http://zstack.org/schema/zstack"><config><category>tpm</category></config>'
               '<config><category>vm</category></config></globalConfig>')
        self.assertEqual(['config-category: tpm.xml: vm'], self.run_check(global_configs={'tpm.xml': xml}))

    def _secret_config(self, type='java.lang.String', default='', value='', secret='true', category='tpm'):
        return ('<globalConfig xmlns="http://zstack.org/schema/zstack"><config><name>key</name>'
                '<category>%s</category><type>%s</type><defaultValue>%s</defaultValue><value>%s</value>'
                '<secret>%s</secret></config></globalConfig>' % (category, type, default, value, secret))

    def test_config_secret_rules(self):
        # a plugin may declare a String config secret with no default or value
        self.assertEqual([], self.run_check(global_configs={'tpm.xml': self._secret_config()}))

        # a secret config must be of type java.lang.String
        self.assertEqual(['config-secret: tpm.xml: the config tpm.key is declared secret'
                          ' and must be of type java.lang.String'],
                         self.run_check(global_configs={'tpm.xml': self._secret_config(type='java.lang.Integer')}))

        # a secret config may not give a default or a value
        msg = ('config-secret: tpm.xml: the config tpm.key is declared secret and may not give a default'
               ' or a value: the package holds them in clear')
        self.assertEqual([msg], self.run_check(global_configs={'tpm.xml': self._secret_config(default='x')}))
        self.assertEqual([msg], self.run_check(global_configs={'tpm.xml': self._secret_config(value='x')}))

        # a config not declared secret is unaffected by the rules
        self.assertEqual([], self.run_check(global_configs={
            'tpm.xml': self._secret_config(type='java.lang.Integer', default='3', value='5', secret='false')}))

        # the element is read as the node's XML reader reads an xsd:boolean: '1' (and ' 1 ') is true
        self.assertEqual([msg], self.run_check(global_configs={'tpm.xml': self._secret_config(default='x', secret='1')}))
        self.assertEqual([msg], self.run_check(global_configs={'tpm.xml': self._secret_config(default='x',
                                                                                              secret=' 1 ')}))
        # and, as the node, 'TRUE' is not true: such a config is an ordinary one
        self.assertEqual([], self.run_check(global_configs={
            'tpm.xml': self._secret_config(type='java.lang.Integer', default='3', value='5', secret='TRUE')}))

    def test_undeclared_entity(self):
        classes = {'org.zstack.tpm.VmTpmVO': ('Ljavax/persistence/Entity;',),
                   'org.zstack.tpm.TpmKeyVO': ('Ljavax/persistence/Entity;',)}
        problems = self.run_check(classes=classes, desc={'mn': {'entities': ['org.zstack.tpm.VmTpmVO']}})
        self.assertEqual(['undeclared-entity: org.zstack.tpm.TpmKeyVO'], problems)

    def test_entity_named_like_a_platform_entity_is_refused(self):
        # JPQL names entities by their simple names, a feature plugin's must not take the platform's
        with zipfile.ZipFile(os.path.join(self.platform, 'header-5.5.0.jar'), 'w') as jar:
            jar.writestr('org/zstack/header/vm/VmInstanceVO.class',
                         make_class('org.zstack.header.vm.VmInstanceVO', (zpkg_tool.ENTITY,)))
        classes = {'org.zstack.tpm.VmInstanceVO': (zpkg_tool.ENTITY,), 'org.zstack.tpm.TpmKeyVO': (zpkg_tool.ENTITY,)}
        problems = self.run_check(classes=classes, desc={'mn': {'entities': sorted(classes)}})
        self.assertEqual(['entity-name-taken: org.zstack.tpm.VmInstanceVO'], problems)

    def test_what_the_platform_takes_only_at_its_start_is_refused(self):
        classes = {'org.zstack.tpm.TpmNamespace': (),
                   'org.zstack.tpm.TpmMetrics': ()}
        supers = {'org.zstack.tpm.TpmNamespace': ['org.zstack.zwatch.namespace.AbstractNamespace'],
                  'org.zstack.tpm.TpmMetrics': ['java.lang.Object', 'org.zstack.zwatch.datatype.Namespace']}
        self.platform_has('org.zstack.zwatch.namespace.AbstractNamespace', 'org.zstack.zwatch.datatype.Namespace')
        self.assertEqual(['contract-startup-registration: org.zstack.tpm.TpmMetrics (zwatch namespace)',
                          'contract-startup-registration: org.zstack.tpm.TpmNamespace (zwatch namespace)'],
                         self.run_check(classes=classes, supers=supers))

    def test_write_api_paths_must_start_with_the_plugin_id(self):
        # the upgrade gate holds and the UI channel lets through only writes under /<plugin id>/
        javac = shutil.which('javac')
        if not javac:
            self.skipTest('javac is not on PATH')
        src = os.path.join(self.tmp, 'src')
        sources = {
            'org/zstack/header/rest/RestRequest.java':
                'package org.zstack.header.rest;\n'
                '@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n'
                'public @interface RestRequest { String path(); String[] optionalPaths() default {};\n'
                '    org.springframework.http.HttpMethod method(); Class responseClass(); }\n',
            'org/springframework/http/HttpMethod.java':
                'package org.springframework.http;\n'
                'public enum HttpMethod { GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS, TRACE }\n',
        }
        apis = {'APICreateTpmKeyMsg': 'path = "/tpm/keys", method = HttpMethod.POST',
                'APIAttachTpmMsg': 'path = "/hosts/{uuid}/tpm", method = HttpMethod.PUT',
                'APIGetHostTpmMsg': 'path = "/hosts/{uuid}/tpm", method = HttpMethod.GET',
                'APIDeleteTpmKeyMsg': 'path = "/tpm/keys/{uuid}", optionalPaths = {"/keys/{uuid}"}, method = HttpMethod.DELETE'}
        for name, args in apis.items():
            sources['org/zstack/tpm/%s.java' % name] = (
                'package org.zstack.tpm;\nimport org.springframework.http.HttpMethod;\n'
                'import org.zstack.header.rest.RestRequest;\n'
                '@RestRequest(%s, responseClass = Object.class)\n'
                'public class %s { @Deprecated private String uuid; public String getUuid() { return uuid; } }\n' % (args, name))
        for path, text in sources.items():
            os.makedirs(os.path.dirname(os.path.join(src, path)), exist_ok=True)
            with open(os.path.join(src, path), 'w') as f:
                f.write(text)
        out = os.path.join(self.tmp, 'classes')
        os.makedirs(out)
        subprocess.check_call([javac, '-d', out] + [os.path.join(src, p) for p in sources])
        class_files = {}
        for name in apis:
            with open(os.path.join(out, 'org', 'zstack', 'tpm', name + '.class'), 'rb') as f:
                class_files['org.zstack.tpm.' + name] = f.read()
        self.assertEqual(['write-path-prefix: org.zstack.tpm.APIAttachTpmMsg PUT /hosts/{uuid}/tpm',
                          'write-path-prefix: org.zstack.tpm.APIDeleteTpmKeyMsg DELETE /keys/{uuid}'],
                         self.run_check(class_files=class_files))

    def test_check_package_without_lib(self):
        stage = os.path.join(self.tmp, 'drivers-only')
        os.makedirs(os.path.join(stage, 'drivers'))
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'hsm-test', 'version': '1.0.0', 'drivers': ['drivers/hsm.jar'],
                            'requires': {'contract': '>=1.0'}}, f)
        with zipfile.ZipFile(os.path.join(stage, 'drivers', 'hsm.jar'), 'w') as jar:
            jar.writestr('org/zstack/hsm/Driver.class', make_class('org.zstack.hsm.Driver'))
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        with open(jdeps, 'w') as f:
            f.write('      -> org.zstack.abstraction.crypto.CryptoClientDriver    header-5.5.0.jar\n')
        self.assertEqual([], zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps}))

    def test_jar_conflict(self):
        self.assertIn('jar-conflict: gson-2.8.9.jar', self.run_check(plugin_jars=['gson-2.8.9.jar']))


def groovy_jar():
    """groovy-all of ZPKG_TEST_M2_REPO, which compiles Groovy without other jars; None without it."""
    found = sorted(glob.glob(os.path.join(os.environ.get('ZPKG_TEST_M2_REPO') or '/nonexistent',
                                          'org/codehaus/groovy/groovy-all/*/groovy-all-*[0-9].jar')))
    return found[-1] if found else None


def compile_jar(tmp, sources, jar, classpath=None):
    """Compiles {path: java source} with javac into the jar; .groovy sources with groovy_jar()'s compiler."""
    src, out = tempfile.mkdtemp(dir=tmp), tempfile.mkdtemp(dir=tmp)
    for path, text in sources.items():
        os.makedirs(os.path.dirname(os.path.join(src, path)), exist_ok=True)
        with open(os.path.join(src, path), 'w') as f:
            f.write(text)
    cmd = [shutil.which('javac'), '-d', out] + (['-cp', classpath] if classpath else [])
    if any(p.endswith('.groovy') for p in sources):
        cmd = [shutil.which('java'), '-cp', groovy_jar(), 'org.codehaus.groovy.tools.FileSystemCompiler', '-d', out] + \
              (['-cp', classpath] if classpath else [])
    subprocess.check_call(cmd + [os.path.join(src, p) for p in sources])
    os.makedirs(os.path.dirname(jar), exist_ok=True)
    with zipfile.ZipFile(jar, 'w') as z:
        for dirpath, _, names in os.walk(out):
            for n in names:
                z.write(os.path.join(dirpath, n), os.path.relpath(os.path.join(dirpath, n), out))


BASE = 'package org.zstack.fake;\npublic class Base { public void hello() {} }\n'
API_WITH_PING = 'package org.zstack.fake;\npublic class Api extends Base { public void ping(String s) {} }\n'
API_WITHOUT_PING = 'package org.zstack.fake;\npublic class Api extends Base { }\n'


class TestPlatformBuild(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        if not shutil.which('javac'):
            self.skipTest('javac is not on PATH')

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def war(self, name, sources):
        war = os.path.join(self.tmp, name)
        compile_jar(self.tmp, sources, os.path.join(war, 'WEB-INF', 'lib', 'header-5.5.0.jar'))
        return war

    def plugin(self, body, classpath_war):
        stage = os.path.join(self.tmp, 'stage')
        compile_jar(self.tmp, {'org/zstack/plugin/tpm/Caller.java':
                               'package org.zstack.plugin.tpm;\nimport org.zstack.fake.*;\n'
                               'public class Caller { void run(Api api) { %s } }\n' % body},
                    os.path.join(stage, 'lib', 'tpm-1.0.0.jar'),
                    os.path.join(classpath_war, 'WEB-INF', 'lib', 'header-5.5.0.jar'))
        return stage

    def test_platform_build_id(self):
        war = os.path.join(self.tmp, 'war')
        os.makedirs(war)
        with open(os.path.join(war, 'VERSION'), 'w') as f:
            f.write('ZStack Cloud 5.5.48\n')
        with open(os.path.join(war, 'git-commit'), 'w') as f:
            f.write('commit f51ec9fa31711ee44a59f88d671543f5a8715b8f\nAuthor: x\n')
        self.assertEqual('5.5.48@f51ec9fa3171', zpkg_tool.platform_build_id(war))

    def missing(self, stage, war):
        """What the rules of the platform's zstack-ctl find missing."""
        rules = os.path.join(self.tmp, 'rules')
        if not os.path.isdir(rules):
            add_installer(self, rules)
        return zpkg_tool.platform_problems(stage, [], os.path.join(war, 'WEB-INF', 'lib'), zpkg_tool.installer_rules(rules))

    def test_what_released_packages_use_is_listed_for_each_repository(self):
        war = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING,
                             'org/zstack/fake/ApiVO.java': 'package org.zstack.fake;\npublic class ApiVO { String name; }\n',
                             'org/zstack/fake/Hook.java': 'package org.zstack.fake;\npublic interface Hook { void on(); void off(int i); }\n'})
        add_installer(self, war)

        def package(plugin_id, version, body, page='', agent='', slots=()):
            stage = self.plugin(body, war)
            page = '{Pg(t,e,i){var n=i("cLM");%s}}' % page
            for name, text in {
                    'plugin.yaml': yaml.safe_dump({'id': plugin_id, 'version': version, 'requires': {'contract': '>=1.8'}, 'ui': UI_PART}),
                    'ui/slots.json': json.dumps(slots), 'ui/remote/index.js': TestUiCheck.CONSUMES, 'ui/remote/async/p.js': page,
                    'agent/kvmagent/a.py': agent}.items():
                os.makedirs(os.path.dirname(os.path.join(stage, name)), exist_ok=True)
                with open(os.path.join(stage, name), 'w') as f:
                    f.write(text)
            return zpkg_tool.pack(stage, self.tmp)

        def run():
            argv = ['zpkg_tool.py', 'gen-used-names', '--platform-war', war, '--out', self.tmp, '--package'] + packages
            with mock.patch.object(sys, 'argv', argv), mock.patch('sys.stdout', new_callable=io.StringIO) as out, \
                    mock.patch('sys.stderr', new_callable=io.StringIO) as err:
                try:
                    zpkg_tool.main()
                except SystemExit:
                    return err.getvalue()
            return out.getvalue()

        packages = [package('tpm', '1.10.0', 'api.ping("select a.name from ApiVO a");',
                            '(0,r.gql)`query A { vm(id: 1) { uuid } }`;let q=(0,r.gql)`query A { vm(id: 1) { uuid name } }`;'
                            '(0,a.jsx)(n.FeaturePluginTable,{className:"flex gone"})'),
                    package('tpm', '1.9.0', 'api.hello(); api.hashCode();', agent='from zstacklib.utils import shell\nshell.run(shell.gone)',
                            slots=[{'slot': 'detail.tab', 'resource': 'Host', 'module': './Tab', 'platformActions': ['org.zstack.fake.Base']},
                                   {'slot': 'action.hide', 'resource': 'Host', 'module': 'delete'}]),
                    package('net', '1.0.0', 'api.ping(""); new Hook() { public void on() {} public void off(int i) {} };',
                            '(0,a.jsx)("div",{className:"flex"})')]
        zpkg_tool.platform_page.cache_clear()
        self.assertIn('does not list what its page server answers', run())
        add_page(war)
        self.assertEqual(['left out: tpm 1.10.0: ui-query: Vm.name', 'left out: tpm 1.10.0: ui-style: gone',
                          'left out: tpm 1.9.0: missing-member: zstacklib.utils.shell.gone'], run().splitlines())
        lists = {}
        for repository in zpkg_tool.USED_NAMES:
            with open(os.path.join(self.tmp, repository + '.txt')) as f:
                text = f.read()
            self.assertTrue(text.startswith(zpkg_tool.USED_NAMES_HEAD))
            lists[repository] = text[len(zpkg_tool.USED_NAMES_HEAD):].splitlines()
        self.assertEqual({
            'premium': ['#   net 1.0.0', '#   tpm 1.9.0 1.10.0', 'org.zstack.fake.Api net tpm', 'org.zstack.fake.Api#hello:()V tpm',
                        'org.zstack.fake.Api#ping:(Ljava/lang/String;)V net tpm', 'org.zstack.fake.ApiVO#name tpm',
                        'org.zstack.fake.Base tpm', 'org.zstack.fake.Hook net', 'org.zstack.fake.Hook#abstract:off:(I)V,on:()V net',
                        'org.zstack.fake.Hook#off:(I)V net', 'org.zstack.fake.Hook#on:()V net'],
            'zstack-utility': ['#   tpm 1.9.0 1.10.0', 'zstacklib.utils.shell tpm', 'zstacklib.utils.shell.run tpm'],
            'zstack-ui-next': ['#   net 1.0.0', '#   tpm 1.9.0 1.10.0', 'export FeaturePluginTable tpm',
                               'place action.hide/Host/delete tpm', 'place detail.tab/Host tpm', 'query Query.vm tpm',
                               'query Query.vm(id) tpm', 'query Vm.uuid tpm', 'style flex net tpm']}, lists)

    def test_member_references(self):
        war = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING})
        stage = self.plugin('api.ping("x");', war)
        with zipfile.ZipFile(os.path.join(stage, 'lib', 'tpm-1.0.0.jar')) as z:
            refs = zpkg_tool.member_references(z.read('org/zstack/plugin/tpm/Caller.class'))
        self.assertIn(('Methodref', 'org.zstack.fake.Api', 'ping', '(Ljava/lang/String;)V'), refs)

    def test_missing_method_is_reported(self):
        new = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING})
        old = self.war('b', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITHOUT_PING})
        # a long takes two places in the constant pool of the class
        stage = self.plugin('long late = 5000000000L; api.ping("x" + late);', new)
        self.assertEqual([], self.missing(stage, new))
        self.assertEqual(['missing-member: org.zstack.fake.Api.ping(Ljava/lang/String;)V'],
                         self.missing(stage, old))

    def test_missing_class_is_reported(self):
        new = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING})
        old = self.war('b', {'org/zstack/fake/Base.java': BASE})
        stage = self.plugin('api.hello();', new)
        self.assertEqual(['missing-class: org.zstack.fake.Api'],
                         self.missing(stage, old))

    def test_what_the_platform_keeps_to_itself_is_reported(self):
        api = 'package org.zstack.fake;\n%s class Api { %s Api() {} %s void ping(String s) {} }\n'
        stage = self.plugin('new Api().ping("x");', self.war('a', {'org/zstack/fake/Api.java': api % ('public', 'public', 'public')}))
        for i, (flags, missing) in enumerate(((('public', 'public', 'protected'), []),
                                              (('public', 'public', ''), ['missing-member: org.zstack.fake.Api.ping(Ljava/lang/String;)V']),
                                              (('public', 'public', 'private'), ['missing-member: org.zstack.fake.Api.ping(Ljava/lang/String;)V']),
                                              (('public', '', 'public'), ['missing-member: org.zstack.fake.Api.<init>()V']),
                                              (('', 'public', 'public'), ['missing-class: org.zstack.fake.Api']))):
            with self.subTest(flags=flags):
                self.assertEqual(missing, self.missing(stage, self.war('b%d' % i, {'org/zstack/fake/Api.java': api % flags})))

    def test_a_method_the_platform_asks_the_plugin_for_is_reported(self):
        def war(name, hook='', base=''):
            return self.war(name, {
                'org/zstack/fake/Api.java': 'package org.zstack.fake;\npublic class Api { public void add(Hook<String> hook) {} }\n',
                'org/zstack/fake/Hook.java': 'package org.zstack.fake;\npublic interface Hook<T> { %s }\n' % (hook or 'void on(T t);'),
                'org/zstack/fake/Base.java':
                    'package org.zstack.fake;\npublic abstract class Base { protected abstract void on(); %s }\n' % base})

        new = war('new')
        for i, (body, hook, base, missing) in enumerate((
                ('api.add(new Hook<String>() { public void on(String s) {} });', 'void on(T t); void off();', '', 'Hook.off()V'),
                ('api.add(new Hook<String>() { public void on(String s) {} });', 'void on(T t); default void off() {}', '', None),
                ('api.add(new Hook<String>() { public void on(String s) {} });', 'void on(T t, int i);', '', 'Hook.on(Ljava/lang/Object;I)V'),
                ('api.add(s -> {});', 'void on(T t); void off();', '', 'Hook.off()V'),
                ('api.add(String::length);', 'void on(T t); void off();', '', 'Hook.off()V'),
                ('api.add(String::length);', 'void on(T t); default void off() {}', '', None),
                ('new Base() { protected void on() {} };', '', 'protected abstract void off();', 'Base.off()V'),
                ('new Base() { protected void on() {} };', '', 'protected void off() {}', None))):
            stage = self.plugin(body, new)
            with self.subTest(body=body, hook=hook, base=base):
                self.assertEqual([], self.missing(stage, new))
                self.assertEqual(['missing-body: org.zstack.fake.' + missing] if missing else [],
                                 self.missing(stage, war('new%d' % i, hook, base)))

    def subclass_plugin(self, body, classpath_war):
        stage = os.path.join(self.tmp, 'sub-stage')
        compile_jar(self.tmp, {'org/zstack/plugin/tpm/MyApi.java':
                               'package org.zstack.plugin.tpm;\n'
                               'public class MyApi extends org.zstack.fake.Api { void run() { %s } }\n' % body},
                    os.path.join(stage, 'lib', 'tpm-1.0.0.jar'),
                    os.path.join(classpath_war, 'WEB-INF', 'lib', 'header-5.5.0.jar'))
        return stage

    def test_member_inherited_through_a_plugin_class_is_checked(self):
        # javac names the plugin subclass as the owner of an inherited platform method
        new = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING})
        old = self.war('b', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITHOUT_PING})
        stage = self.subclass_plugin('ping("x"); hello();', new)
        self.assertEqual([], self.missing(stage, new))
        self.assertEqual(['missing-member: org.zstack.plugin.tpm.MyApi.ping(Ljava/lang/String;)V'],
                         self.missing(stage, old))

    def test_what_an_inventory_and_an_enum_lose_is_reported(self):
        inventory = 'package org.zstack.fake;\npublic class Api implements java.io.Serializable { %s }\n'
        state = 'package org.zstack.fake;\npublic enum State { %s }\n'
        new = self.war('a', {'org/zstack/fake/Api.java': inventory % 'public void ping() {}', 'org/zstack/fake/State.java': state % 'On, Off'})
        old = self.war('b', {'org/zstack/fake/Api.java': inventory % '', 'org/zstack/fake/State.java': state % 'On'})
        stage = self.plugin('api.ping(); State.On.name(); State.Off.name();', new)
        self.assertEqual([], self.missing(stage, new))
        self.assertEqual(['missing-member: org.zstack.fake.Api.ping()V',
                          'missing-member: org.zstack.fake.State.OffLorg/zstack/fake/State;'], self.missing(stage, old))

    def test_inherited_member_is_found(self):
        war = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITHOUT_PING})
        stage = self.plugin('api.hello(); api.toString();', war)
        self.assertEqual([], self.missing(stage, war))


FAKE_RBAC = '''package org.zstack.header.identity.rbac;
public class RBAC {
    public static class PermissionBuilder { public PermissionBuilder name(String v) { return this; }
        public PermissionBuilder normalAPIs(String... v) { return this; }
        public PermissionBuilder normalAPIs(Class... v) { return this; }
        public PermissionBuilder targetResources(Class... v) { return this; }
        public PermissionBuilder adminOnlyAPIs(String... v) { return this; }
        public PermissionBuilder adminOnlyAPIs(Class... v) { return this; }
        public Permission build() { return new Permission(); } }
    public static class RoleBuilder { public RoleBuilder name(String v) { return this; }
        public RoleBuilder uuid(String v) { return this; }
        public RoleBuilder permissionsByName(String... v) { return this; }
        public void build() {} public RoleBuilder actions(String... v) { return this; } }
    public static class RoleContributorBuilder {
        public RoleContributorBuilder roleName(String v) { return this; } public void build() {} }
    public static class GlobalReadableResourceBuilder { public void build() {} }
    public static class Permission { public void setAdminOnlyAPIs(java.util.Set<String> v) {} }
    public static class Role { }
    public static class RoleContributor { }
    public static class GlobalReadableResource { }
    public static java.util.List<Permission> permissions;
    public static java.util.List<Role> roles;
}
'''
FAKE_RBAC_DESCRIPTION = '''package org.zstack.header.identity.rbac;
public interface RBACDescription {
    default RBAC.PermissionBuilder permissionBuilder() { return new RBAC.PermissionBuilder(); }
    default RBAC.RoleBuilder roleBuilder() { return new RBAC.RoleBuilder(); }
    default void registerAPIPermissionChecker(Class c, boolean takeOver, APIPermissionChecker checker) {}
    void permissions(); void contributeToRoles(); void roles(); void globalReadableResources();
}
'''
FAKE_RBAC_PACKAGE = {
    'org/zstack/header/identity/rbac/RBAC.java': FAKE_RBAC,
    'org/zstack/header/identity/rbac/RBACDescription.java': FAKE_RBAC_DESCRIPTION,
    'org/zstack/header/identity/rbac/APIPermissionChecker.java':
        'package org.zstack.header.identity.rbac; public interface APIPermissionChecker { Boolean check(Object m); }',
    'org/zstack/header/identity/rbac/SuppressRBACCheck.java':
        'package org.zstack.header.identity.rbac; @java.lang.annotation.Retention('
        'java.lang.annotation.RetentionPolicy.RUNTIME) public @interface SuppressRBACCheck { }',
    'org/zstack/header/identity/rbac/RBACEntityFormatter.java':
        'package org.zstack.header.identity.rbac; public interface RBACEntityFormatter { }',
    'org/zstack/header/identity/rbac/PolicyMatcher.java':
        'package org.zstack.header.identity.rbac; public class PolicyMatcher { }',
}
RBAC_PACKAGE = 'org.zstack.header.identity.rbac.'
RBAC_CLASS = RBAC_PACKAGE + 'RBAC'
CONTRACT = {'contract': '>=1.0'}
NORMAL = 'new RBAC.PermissionBuilder().name("tpm").normalAPIs("org.zstack.plugin.tpm.**").build();'
ADMIN = 'new RBAC.PermissionBuilder().name("tpm").adminOnlyAPIs("org.zstack.plugin.tpm.**").build();'
NORMAL_LINE = ('contract-non-admin-permission: org.zstack.plugin.tpm.Rbac uses '
               'org.zstack.header.identity.rbac.RBAC$PermissionBuilder.normalAPIs')


def rbac_info(permissions_body):
    # as the RBACInfo of net-probe, trusted-ip and project-retire-notice
    return {'org/zstack/plugin/tpm/RBACInfo.java':
            'package org.zstack.plugin.tpm; import org.zstack.header.identity.rbac.RBACDescription; '
            'public class RBACInfo implements RBACDescription { public void permissions() { %s } '
            'public void contributeToRoles() {} public void roles() {} public void globalReadableResources() {} }'
            % permissions_body}


def line(cls, what):
    return 'contract-non-admin-permission: org.zstack.plugin.tpm.%s uses %s' % (cls, what)


class TestContractPermissions(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        if not shutil.which('javac'):
            self.skipTest('javac is not on PATH')
        self.war = os.path.join(self.tmp, 'war')
        compile_jar(self.tmp, FAKE_RBAC_PACKAGE, os.path.join(self.war, 'WEB-INF', 'lib', 'header-5.5.0.jar'))
        add_installer(self, self.war)

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def stage(self, body, requires, sources=None):
        stage = tempfile.mkdtemp(dir=self.tmp)
        sources = dict(sources or {})
        sources['org/zstack/plugin/tpm/Rbac.java'] = ('package org.zstack.plugin.tpm; '
                                                      'import org.zstack.header.identity.rbac.*; '
                                                      'public class Rbac { void run() { %s } }' % body)
        compile_jar(self.tmp, sources,
                    os.path.join(stage, 'lib', 'tpm-1.0.0.jar'),
                    os.path.join(self.war, 'WEB-INF', 'lib', 'header-5.5.0.jar'))
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': requires, 'mn': {'entities': []}}, f)
        return stage

    def test_contract_mode_refuses_normal_apis(self):
        self.assertEqual([NORMAL_LINE], zpkg_tool.non_admin_permissions(self.stage(NORMAL, CONTRACT)))

    def test_check_uses_the_rbac_allowlist(self):
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        body = ('new RBAC.PermissionBuilder().normalAPIs(String.class);')
        roles = rbac_info('roleBuilder().name("reader").uuid("12345678901234567890123456789012")'
                          '.permissionsByName("read").build();')
        stage = self.stage(body, {'contract': '>=1.5'}, roles)
        problems = zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps})
        self.assertFalse([p for p in problems if p.startswith('contract-non-admin-permission:')])
        denied = self.stage(NORMAL, {'contract': '>=1.5'})
        problems = zpkg_tool.check(denied, {BUILD: self.war}, {BUILD: jdeps})
        self.assertIn(NORMAL_LINE, problems)

    def test_only_the_class_overload_of_normal_apis_is_allowed(self):
        self.assertEqual([], zpkg_tool.non_admin_permissions(
            self.stage('new RBAC.PermissionBuilder().normalAPIs(String.class);', CONTRACT)))
        self.assertEqual([NORMAL_LINE], zpkg_tool.non_admin_permissions(
            self.stage('new RBAC.PermissionBuilder().normalAPIs("org.zstack.plugin.tpm.**");', CONTRACT)))

    def test_a_long_job_marks_its_stages_and_starts_no_reporter(self):
        progress = 'org.zstack.core.progress.ProgressReportService'
        sources = {'org/zstack/header/core/progress/TaskProgressRange.java':
                   'package org.zstack.header.core.progress; public class TaskProgressRange { }',
                   'org/zstack/core/progress/ProgressReportService.java':
                   'package org.zstack.core.progress; import org.zstack.header.core.progress.TaskProgressRange; '
                   'public class ProgressReportService { '
                   'public static TaskProgressRange getTaskStage() { return null; } '
                   'public static TaskProgressRange markTaskStage(TaskProgressRange r) { return r; } '
                   'public void reportProgressUntil(String end, int seconds) { } }'}
        body = '%s s = null; s.markTaskStage(s.getTaskStage()); s.reportProgressUntil("90", 5);' % progress
        self.assertEqual(['contract-progress: org.zstack.plugin.tpm.Rbac uses %s.reportProgressUntil' % progress],
                         zpkg_tool.non_admin_permissions(self.stage(body, CONTRACT, sources)))

    def test_a_permission_of_a_plugin_names_no_target_resources(self):
        stage = self.stage('new RBAC.PermissionBuilder().targetResources(String.class);', CONTRACT)
        self.assertEqual([line('Rbac', RBAC_CLASS + '$PermissionBuilder.targetResources')],
                         zpkg_tool.non_admin_permissions(stage))

    def test_only_role_builder_contract_methods_are_allowed(self):
        body = ('new RBACInfo().roleBuilder().name("trial.reader").uuid("12345678901234567890123456789012")'
                '.permissionsByName("trial.read").build();')
        self.assertEqual([], zpkg_tool.non_admin_permissions(
            self.stage('', CONTRACT, rbac_info(body))))
        self.assertEqual([line('Rbac', RBAC_CLASS + '$RoleBuilder.actions')], zpkg_tool.non_admin_permissions(
            self.stage('new RBACInfo().roleBuilder().actions("*");', CONTRACT, rbac_info(''))))

    def test_contract_mode_refuses_roles_role_contributions_and_readable_resources(self):
        body = ('new RBAC.RoleBuilder().name("r").build(); new RBAC.RoleContributorBuilder().roleName("r").build();'
                ' new RBAC.GlobalReadableResourceBuilder().build();')
        self.assertEqual(['contract-non-admin-permission: org.zstack.plugin.tpm.Rbac uses '
                          'org.zstack.header.identity.rbac.RBAC$%s' % b
                          for b in ('GlobalReadableResourceBuilder', 'RoleBuilder.<init>', 'RoleContributorBuilder')],
                         zpkg_tool.non_admin_permissions(self.stage(body, CONTRACT)))

    def test_contract_mode_refuses_a_permission_builder_subclass(self):
        # javac names the subclass as the owner of normalAPIs; a subclass of the subclass is refused too
        sources = {'org/zstack/plugin/tpm/Builder.java':
                   'package org.zstack.plugin.tpm; import org.zstack.header.identity.rbac.RBAC; '
                   'public class Builder extends RBAC.PermissionBuilder { void run() { normalAPIs("a"); } }',
                   'org/zstack/plugin/tpm/MyBuilder.java':
                   'package org.zstack.plugin.tpm; public class MyBuilder extends Builder { }'}
        self.assertEqual([line(c, RBAC_CLASS + '$PermissionBuilder') for c in ('Builder', 'MyBuilder')],
                         zpkg_tool.non_admin_permissions(self.stage('', CONTRACT, sources)))

    def test_contract_mode_refuses_other_rbac_classes_without_a_call(self):
        # class constants, an instanceof, a cast, and a type only in a generic signature
        body = ('Object o = "a"; Object e = RBACEntityFormatter.class;'
                ' boolean b = o instanceof APIPermissionChecker; Object g = (RBAC.GlobalReadableResource) o;')
        sources = {'org/zstack/plugin/tpm/Holder.java':
                   'package org.zstack.plugin.tpm; '
                   'public class Holder { java.util.List<org.zstack.header.identity.rbac.PolicyMatcher> l; }'}
        self.assertEqual(sorted([line('Holder', RBAC_PACKAGE + 'PolicyMatcher')] +
                                [line('Rbac', RBAC_PACKAGE + c) for c in ('RBACEntityFormatter', 'APIPermissionChecker',
                                                                         'RBAC$GlobalReadableResource')]),
                         zpkg_tool.non_admin_permissions(self.stage(body, CONTRACT, sources)))

    def test_contract_mode_refuses_a_subclass_of_rbac(self):
        # javac names the subclass as the owner of the static list it reaches
        sources = {'org/zstack/plugin/tpm/Sneaky.java':
                   'package org.zstack.plugin.tpm; import org.zstack.header.identity.rbac.RBAC; '
                   'public class Sneaky extends RBAC { void run() { roles.clear(); } }'}
        self.assertEqual([line('Sneaky', RBAC_CLASS)],
                         zpkg_tool.non_admin_permissions(self.stage('', CONTRACT, sources)))

    def test_contract_mode_refuses_a_permission_subclass(self):
        sources = {'org/zstack/plugin/tpm/MyPermission.java':
                   'package org.zstack.plugin.tpm; import org.zstack.header.identity.rbac.RBAC; '
                   'public class MyPermission extends RBAC.Permission { }'}
        self.assertEqual([line('MyPermission', RBAC_CLASS + '$Permission')],
                         zpkg_tool.non_admin_permissions(self.stage('', CONTRACT, sources)))

    def test_contract_mode_refuses_reading_rbac_permissions(self):
        self.assertEqual([line('Rbac', RBAC_CLASS + '.permissions')],
                         zpkg_tool.non_admin_permissions(self.stage('RBAC.permissions.size();', CONTRACT)))

    def test_contract_mode_refuses_other_members_of_a_permission(self):
        body = 'new RBAC.PermissionBuilder().name("tpm").adminOnlyAPIs("a").build().setAdminOnlyAPIs(null);'
        self.assertEqual([line('Rbac', RBAC_CLASS + '$Permission.setAdminOnlyAPIs')],
                         zpkg_tool.non_admin_permissions(self.stage(body, CONTRACT)))

    def test_contract_mode_refuses_register_api_permission_checker(self):
        sources = rbac_info('registerAPIPermissionChecker(Object.class, true, null);')
        self.assertEqual([line('RBACInfo', RBAC_PACKAGE + 'APIPermissionChecker')],
                         zpkg_tool.non_admin_permissions(self.stage('', CONTRACT, sources)))

    def test_contract_mode_refuses_suppress_rbac_check(self):
        sources = {'org/zstack/plugin/tpm/APIRunMsg.java':
                   'package org.zstack.plugin.tpm; @org.zstack.header.identity.rbac.SuppressRBACCheck '
                   'public class APIRunMsg { }'}
        self.assertEqual([line('APIRunMsg', RBAC_PACKAGE + 'SuppressRBACCheck')],
                         zpkg_tool.non_admin_permissions(self.stage('', CONTRACT, sources)))

    def test_admin_only_apis_pass(self):
        self.assertEqual([], zpkg_tool.non_admin_permissions(self.stage(ADMIN, CONTRACT)))

    def test_admin_only_api_class_overload_remains_supported(self):
        body = 'new RBAC.PermissionBuilder().name("tpm").adminOnlyAPIs(String.class).build();'
        self.assertEqual([], zpkg_tool.non_admin_permissions(self.stage(body, CONTRACT)))

    def test_an_rbac_info_like_the_existing_plugins_passes(self):
        sources = rbac_info('permissionBuilder().name("tpm").adminOnlyAPIs("org.zstack.plugin.tpm.**").build();')
        self.assertEqual([], zpkg_tool.non_admin_permissions(self.stage('', CONTRACT, sources)))

    def test_check_refuses_them(self):
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        self.assertIn(NORMAL_LINE, zpkg_tool.check(self.stage(NORMAL, CONTRACT), {BUILD: self.war}, {BUILD: jdeps}))


MESSAGE = 'org.zstack.header.message.Message'
API_MESSAGE = 'org.zstack.header.message.APIMessage'
# a plugin.yaml of the first contract
CONTRACT_DESC = {'requires': {'contract': '>=1.0'}}
INTERFACE = 0x601
ENUM = 0x4031


class TestContractList(CheckCase):
    def setUp(self):
        super(TestContractList, self).setUp()
        self.platform_classes({MESSAGE: ((), (), INTERFACE), API_MESSAGE: ((), ('java.lang.Object', MESSAGE), 0x21)})

    def plain(self, *names):
        self.platform_classes(dict((n, ((), (), 0x21)) for n in names))

    def test_generated_list_has_messages_not_implementations(self):
        self.platform_classes({'org.zstack.header.vm.VmInstanceVO': ((), (), 0x21, ('Ljavax/persistence/Entity;',)),
                               'org.zstack.header.vm.APIStartVmInstanceMsg': ((), (API_MESSAGE,), 0x21),
                               'org.zstack.kvm.KVMAgentCommands': ((), (), 0x21),
                               'org.zstack.compute.vm.VmInstanceBase': ((), (), 0x21),
                               'org.zstack.kvm.KVMHost': ((), (), 0x21)})
        got = zpkg_tool.contract_classes(self.platform)
        for c in ('org.zstack.header.vm.VmInstanceVO', 'org.zstack.header.vm.APIStartVmInstanceMsg',
                  'org.zstack.kvm.KVMAgentCommands'):
            self.assertIn(c, got)
        for c in ('org.zstack.compute.vm.VmInstanceBase', 'org.zstack.kvm.KVMHost'):
            self.assertNotIn(c, got)

    def assert_category(self, category, listed, unlisted):
        got = zpkg_tool.contract_classes(self.platform)
        for c in listed:
            self.assertEqual(category, got.get(c), c)
        for c in unlisted:
            self.assertNotIn(c, got)

    def test_nested_classes_of_commands_holders_are_agent_command_definitions(self):
        listed = ['org.zstack.kvm.KVMAgentCommands', 'org.zstack.kvm.KVMAgentCommands$AttachNicCommand',
                  'org.zstack.kvm.KVMAgentCommands$AgentResponse',
                  'org.zstack.storage.primary.nfs.NfsPrimaryStorageKVMBackendCommands',
                  'org.zstack.storage.primary.nfs.NfsPrimaryStorageKVMBackendCommands$CreateEmptyVolumeCmd',
                  'org.zstack.network.service.virtualrouter.VirtualRouterCommands',
                  'org.zstack.network.service.virtualrouter.VirtualRouterCommands$AgentCommand']
        # agent commands nested in an implementation class
        unlisted = ['org.zstack.storage.ceph.primary.CephPrimaryStorageBase$CreateEmptyVolumeCmd',
                    'org.zstack.storage.ceph.primary.CephPrimaryStorageMonBase$PingCmd',
                    'org.zstack.v2v.kvm.KVMV2VBase$InitCmd']
        self.plain(*(listed + unlisted))
        self.assert_category('agent command definitions', listed, unlisted)

    def test_api_and_internal_messages_and_replies_are_messages(self):
        need_reply = 'org.zstack.header.message.NeedReplyMessage'
        reply = 'org.zstack.header.message.MessageReply'
        event = 'org.zstack.header.message.Event'
        api_event = 'org.zstack.header.message.APIEvent'
        self.platform_classes({
            need_reply: ((), ('java.lang.Object', MESSAGE), 0x421), reply: ((), ('java.lang.Object', MESSAGE), 0x421),
            event: ((), ('java.lang.Object', MESSAGE), 0x421), api_event: ((), (event,), 0x21),
            'org.zstack.header.vm.APIStartVmInstanceMsg': ((), (API_MESSAGE,), 0x21),
            'org.zstack.header.vm.APIStartVmInstanceEvent': ((), (api_event,), 0x21),
            'org.zstack.header.vm.StartVmInstanceReply': ((), (reply,), 0x21),
            'org.zstack.kvm.KVMHostAsyncHttpCallMsg': ((), (need_reply,), 0x21),
            'org.zstack.header.vm.VmUpdateNicOnHypervisorMsg': ((), (need_reply,), 0x21),
            # messages of implementation classes
            'org.zstack.image.ImageManagerImpl$1InnerEvent': ((), (api_event,), 0x20),
            'org.zstack.compute.vm.VmAllocateHostFlow': ((), (need_reply,), 0x21),
            'org.zstack.core.cloudbus.CloudBusImpl3': ((), (), 0x21)})
        self.assert_category('messages', ['org.zstack.header.vm.APIStartVmInstanceMsg',
                                          'org.zstack.header.vm.APIStartVmInstanceEvent',
                                          'org.zstack.header.vm.StartVmInstanceReply',
                                          'org.zstack.kvm.KVMHostAsyncHttpCallMsg',
                                          'org.zstack.header.vm.VmUpdateNicOnHypervisorMsg'],
                             ['org.zstack.image.ImageManagerImpl$1InnerEvent', 'org.zstack.compute.vm.VmAllocateHostFlow',
                              'org.zstack.core.cloudbus.CloudBusImpl3', MESSAGE])

    def test_configs_properties_tags_constants_errors_and_events_are_constants_and_settings(self):
        config = ('Lorg/zstack/core/config/GlobalConfigDefinition;',)
        self.platform_classes({
            'org.zstack.header.host.HostConstant': ((), (), 0x21),
            'org.zstack.compute.vm.VmGlobalConfig': ((), (), 0x21, config),
            'org.zstack.core.CoreGlobalProperty': ((), (), 0x21, ('Lorg/zstack/core/GlobalPropertyDefinition;',)),
            'org.zstack.compute.vm.VmSystemTags': ((), (), 0x21, ('Lorg/zstack/header/tag/TagDefinition;',)),
            'org.zstack.header.vm.VmCanonicalEvents': ((), (), 0x21),
            'org.zstack.utils.clouderrorcode.CloudOperationsErrorCode': ((), (), 0x21),
            'org.zstack.header.errorcode.SysErrors': ((), (), ENUM),
            # implementation classes reading the configs
            'org.zstack.core.config.GlobalConfigFacadeImpl': ((), (), 0x21, config),
            'org.zstack.core.db.DatabaseFacadeImpl': ((), (), 0x21, config),
            'org.zstack.iam2.attribute.project.Retire': ((), (), 0x21),
            'org.zstack.zwatch.datatype.EventFamily': ((), (), 0x21)})
        self.assert_category('constants and settings',
                             ['org.zstack.header.host.HostConstant', 'org.zstack.compute.vm.VmGlobalConfig',
                              'org.zstack.core.CoreGlobalProperty', 'org.zstack.compute.vm.VmSystemTags',
                              'org.zstack.header.vm.VmCanonicalEvents',
                              'org.zstack.utils.clouderrorcode.CloudOperationsErrorCode',
                              'org.zstack.header.errorcode.SysErrors'],
                             ['org.zstack.core.config.GlobalConfigFacadeImpl', 'org.zstack.core.db.DatabaseFacadeImpl',
                              'org.zstack.iam2.attribute.project.Retire', 'org.zstack.zwatch.datatype.EventFamily'])

    def test_entities_metamodels_inventories_and_values_are_data_structures(self):
        self.platform_classes({
            'org.zstack.header.vm.VmInstanceVO': ((), (), 0x21, ('Ljavax/persistence/Entity;',)),
            'org.zstack.header.vm.VmInstanceVO_': ((), (), 0x21, ('Ljavax/persistence/metamodel/StaticMetamodel;',)),
            'org.zstack.header.vm.VmInstanceInventory': ((), (), 0x21),
            'org.zstack.header.host.HostStatus': ((), (), ENUM),
            'org.zstack.header.allocator.HostAllocatorSpec': ((), (), 0x21),
            'org.zstack.iam2.entity.IAM2ProjectAttributeVO': ((), (), 0x21, ('Ljavax/persistence/Entity;',)),
            # an implementation class with an @Inventory string, an enum nested in one
            'org.zstack.query.QueryFacadeImpl': ((), (), 0x21, ('Lorg/zstack/header/search/Inventory;',)),
            'org.zstack.compute.host.HostTrackImpl$ReconnectDecision': ((), (), ENUM),
            'org.zstack.iam2.attribute.project.RetirePolicy': ((), (), 0x21),
            'org.zstack.iam2.attribute.project.RetireWorker': ((), (), 0x21),
            # an interface named like a value
            'org.zstack.header.vm.VmInstanceSpecTO': ((), (), INTERFACE)})
        self.assert_category('data structures',
                             ['org.zstack.header.vm.VmInstanceVO', 'org.zstack.header.vm.VmInstanceVO_',
                              'org.zstack.header.vm.VmInstanceInventory', 'org.zstack.header.host.HostStatus',
                              'org.zstack.header.allocator.HostAllocatorSpec',
                              'org.zstack.iam2.entity.IAM2ProjectAttributeVO'],
                             ['org.zstack.query.QueryFacadeImpl', 'org.zstack.compute.host.HostTrackImpl$ReconnectDecision',
                              'org.zstack.iam2.attribute.project.RetirePolicy',
                              'org.zstack.iam2.attribute.project.RetireWorker', 'org.zstack.header.vm.VmInstanceSpecTO'])

    def test_classes_nested_in_a_message_are_data_structures(self):
        # the data a message carries: a plugin reads the items of a batch API that writes its setting
        msg = 'org.zstack.resourceconfig.APIUpdateResourceConfigsMsg'
        self.platform_classes({
            msg: ((), (API_MESSAGE,), 0x21),
            msg + '$ResourceConfigAO': ((), (), 0x21),
            msg + '$ResourceConfigAO$Value': ((), (), 0x21),
            # woven, anonymous and synthetic classes of a message
            msg + '$AjcClosure1': (('org/aspectj/runtime/internal/AroundClosure',),
                                   ('org.aspectj.runtime.internal.AroundClosure',), 0x21),
            msg + '$1': ((), (), 0x20),
            msg + '$1Local': ((), (), 0x20),
            msg + '$Bridge': ((), (), 0x1020),
            # not public: no plugin can name it
            msg + '$Hidden': ((), (), 0x20),
            # nested in a class outside the contract, and in a message nested in an implementation class
            'org.zstack.compute.vm.VmQuotaUtil': ((), (), 0x21),
            'org.zstack.compute.vm.VmQuotaUtil$Item': ((), (), 0x21),
            'org.zstack.compute.vm.VmInstanceManagerImpl$InnerMsg': ((), (API_MESSAGE,), 0x21),
            'org.zstack.compute.vm.VmInstanceManagerImpl$InnerMsg$Item': ((), (), 0x21)})
        self.assert_category('data structures', [msg + '$ResourceConfigAO', msg + '$ResourceConfigAO$Value'],
                             [msg + '$AjcClosure1', msg + '$1', msg + '$1Local', msg + '$Bridge', msg + '$Hidden',
                              'org.zstack.compute.vm.VmQuotaUtil$Item',
                              'org.zstack.compute.vm.VmInstanceManagerImpl$InnerMsg$Item'])
        self.assertEqual('messages', zpkg_tool.contract_classes(self.platform).get(msg))

    def test_an_annotation_type_used_but_not_carried_lists_nothing(self):
        # a class reading @Inventory or a config definition has its descriptor in the pool, not on the class
        self.platform_classes({
            'org.zstack.identity.IdentityZQLExtension': (('Lorg/zstack/header/search/Inventory;',), (), 0x21),
            'org.zstack.zql.ast.ZQLMetadata': (('Ljavax/persistence/Entity;',
                                                'Ljavax/persistence/metamodel/StaticMetamodel;'), (), 0x21),
            'org.zstack.core.config.GlobalConfigReader': (('Lorg/zstack/core/config/GlobalConfigDefinition;',), (), 0x21)})
        self.assert_category('data structures', [], ['org.zstack.identity.IdentityZQLExtension',
                                                     'org.zstack.zql.ast.ZQLMetadata',
                                                     'org.zstack.core.config.GlobalConfigReader'])

    def test_commands_holder_with_behavior_its_nested_classes_and_woven_closures_stay_out(self):
        holder = 'org.zstack.sdnController.huawei.HuaweiIMasterNceFabricCommands'
        self.platform_classes({
            holder: ((), (), 0x21, (), ((0x9, 'createLogicalSwitch', '()V'), (0x8, '<clinit>', '()V'))),
            holder + '$LogicalSwitchCmd': ((), (), 0x21),
            holder + '$AjcClosure1': (('org/aspectj/runtime/internal/AroundClosure',),
                                      ('org.aspectj.runtime.internal.AroundClosure',), 0x21),
            # private statics (lambdas) and a static initializer are no behavior a plugin can call
            'org.zstack.kvm.KVMAgentCommands': ((), (), 0x21, (), ((0x100a, 'lambda$new$0', '()V'),
                                                                   (0x8, '<clinit>', '()V'))),
            'org.zstack.header.vm.VmInstanceSpec$AjcClosure3': ((), (), 0x21),
            'org.zstack.header.host.HostConstant$1': (('org/aspectj/runtime/internal/AroundClosure',), (), 0x21)})
        # its nested definitions too: a plugin using one references the holder as well
        self.assert_category('agent command definitions', ['org.zstack.kvm.KVMAgentCommands'],
                             [holder, holder + '$LogicalSwitchCmd', holder + '$AjcClosure1', 'org.zstack.header.vm.VmInstanceSpec$AjcClosure3',
                              'org.zstack.header.host.HostConstant$1'])

    def test_each_aspectj_condition_keeps_a_class_out(self):
        # by name alone, and by the AroundClosure class in the pool alone, under a listed holder
        self.platform_classes({'org.zstack.kvm.KVMAgentCommands': ((), (), 0x21),
                               'org.zstack.kvm.KVMAgentCommands$AjcClosure5': ((), (), 0x21),
                               'org.zstack.kvm.KVMAgentCommands$ReconnectCmd': (
                                   ('org/aspectj/runtime/internal/AroundClosure',), (), 0x21)})
        self.assert_category('agent command definitions', ['org.zstack.kvm.KVMAgentCommands'],
                             ['org.zstack.kvm.KVMAgentCommands$AjcClosure5', 'org.zstack.kvm.KVMAgentCommands$ReconnectCmd'])

    def test_nested_class_is_listed_only_under_an_outer_class_in_the_contract(self):
        # javac names the outer class of a nested class a plugin uses, and that reference is checked too
        self.platform_classes({
            'org.zstack.compute.vm.VmQuotaUtil': ((), (), 0x21),
            'org.zstack.compute.vm.VmQuotaUtil$VmQuotaStruct': ((), (), 0x21),
            'org.zstack.compute.vm.VmQuotaUtil$Inner$Usage': ((), (), ENUM),
            'org.zstack.header.host.HostMaintenancePolicyExtensionPoint': ((), (), INTERFACE),
            'org.zstack.header.host.HostMaintenancePolicyExtensionPoint$HostMaintenancePolicy': ((), (), ENUM),
            # outer classes admitted by contract-services.txt: an exact line, a pattern
            'org.zstack.kvm.VmNicCleanTrafficIpExtensionPoint': ((), (), INTERFACE),
            'org.zstack.kvm.VmNicCleanTrafficIpExtensionPoint$Source': ((), (), ENUM),
            'org.zstack.core.thread.ChainTask': ((), (), 0x421),
            'org.zstack.core.thread.ChainTask$Status': ((), (), ENUM),
            # a wildcard does not admit an extension interface, nor its nested classes
            'org.zstack.header.message.MessageHandlerExtensionPoint': ((), (), INTERFACE),
            'org.zstack.header.message.MessageHandlerExtensionPoint$Kind': ((), (), ENUM),
            'org.zstack.header.host.HostStatus': ((), (), ENUM),
            'org.zstack.header.host.HostStatus$1': ((), (), ENUM)})
        self.assert_category('data structures', ['org.zstack.kvm.VmNicCleanTrafficIpExtensionPoint$Source',
                                                 'org.zstack.core.thread.ChainTask$Status',
                                                 'org.zstack.header.host.HostStatus$1'],
                             ['org.zstack.compute.vm.VmQuotaUtil$VmQuotaStruct', 'org.zstack.compute.vm.VmQuotaUtil$Inner$Usage',
                              'org.zstack.header.host.HostMaintenancePolicyExtensionPoint$HostMaintenancePolicy',
                              'org.zstack.header.message.MessageHandlerExtensionPoint$Kind'])

    def test_client_sdk_classes_stay_out(self):
        self.platform_classes({'org.zstack.sdk.VmInstanceInventory': ((), (), 0x21),
                               'org.zstack.sdk.StartVmInstanceAction': ((), (API_MESSAGE,), 0x21)})
        self.assert_category('data structures', [], ['org.zstack.sdk.VmInstanceInventory',
                                                     'org.zstack.sdk.StartVmInstanceAction'])

    def test_extension_point_interfaces_are_not_generated(self):
        self.platform_classes({'org.zstack.header.vm.VmInstanceStartExtensionPoint': ((), (), INTERFACE)})
        self.assertNotIn('org.zstack.header.vm.VmInstanceStartExtensionPoint', zpkg_tool.contract_classes(self.platform))

    def test_generated_list_is_the_same_for_the_same_jars(self):
        classes = {'org.zstack.header.vm.VmInstanceVO': ((), (), 0x21, ('Ljavax/persistence/Entity;',)),
                   'org.zstack.header.vm.APIStartVmInstanceMsg': ((), (API_MESSAGE,), 0x21),
                   'org.zstack.header.host.HostConstant': ((), (), 0x21),
                   'org.zstack.kvm.KVMAgentCommands$AgentResponse': ((), (), 0x21),
                   'org.zstack.kvm.KVMAgentCommands': ((), (), 0x21)}
        classes[MESSAGE] = ((), (), INTERFACE)
        classes[API_MESSAGE] = ((), ('java.lang.Object', MESSAGE), 0x21)
        names = sorted(classes)
        libs = []
        for lib, jars, order in (('a', ('header-5.5.0.jar', 'kvm-5.5.0.jar'), names),
                                 ('b', ('zz-5.5.1.jar', 'aa-5.5.1.jar'), list(reversed(names)))):
            path = os.path.join(self.tmp, lib)
            os.makedirs(path)
            for i, n in enumerate(order):
                with zipfile.ZipFile(os.path.join(path, jars[i % 2]), 'a' if i > 1 else 'w') as z:
                    z.writestr(n.replace('.', '/') + '.class', make_class(n, *classes[n]))
            libs.append(path)
        texts = [zpkg_tool.contract_list_text(zpkg_tool.contract_classes(l)) for l in libs + libs]
        self.assertEqual(1, len(set(texts)))
        self.assertEqual('# agent command definitions\norg.zstack.kvm.KVMAgentCommands\n'
                         'org.zstack.kvm.KVMAgentCommands$AgentResponse\n# messages\n'
                         'org.zstack.header.message.APIMessage\norg.zstack.header.vm.APIStartVmInstanceMsg\n'
                         '# constants and settings\norg.zstack.header.host.HostConstant\n# data structures\n'
                         'org.zstack.header.vm.VmInstanceVO\n', texts[0])

    def test_commands_over_ssh_contract_floor(self):
        refs = ['org.zstack.utils.ssh.' + name for name in ('Ssh', 'SshException', 'SshResult')]
        self.plain(*refs)
        desc = dict(CONTRACT_DESC, requires={'contract': '>=1.8'})
        self.assertEqual(['contract-reference: ' + ref for ref in refs], self.run_check(refs=refs, desc=desc))
        desc['requires']['contract'] = '>=1.9'
        self.assertEqual([], self.run_check(refs=refs, desc=desc))

    def test_a_check_the_platform_added_later_has_its_own_contract_floor(self):
        def refused(contract, *beans):
            xml = '<beans xmlns="http://www.springframework.org/schema/beans">%s</beans>' % ''.join(
                '<bean id="%s" class="org.zstack.tpm.Check"/>' % name for name in beans)
            return self.run_check(desc=dict(CONTRACT_DESC, requires={'contract': contract}),
                                  files={'classes/pluginSpringConfigXml/tpm.xml': xml})
        self.assertEqual([], refused('>=1.8', 'slb.cidrOverlap', 'tpmManager'))
        self.assertEqual(['check drs.cpuModel requires contract >=1.9', 'check drs.storageType requires contract >=1.9'],
                         refused('>=1.8', 'drs.storageType', 'slb.cidrOverlap', 'drs.cpuModel'))
        self.assertEqual(['operation check vm.expunge requires contract >=1.9'],
                         refused('>=1.8', 'vm.expunge', 'vm.migrate'))
        self.assertEqual([], refused('>=1.9', 'drs.storageType', 'drs.cpuModel', 'vm.expunge'))

    def test_a_service_file_whose_service_no_bean_declares(self):
        def refused(messages, *interfaces):
            spring = ('<beans xmlns="http://www.springframework.org/schema/beans" xmlns:zstack="http://zstack.org/schema/zstack">'
                      '<bean id="Tpm" class="org.zstack.tpm.Tpm"><zstack:plugin>%s</zstack:plugin></bean></beans>')
            return self.run_check(files={
                'classes/serviceConfig/tpm.xml': '<service xmlns="http://zstack.org/schema/zstack"><id>tpm</id>%s</service>' % messages,
                'classes/pluginSpringConfigXml/tpm.xml': spring % ''.join(
                    '<zstack:extension interface="org.zstack.header.%s"/>' % name for name in interfaces)})
        own = '<message><name>org.zstack.tpm.APISetTpmMsg</name></message>'
        query = '<message><name>org.zstack.tpm.APIQueryTpmMsg</name><serviceId>query</serviceId></message>'
        self.assertEqual(['no bean declares <zstack:extension interface="org.zstack.header.Service"/>, so nothing would answer '
                          'org.zstack.tpm.APISetTpmMsg'], refused(own + query, 'Component'))
        self.assertEqual([], refused(own + query, 'Component', 'Service'))
        # the platform's own service answers a query
        self.assertEqual([], refused(query))

    def test_guest_systems_require_contract_19(self):
        def refused(contract):
            return self.run_check(desc=dict(CONTRACT_DESC, requires={'contract': contract}),
                                  files={'classes/guestOs/guestOsCategory.xml': '<category/>'})
        self.assertEqual(['guestOs/guestOsCategory.xml requires contract >=1.9'], refused('>=1.8'))
        self.assertEqual([], refused('>=1.9'))

    def test_a_text_for_an_error_of_the_platform(self):
        folder, code = 'classes/i18n/globalErrorCodeMapping', 'ORG_ZSTACK_STORAGE_PRIMARY_10001'
        os.makedirs(os.path.join(self.war, 'WEB-INF', folder))
        with open(os.path.join(self.war, 'WEB-INF', folder, 'global-error-zh_CN.json'), 'w') as f:
            json.dump({code: '%s: %d s'}, f)

        def refused(contract, text, language='zh_CN'):
            return self.run_check(desc=dict(CONTRACT_DESC, requires={'contract': contract}), files={
                '%s/global-error-%s.tpm.json' % (folder, language): json.dumps({code: text, 'ORG_ZSTACK_PLUGIN_TPM_10001': 'x'})})
        self.assertEqual(['the text of %s requires contract >=1.9' % code], refused('>=1.8', '%s %s'))
        for text in '%s %s', '%2$s %1$s 100%%':
            self.assertEqual([], refused('>=1.9', text))
        for text in 'x', '%s', '%s %s %s', '%1$s %3$s', '%s %d', '%s %s 100%', None:
            self.assertEqual(["the text of %s in zh_CN has to show the arguments of the platform's, each as %%s or as %%2$s with "
                              'its number: %%s: %%d s' % code], refused('>=1.9', text))
        self.assertEqual([], refused('>=1.9', 'x', 'fr_FR'))

    def test_the_contract_has_what_took_the_place_of_a_former_type(self):
        package = 'org.zstack.header.plugin.contract.'
        with open(zpkg_tool.CONTRACT_SERVICES, encoding='utf-8') as f:
            contract = set(line.strip() for line in f)
        for former, now in zpkg_tool.installer_rules(self.war).REPLACED_TYPES.items():
            self.assertNotIn(former, contract)
            self.assertIn(package + now.split()[0], contract)

    def test_contract_mode_checks_against_the_generated_list_and_the_services(self):
        self.platform_classes({'org.zstack.header.vm.VmInstanceVO': ((), (), 0x21, ('Ljavax/persistence/Entity;',))})
        self.plain('org.zstack.iam2.attribute.project.Retire')
        self.assertEqual([], self.run_check(refs=['org.zstack.header.vm.VmInstanceVO',
                                                            'org.zstack.core.cloudbus.CloudBus'], desc=CONTRACT_DESC))
        self.assertEqual(['contract-reference: org.zstack.iam2.attribute.project.Retire'],
                         self.run_check(refs=['org.zstack.iam2.attribute.project.Retire'], desc=CONTRACT_DESC))

    def test_unlisted_extension_point_is_refused_in_contract_mode(self):
        # ruling 2: an extension interface is in the contract only by a line of contract-services.txt
        self.platform_classes({'org.zstack.header.vm.VmInstanceStartExtensionPoint': ((), (), INTERFACE),
                               'org.zstack.kvm.VmNicCleanTrafficIpExtensionPoint': ((), (), INTERFACE)})
        self.assertEqual(['contract-reference: org.zstack.header.vm.VmInstanceStartExtensionPoint'],
                         self.run_check(refs=['org.zstack.header.vm.VmInstanceStartExtensionPoint'], desc=CONTRACT_DESC))
        self.assertEqual([], self.run_check(refs=['org.zstack.kvm.VmNicCleanTrafficIpExtensionPoint'],
                                            desc=CONTRACT_DESC))

    def test_wildcard_does_not_admit_an_extension_point(self):
        # ruling 2: org.zstack.header.message.* in contract-services.txt does not admit an extension interface
        self.platform_classes({'org.zstack.header.message.MessageHandlerExtensionPoint': ((), (), INTERFACE)})
        self.assertEqual(['contract-reference: org.zstack.header.message.MessageHandlerExtensionPoint'],
                         self.run_check(refs=['org.zstack.header.message.MessageHandlerExtensionPoint'],
                                        desc=CONTRACT_DESC))

    def test_bus_interceptors_are_refused_in_contract_mode(self):
        # the platform does not remove an installed bus interceptor when a plugin is unloaded
        self.platform_classes({'org.zstack.header.message.BeforeSendMessageInterceptor': ((), (), INTERFACE),
                               'org.zstack.header.message.AbstractBeforeDeliveryMessageInterceptor': ((), (), 0x421)})
        refs = ['org.zstack.header.message.AbstractBeforeDeliveryMessageInterceptor',
                'org.zstack.header.message.BeforeSendMessageInterceptor']
        self.assertEqual(['contract-reference: %s' % r for r in refs], self.run_check(refs=refs, desc=CONTRACT_DESC))

    def test_identity_session_is_refused_in_contract_mode(self):
        # Session.login() acts as any account; implementation classes of the identity module stay out
        self.plain('org.zstack.identity.Session')
        self.assertEqual(['contract-reference: org.zstack.identity.Session'],
                         self.run_check(refs=['org.zstack.identity.Session'], desc=CONTRACT_DESC))

    def test_contract_mode_admits_the_license_question_not_the_license_manager(self):
        # a plugin asks whether the license is an enterprise one; the manager, which can delete licenses, stays out
        self.platform_classes({'org.zstack.header.plugin.sdk.PlatformLicenseQuery': ((), (), INTERFACE),
                               'org.zstack.license.LicenseManager': ((), (), INTERFACE)})
        self.assertEqual([], self.run_check(refs=['org.zstack.header.plugin.sdk.PlatformLicenseQuery'],
                                            desc=CONTRACT_DESC))
        self.assertEqual(['contract-reference: org.zstack.license.LicenseManager'],
                         self.run_check(refs=['org.zstack.license.LicenseManager'], desc=CONTRACT_DESC))

    def test_contract_mode_admits_the_encryption_query(self):
        # a plugin asks whether secrets are stored encrypted; the platform's implementation of the question stays out
        query = 'org.zstack.header.plugin.sdk.PlatformEncryptionQuery'
        impl = 'org.zstack.core.encrypt.PlatformEncryptionQueryImpl'
        self.platform_classes({query: ((), (), INTERFACE), impl: ((), ('java.lang.Object', query), 0x21)})
        self.assertEqual([], self.run_check(refs=[query], desc=CONTRACT_DESC))
        self.assertEqual(['contract-reference: %s' % impl], self.run_check(refs=[impl], desc=CONTRACT_DESC))

    def test_long_job_requires_own_api_and_matching_uninstall_metadata(self):
        self.platform_has('org.zstack.header.longjob.LongJob')
        job = 'org.zstack.tpm.ExportJob'
        api = 'org.zstack.tpm.APIPlugin_tpm_ExportMsg'
        desc = {'requires': {'contract': '>=1.5'}, 'mn': {'longJobs': [api]}}
        files = {api: make_class(api, supers=('org.zstack.header.message.APIMessage',)),
                 job: make_class(job, supers=('java.lang.Object', 'org.zstack.header.longjob.LongJob'),
                                 annotations=(('Lorg/zstack/header/longjob/LongJobFor;', api),))}
        self.assertEqual([], self.run_check(class_files=files, desc=desc))
        desc['mn']['longJobs'] = [api, api]
        self.assertTrue(self.run_check(class_files=files, desc=desc))
        desc['mn']['longJobs'] = [api]
        files[api] = make_class(api)
        self.assertIn('long job target is not a plugin API: ' + api, self.run_check(class_files=files, desc=desc))
        del files[api]
        self.assertIn('invalid plugin long job: %s for %s' % (job, api), self.run_check(class_files=files, desc=desc))

    def test_contract_mode_admits_tag_definitions(self):
        # TagManagerImpl takes a plugin's @TagDefinition classes when it loads (contract 1.1)
        self.assertEqual([], self.run_check(classes={'org.zstack.tpm.TpmTags': ('Lorg/zstack/header/tag/TagDefinition;',)},
                                            desc=CONTRACT_DESC))

    def test_contract_mode_admits_sensitive_tags(self):
        # the logs mask the tokens of a plugin's tag marked @SensitiveTag (contract 1.3); its handler stays out
        annotation = 'org.zstack.tag.SensitiveTag'
        handler = 'org.zstack.tag.SensitiveTokenTagOutputHandler'
        self.platform_classes({annotation: ((), (), 0x2601), handler: ((), (), 0x21)})
        self.assertEqual([], self.run_check(refs=[annotation], desc=CONTRACT_DESC))
        self.assertEqual(['contract-reference: %s' % handler], self.run_check(refs=[handler], desc=CONTRACT_DESC))

    def test_contract_mode_admits_query_apis_and_inventories(self):
        # QueryFacadeImpl takes a plugin's @Inventory classes and query APIs when it loads (contract 1.1)
        classes = {'org.zstack.tpm.APIQueryTpmMsg': (), 'org.zstack.tpm.APIQueryTpmKeyMsg': (),
                   'org.zstack.tpm.TpmInventory': ('Lorg/zstack/header/search/Inventory;',)}
        supers = {'org.zstack.tpm.APIQueryTpmMsg': ['org.zstack.header.query.APIQueryMessage'],
                  'org.zstack.tpm.APIQueryTpmKeyMsg': ['org.zstack.tpm.APIQueryTpmMsg']}
        self.platform_has('org.zstack.header.query.APIQueryMessage')
        self.assertEqual([], self.run_check(classes=classes, supers=supers, desc=CONTRACT_DESC))

    def test_contract_mode_checks_the_valueof_methods_of_an_inventory(self):
        # the load refuses an @Inventory class without the static valueOf(<entity>) and the static collection valueOf
        inventory = 'Lorg/zstack/header/search/Inventory;'
        one = (0x9, 'valueOf', '(Lorg/zstack/tpm/TpmVO;)Lorg/zstack/tpm/TpmInventory;')
        many = (0x9, 'valueOf', '(Ljava/util/Collection;)Ljava/util/List;')

        def problems(methods, base=None):
            files = {'org.zstack.tpm.TpmInventory': plugin_class('org.zstack.tpm.TpmInventory', inventory, methods,
                                                                    base or 'java.lang.Object')}
            if base:
                files[base] = plugin_class(base, None, [one, many], 'java.lang.Object')
            return [p for p in self.run_check(class_files=files, desc=CONTRACT_DESC) if 'Inventory' in p]
        self.assertEqual([], problems([one, many]))
        missing_one = ('contract-inventory: class[org.zstack.tpm.TpmInventory] annotated by @Inventory but not having'
                       ' a static method valueOf')
        missing_many = ('contract-inventory: class[org.zstack.tpm.TpmInventory] annotated by @Inventory but not having'
                        ' a static collection method valueOf')
        self.assertEqual([missing_many], problems([one]))
        self.assertEqual([missing_one], problems([many]))
        self.assertEqual([missing_one, missing_many], problems([]))
        # an instance method is not one, nor a collection method under the single one's name
        self.assertEqual([missing_one], problems([(0x1, 'valueOf', one[2]), many]))
        self.assertEqual([missing_many], problems([one, (0x9, 'valueOf', '(Ljava/util/Collection;)Ljava/lang/Object;')]))
        # inherited from a class of the plugin, as the load finds them
        self.assertEqual([], problems([], base='org.zstack.tpm.BaseInventory'))

    def test_contract_mode_refuses_query_annotations_it_does_not_carry(self):
        # jdeps reports an annotation on a class, a field or a method as a reference of the class (not one nested as
        # the value of another annotation, nor a class given as a value): @ExpandedQueries on a class and @Queryable
        # on a field are refused, the contract does not carry them
        annotation = ((), (), 0x2601)
        self.platform_classes({'org.zstack.header.query.ExpandedQueries': annotation,
                               'org.zstack.header.query.Queryable': annotation})
        refs = ['org.zstack.header.query.ExpandedQueries', 'org.zstack.header.query.Queryable']
        self.assertEqual(['contract-reference: %s' % r for r in refs], self.run_check(refs=refs, desc=CONTRACT_DESC))

    def test_contract_mode_admits_api_no_see(self):
        # QueryFacadeImpl leaves out the @APINoSee fields of a plugin's inventories it takes at load
        self.platform_classes({'org.zstack.header.rest.APINoSee': ((), (), 0x2601)})
        self.assertEqual([], self.run_check(refs=['org.zstack.header.rest.APINoSee'], desc=CONTRACT_DESC))

    def test_contract_mode_admits_encrypted_columns(self):
        # a plugin keeps a secret in a column of its own entity as the platform does (KVMHostVO.password):
        # @EncryptColumn and @Convert(converter = PasswordConverter.class)
        self.platform_classes({'org.zstack.core.convert.PasswordConverter': ((), (), 0x21),
                               'org.zstack.header.core.encrypt.EncryptColumn': ((), (), 0x2601)})
        refs = ['javax.persistence.Convert', 'org.zstack.core.convert.PasswordConverter',
                'org.zstack.header.core.encrypt.EncryptColumn']
        entity = {'org.zstack.tpm.TpmCredentialVO': (zpkg_tool.ENTITY,)}
        self.assertEqual([], self.run_check(refs=refs, classes=entity, desc=dict(
            CONTRACT_DESC, mn={'entities': ['org.zstack.tpm.TpmCredentialVO']})))

    def test_contract_resource_must_be_own_declared_direct_entity(self):
        base, child = 'org.zstack.header.vo.ResourceVO', 'org.zstack.tpm.TpmVO'
        self.platform_has(base)
        desc = {'requires': {'contract': '>=1.5'}, 'mn': {'entities': [child]}}
        requested = {child: (zpkg_tool.ENTITY,)}
        self.assertEqual([], self.run_check(classes=requested, supers={child: [base]}, desc=desc))
        desc['mn']['entities'] = []
        self.assertIn('undeclared-entity: ' + child, self.run_check(classes=requested, supers={child: [base]}, desc=desc))
        desc['mn']['entities'] = [child]
        self.assertIn('contract-startup-registration: %s (resource)' % child,
                      self.run_check(classes={child: ()}, supers={child: [base]}, desc=desc))

    def test_projects_reach_a_package_with_resources_only_when_each_of_them_has_an_owner(self):
        base, owner = 'org.zstack.header.vo.ResourceVO', 'org.zstack.header.identity.OwnedByAccount'
        thing, plain, rights = 'org.zstack.tpm.TpmVO', 'org.zstack.tpm.TpmLogVO', 'org.zstack.tpm.RBACInfo'
        self.platform_has(base, owner)
        classes = {thing: (zpkg_tool.ENTITY,), plain: (zpkg_tool.ENTITY,),
                   rights: ('normalAPIs', 'org/zstack/header/identity/rbac/RBAC$PermissionBuilder')}

        def refused(contract, supers, given=classes):
            return self.run_check(classes=given, supers=supers, desc={
                'requires': {'contract': contract}, 'mn': {'entities': [thing, plain]}})
        text = ('the package opens APIs to projects and stores resources (TpmVO): declare all its APIs in adminOnlyAPIs, or'
                ' let every one of these resources implement OwnedByAccount')
        self.assertEqual([], refused('>=1.8', {thing: [base, owner]}))
        self.assertEqual([text], refused('>=1.8', {thing: [base]}))
        self.assertEqual([], refused('>=1.7', {thing: [base]}, dict(classes, **{rights: ('adminOnlyAPIs',)})))
        self.assertEqual(['a plugin entity that implements OwnedByAccount must extend ResourceVO, the platform keeps an'
                          ' owner for resources only: ' + plain],
                         refused('>=1.8', {thing: [base, owner], plain: ['java.lang.Object', owner]}))

    def test_contract_mode_keeps_the_deny_lines(self):
        self.plain('org.zstack.header.vm.VmInstanceSpec')
        self.assertEqual('data structures', zpkg_tool.contract_classes(self.platform)['org.zstack.header.vm.VmInstanceSpec'])
        self.assertEqual(['contract-reference: org.zstack.header.vm.VmInstanceSpec'],
                         self.run_check(refs=['org.zstack.header.vm.VmInstanceSpec'], desc=CONTRACT_DESC))


class TestContractReferences(unittest.TestCase):
    """Contract mode end to end: javac compiles the plugin, jdeps reads it as for a real package."""
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        if not shutil.which('javac'):
            self.skipTest('javac is not on PATH')
        self.war = os.path.join(self.tmp, 'war')
        compile_jar(self.tmp, {
            'org/zstack/kvm/KVMAgentCommands.java':
                'package org.zstack.kvm; public class KVMAgentCommands { public static class PingCmd { } }',
            'org/zstack/compute/vm/VmQuotaUtil.java':
                'package org.zstack.compute.vm; public class VmQuotaUtil { public static class VmQuotaStruct { } }',
            'org/zstack/header/vm/VmCanonicalEvents.java':
                'package org.zstack.header.vm; public class VmCanonicalEvents {'
                ' public static final String VM_FULL_STATE_CHANGED_PATH = "/vm/state/change";'
                ' public static class VmStateChangedData { } }',
            'org/zstack/header/vm/VmInstanceSpec.java':
                'package org.zstack.header.vm; public class VmInstanceSpec {'
                ' public static class ImageSpec { } public static class IsoSpec { } public static class VolumeSpec { }'
                ' public ImageSpec getImageSpec() { return null; } }',
            'org/zstack/core/cloudbus/AbstractEventFacadeCallback.java':
                'package org.zstack.core.cloudbus; public abstract class AbstractEventFacadeCallback { }',
            'org/zstack/core/cloudbus/EventFacade.java':
                'package org.zstack.core.cloudbus; public interface EventFacade {'
                ' void off(AbstractEventFacadeCallback cb); }',
            # enums for annotation values: one of the client SDK, outside the contract, and one of the contract
            'org/zstack/sdk/ImageStatus.java': 'package org.zstack.sdk; public enum ImageStatus { Ready }',
            'org/zstack/header/vm/VmInstanceState.java':
                'package org.zstack.header.vm; public enum VmInstanceState { Running }',
            'org/zstack/header/message/Pick.java':
                'package org.zstack.header.message; import java.lang.annotation.*;'
                ' @Retention(RetentionPolicy.RUNTIME) public @interface Pick {'
                ' org.zstack.sdk.ImageStatus status() default org.zstack.sdk.ImageStatus.Ready;'
                ' org.zstack.header.vm.VmInstanceState state() default org.zstack.header.vm.VmInstanceState.Running; }'},
            os.path.join(self.war, 'WEB-INF', 'lib', 'header-5.5.0.jar'))
        add_installer(self, self.war)

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def check(self, body, contract='>=1.0'):
        return self.check_sources({'org/zstack/plugin/tpm/Caller.java':
                                   'package org.zstack.plugin.tpm; public class Caller { Object run() { return %s; } }'
                                   % body}, contract)

    def check_sources(self, sources, contract='>=1.0'):
        stage = tempfile.mkdtemp(dir=self.tmp)
        lib = os.path.join(self.war, 'WEB-INF', 'lib', 'header-5.5.0.jar')
        compile_jar(self.tmp, sources, os.path.join(stage, 'lib', 'tpm-1.0.0.jar'), lib)
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': contract}, 'mn': {'entities': []}}, f)
        return zpkg_tool.check(stage, {BUILD: self.war})

    def check_annotated(self, source):
        """The plugin class Caller is source; Ref, a visible annotation of the plugin, takes classes; Outer, an
        invisible one (class retention), takes a Ref."""
        return self.check_sources({
            'org/zstack/plugin/tpm/Ref.java': 'package org.zstack.plugin.tpm; import java.lang.annotation.*;'
                                              ' @Retention(RetentionPolicy.RUNTIME) public @interface Ref {'
                                              ' Class<?>[] value(); }',
            'org/zstack/plugin/tpm/Outer.java': 'package org.zstack.plugin.tpm; public @interface Outer { Ref value(); }',
            'org/zstack/plugin/tpm/Caller.java': 'package org.zstack.plugin.tpm; ' + source})

    # a top-level class: jdeps sees a nested one already, through the InnerClasses entry javac writes for it
    OUTSIDE = 'org.zstack.compute.vm.VmQuotaUtil.class'
    INSIDE = 'org.zstack.kvm.KVMAgentCommands.PingCmd.class'
    PLACES = {'field': 'public class Caller { @Ref(%s) String f; }',
              'class': '@Ref(%s) public class Caller { }',
              'nested annotation': 'public class Caller { @Outer(@Ref(%s)) void m() { } }',
              'array': 'public class Caller { void m(@Ref({String.class, %s}) String p) { } }'}

    def test_a_class_named_in_an_annotation_is_a_reference(self):
        for place, source in self.PLACES.items():
            self.assertEqual(['contract-reference: org.zstack.compute.vm.VmQuotaUtil'],
                             self.check_annotated(source % self.OUTSIDE), place)

    def test_a_contract_class_named_in_an_annotation_passes(self):
        for place, source in self.PLACES.items():
            self.assertEqual([], self.check_annotated(source % self.INSIDE), place)

    def test_an_enum_value_outside_the_contract_is_refused(self):
        self.assertEqual(['contract-reference: org.zstack.sdk.ImageStatus'], self.check_annotated(
            'public class Caller { @org.zstack.header.message.Pick(status = org.zstack.sdk.ImageStatus.Ready)'
            ' String f; }'))
        self.assertEqual([], self.check_annotated(
            'public class Caller { @org.zstack.header.message.Pick(state = org.zstack.header.vm.VmInstanceState.Running)'
            ' String f; }'))

    def test_nested_class_of_a_listed_holder_passes(self):
        self.assertEqual([], self.check('new org.zstack.kvm.KVMAgentCommands.PingCmd()'))

    def test_a_nested_class_with_a_line_of_its_own_is_open_without_its_outer_class(self):
        spec = 'org.zstack.header.vm.VmInstanceSpec'
        image = 'new %s.ImageSpec()' % spec
        self.assertEqual([], self.check(image, '>=1.9'))
        self.assertEqual(['contract-reference: ' + spec, 'contract-reference: %s$ImageSpec' % spec],
                         self.check(image, '>=1.8'))
        # the outer class made, called, and kept by another class of the plugin
        for use in ('new %s()', '((%s) null).getImageSpec()'):
            self.assertEqual(['contract-reference: ' + spec],
                             self.check('new Object[]{%s, %s}' % (image, use % spec), '>=1.9'), use)
        self.assertEqual(['contract-reference: ' + spec], self.check_sources({
            'org/zstack/plugin/tpm/Caller.java': 'package org.zstack.plugin.tpm; class Caller { Object o = %s; }' % image,
            'org/zstack/plugin/tpm/Keeper.java': 'package org.zstack.plugin.tpm; class Keeper { %s spec; }' % spec}, '>=1.9'))
        for nested in ('IsoSpec', 'VolumeSpec'):
            self.assertIn('contract-reference: %s$%s' % (spec, nested), self.check('new %s.%s()' % (spec, nested), '>=1.9'))

    def test_a_plugin_hears_a_platform_event_with_its_data_and_unsubscribes(self):
        # the data class nested in a *CanonicalEvents class, and EventFacade.off with its parameter type
        self.assertEqual([], self.check(
            'new Object[]{new org.zstack.header.vm.VmCanonicalEvents.VmStateChangedData(), new Runnable() {'
            ' public void run() { ((org.zstack.core.cloudbus.EventFacade) null).off(null); } }}'))
        # a class nested in a platform class outside the contract is still refused
        self.assertEqual(['contract-reference: org.zstack.compute.vm.VmQuotaUtil',
                          'contract-reference: org.zstack.compute.vm.VmQuotaUtil$VmQuotaStruct'],
                         self.check('new Object[]{new org.zstack.header.vm.VmCanonicalEvents.VmStateChangedData(),'
                                    ' new org.zstack.compute.vm.VmQuotaUtil.VmQuotaStruct()}'))

    def test_nested_class_of_an_unlisted_outer_class_is_refused_with_the_outer_class(self):
        self.assertEqual(['contract-reference: org.zstack.compute.vm.VmQuotaUtil',
                          'contract-reference: org.zstack.compute.vm.VmQuotaUtil$VmQuotaStruct'],
                         self.check('new org.zstack.compute.vm.VmQuotaUtil.VmQuotaStruct()'))


class TestAgentCheck(CheckCase):
    def agent_stage(self, files, contract='>=1.0', **agent):
        stage = os.path.join(self.tmp, 'agent-stage')
        os.makedirs(os.path.join(stage, 'agent', 'kvmagent'), exist_ok=True)
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': contract},
                            'kvmagent': dict(agent, plugins='agent/kvmagent/')}, f)
        for name, content in files.items():
            with open(os.path.join(stage, 'agent', 'kvmagent', name), 'w') as f:
                f.write(content)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        return zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps})

    def test_a_router_cut_must_fit_one_router_command(self):
        stage = os.path.join(self.tmp, 'router-big')
        program = os.path.join(stage, 'agent', 'vrouter', 'x86_64', 'plugin')
        os.makedirs(os.path.dirname(program))
        with open('/bin/true', 'rb') as f:
            image = bytearray(f.read())
        image[18:20] = (62).to_bytes(2, 'little')
        with open(program, 'wb') as f:
            f.write(bytes(image) + os.urandom(zpkg_tool.installer_rules(self.war).ROUTER_CUT_LIMIT))
        os.chmod(program, 0o700)
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.7'},
                            'vrouter': {'binary': 'agent/vrouter/{arch}/plugin'}}, f)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        problems = zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps})
        self.assertTrue(any('x86_64' in p and 'MB' in p for p in problems), problems)

    def test_a_router_package_keeps_its_manifest_within_what_zvr_reads(self):
        stage = os.path.join(self.tmp, 'router-many')
        os.makedirs(os.path.join(stage, 'classes'))
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.7'},
                            'vrouter': {'fillIns': ['dnsmasq']}}, f)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        def problems():
            return zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps})
        self.assertEqual([], problems())
        # a line is 64 hex, two spaces, the path and a newline: about 80 bytes
        for i in range(14000):
            open(os.path.join(stage, 'classes', 'f%05d.txt' % i), 'w').close()
        self.assertEqual(['a router takes plugin.yaml and the manifest of at most 1 MiB each: the package has 14001 files'], problems())

    def test_the_types_whose_form_changed_with_1_8_need_it(self):
        for name in ('HostCandidateFilter', 'HostCandidatePreference', 'OperationCheck'):
            name = 'org.zstack.header.plugin.contract.' + name
            self.assertTrue(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 8))), name)
            self.assertFalse(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 7))), name)

    def test_every_contract_has_all_other_types_of_1_8(self):
        services = zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 0))
        for name in ('org.zstack.header.plugin.contract.RouterPluginCommands',
                     'org.zstack.header.plugin.contract.RouterFillIns',
                     'org.zstack.header.plugin.contract.DeclaredDefault',
                     'org.zstack.header.plugin.contract.VmHealthCheck',
                     'org.zstack.header.plugin.contract.VmHealthReview',
                     'org.zstack.header.plugin.contract.PluginDeploymentQuery',
                     'org.zstack.core.config.GlobalConfigValidatorExtensionPoint',
                     'org.zstack.core.config.GlobalConfigException',
                     'org.zstack.resourceconfig.ResourceConfig',
                     'org.zstack.resourceconfig.ResourceConfigValidatorExtensionPoint',
                     'org.zstack.resourceconfig.ResourceConfigUpdateExtensionPoint',
                     'org.zstack.resourceconfig.ResourceConfigDeleteExtensionPoint',
                     'org.zstack.header.query.QueryCondition',
                     'org.zstack.header.storage.addon.primary.ExternalPrimaryStorageSvcBuilder',
                     'org.zstack.kvm.ExternalPrimaryStorageVolumeTOExtensionPoint',
                     'org.zstack.storage.ceph.primary.KVMCephVolumeTO$MonInfo',
                     'org.zstack.core.thread.CoalesceQueue',
                     'org.zstack.core.thread.ReturnValueCoalesceQueue',
                     'org.zstack.tag.SystemTagCreator',
                     'org.zstack.core.db.QueryMore',
                     'org.zstack.header.host.HostNUMANode',
                     'org.zstack.header.vm.VmInstanceDeletionPolicyManager$VmInstanceDeletionPolicy'):
            self.assertTrue(zpkg_tool.allowed(name, *services), name)

    def test_the_types_of_1_9_need_1_9(self):
        for name in ('org.zstack.header.plugin.contract.ConsoleStream',):
            self.assertTrue(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 9))), name)
            self.assertFalse(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 8))), name)

    def test_the_licence_checkers_stay_with_the_platform(self):
        services = zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 8))
        for name in ('PlatformLicenseQuery', 'HostConnectHook', 'PluginUsageChecker'):
            self.assertTrue(zpkg_tool.allowed('org.zstack.header.plugin.sdk.' + name, *services), name)
        for name in ('PluginLicenseChecker', 'LicenseCheckPoint'):
            self.assertFalse(zpkg_tool.allowed('org.zstack.header.plugin.sdk.' + name, *services), name)

    def test_consoleproxy_contract_checks_scope_and_imports(self):
        stage = os.path.join(self.tmp, 'console-stage')
        root = os.path.join(stage, 'agent', 'consoleproxy')
        os.makedirs(root)
        desc = {'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.5'},
                'consoleproxy': {'plugins': 'agent/consoleproxy/'}}
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()

        def check(body, descriptor=desc):
            with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
                yaml.safe_dump(descriptor, f)
            with open(os.path.join(root, 'tpm.py'), 'w') as f:
                f.write(body)
            return zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps})

        code = "from zstacklib.utils import plugin\nself.config['register_sync_uri']('/plugin/tpm/ping', handler)\n"
        self.assertEqual([], check(code))
        self.assertTrue(any('agent-path:' in p for p in check(code.replace('/plugin/tpm/ping', '/console/ping'))))
        self.assertTrue(any('disallowed-agent-import' in p for p in check('from kvmagent import sdk')))

    def test_disallowed_agent_import(self):
        self.assertEqual(['disallowed-agent-import: kvmagent.plugins.vm_plugin in agent/kvmagent/tpm.py'],
                         self.agent_stage({'tpm.py': 'from kvmagent.plugins import vm_plugin\n'}))

    def test_a_plugin_changes_listed_fields_of_commands_alone(self):
        def check(fields):
            return self.agent_stage({'tpm.py': 'from kvmagent import sdk\n'}, '>=1.9', commandFields=fields)
        self.assertEqual([], check({uri: list(fields) for uri, fields in zpkg_tool.COMMAND_FIELDS.items()}))
        self.assertEqual(['kvmagent.commandFields: vni of the host command /network/l2vxlan/createbridge is not a field '
                          'a plugin may change',
                          'kvmagent.commandFields: dstport of the host command /vm/start is not a field a plugin may '
                          'change'], check({'/vm/start': ['dstport'],
                                            '/network/l2vxlan/createbridge': ['dstport', 'vni']}))

    def test_allowed_agent_imports(self):
        self.assertEqual([], self.agent_stage({
            'tpm.py': 'import os\nfrom zstacklib.utils import http, jsonobject\nfrom kvmagent import kvmagent, sdk\n'
                      'from . import helpers as h\n',
            'helpers.py': 'import json\n'}))

    def test_what_the_modules_of_the_hosts_lack_is_named(self):
        self.assertEqual(['missing-member: kvmagent.sdk.no_such_hook', 'missing-member: zstacklib.utils.linux.no_such_function'],
                         self.agent_stage({
                             'tpm.py': 'from zstacklib.utils import linux\nlinux.read_file(linux.no_such_function())\n',
                             'hooks.py': 'from kvmagent import sdk\nsdk.register_before_command("/x", sdk.no_such_hook)\n'}))

    def test_metric_families_are_allowed(self):
        # a collector registered with sdk.register_metric_collector returns prometheus metric families
        self.assertEqual([], self.agent_stage({
            'tpm.py': 'from prometheus_client.core import GaugeMetricFamily\n'}))

    def test_a_part_of_the_descriptor_that_is_no_map_is_named(self):
        self.assertEqual([], self.agent_stage({'tpm.py': ''}))
        stage, jdeps = os.path.join(self.tmp, 'agent-stage'), os.path.join(self.tmp, 'jdeps.txt')
        for part in ('agent/kvmagent/', ['agent/kvmagent/']):
            with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
                yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.0'}, 'kvmagent': part}, f)
            self.assertEqual(['kvmagent must be a map'], zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps}))

    def test_agent_path_outside_the_plugins_prefix_is_refused(self):
        # what the agent refuses at load (an agent part registers paths only under /plugin/<id>/), where the path is
        # a constant: as given, a module's or a class's name bound to one, or constants joined with +
        problems = self.agent_stage({
            'tpm.py': 'from kvmagent import kvmagent\n'
                      'from .paths import SHARED\n'
                      'ECHO = "/host/echo"\n'
                      'OWN = "/plugin/tpm/own"\n'
                      'class TpmPlugin(kvmagent.KvmAgent):\n'
                      '    TAKE = "/vm/start"\n'
                      '    MINE = "/plugin/tpm/v1"\n'
                      '    def start(self):\n'
                      '        server = kvmagent.get_http_server()\n'
                      '        server.register_async_uri(ECHO, self.f)\n'
                      '        server.register_sync_uri(self.TAKE, self.f)\n'
                      '        server.register_raw_uri(uri="/plugin/tpm", func=self.f)\n'
                      '        server.register_async_uri(TpmPlugin.TAKE + "-x", self.f)\n'
                      '        server.register_async_uri("/plugin/" + "tpm-other/v1", self.f)\n'
                      '        server.register_async_uri(SHARED, self.f)\n'
                      '        server.register_async_uri(OWN, self.f)\n'
                      '        server.register_sync_uri(self.MINE, self.f)\n'
                      '        server.register_async_uri("/plugin/tpm/" + "v2", self.f)\n'
                      '        # built at run time: left to the agent\n'
                      '        server.register_async_uri("/%s/x" % self.name, self.f)\n'
                      '        server.register_async_uri(self.path(), self.f)\n',
            'paths.py': 'SHARED = "/plugin/other/v1"\n'})
        self.assertEqual(['agent-path: %s in agent/kvmagent/tpm.py' % p for p in
                          ('/host/echo', '/vm/start', '/plugin/tpm', '/vm/start-x', '/plugin/tpm-other/v1',
                           '/plugin/other/v1')], problems)

    def test_a_name_is_resolved_in_its_own_class_and_module(self):
        # another class's PATH, used only for a command hook, is not the PATH this class registers, nor is another
        # module's
        self.assertEqual([], self.agent_stage({
            'tpm.py': 'from kvmagent import kvmagent, sdk\n'
                      'PATH = "/plugin/tpm/module"\n'
                      'class Watcher(object):\n'
                      '    PATH = "/vm/start"\n'
                      '    def start(self):\n'
                      '        sdk.register_before_command(self.PATH, self.f)\n'
                      'class TpmPlugin(kvmagent.KvmAgent):\n'
                      '    PATH = "/plugin/tpm/v1"\n'
                      '    def start(self):\n'
                      '        kvmagent.get_http_server().register_async_uri(self.PATH, self.f)\n'
                      '        kvmagent.get_http_server().register_async_uri(TpmPlugin.PATH, self.f)\n'
                      '        kvmagent.get_http_server().register_async_uri(PATH, self.f)\n',
            'other.py': 'PATH = "/host/echo"\n'}))

    def test_a_platform_path_through_a_constant_of_its_own_module_is_still_refused(self):
        self.assertEqual(['agent-path: /vm/start in agent/kvmagent/tpm.py',
                          'agent-path: /host/echo in agent/kvmagent/tpm.py',
                          'agent-path: /host/echo in agent/kvmagent/tpm.py'], self.agent_stage({
            'tpm.py': 'from kvmagent import kvmagent\n'
                      'from .other import PATH as ECHO\n'
                      'from . import other\n'
                      'PATH = "/plugin/tpm/module"\n'
                      'class TpmPlugin(kvmagent.KvmAgent):\n'
                      '    PATH = "/vm/start"\n'
                      '    def start(self):\n'
                      '        kvmagent.get_http_server().register_async_uri(self.PATH, self.f)\n'
                      '        kvmagent.get_http_server().register_async_uri(ECHO, self.f)\n'
                      '        kvmagent.get_http_server().register_async_uri(other.PATH, self.f)\n'
                      '        kvmagent.get_http_server().register_async_uri(PATH, self.f)\n',
            'other.py': 'PATH = "/host/echo"\n'}))

    def test_a_name_a_function_binds_is_not_the_modules(self):
        # inside a function that binds the name (an assignment, a parameter, a loop or with target, +=, an import) the
        # module's constant is not what is registered; a module's name bound again (+=, an import) is not resolved. A
        # function that does not bind the name still registers the module's
        self.assertEqual(['agent-path: /vm/start in agent/kvmagent/plain.py'], self.agent_stage({
            'tpm.py': 'from kvmagent import kvmagent, sdk\n'
                      'PATH = "/vm/start"\n'
                      'sdk.register_before_command(PATH, None)\n'
                      'class TpmPlugin(kvmagent.KvmAgent):\n'
                      '    def start(self):\n'
                      '        PATH = "/plugin/tpm/x"\n'
                      '        kvmagent.get_http_server().register_async_uri(PATH, self.f)\n'
                      '    def reg(self, PATH, f):\n'
                      '        kvmagent.get_http_server().register_async_uri(PATH, f)\n'
                      '    def each(self, paths):\n'
                      '        for PATH in paths:\n'
                      '            kvmagent.get_http_server().register_async_uri(PATH, self.f)\n'
                      '        def inner():\n'
                      '            kvmagent.get_http_server().register_async_uri(PATH, self.f)\n'
                      '    def opened(self):\n'
                      '        with self.open() as PATH:\n'
                      '            kvmagent.get_http_server().register_async_uri(PATH, self.f)\n'
                      '    def grown(self):\n'
                      '        kvmagent.get_http_server().register_async_uri(PATH, self.f)\n'
                      '        PATH += "/x"\n'
                      '    def imported(self):\n'
                      '        from .paths import OWN as PATH\n'
                      '        kvmagent.get_http_server().register_async_uri(PATH, self.f)\n',
            'paths.py': 'OWN = "/plugin/tpm/own"\n',
            'grown.py': 'from kvmagent import kvmagent\n'
                        'BASE = "/plugin/tpm"\n'
                        'BASE += "/x"\n'
                        'kvmagent.get_http_server().register_async_uri(BASE, None)\n'
                        'LATER = "/host/echo"\n'
                        'from .paths import OWN as LATER\n'
                        'kvmagent.get_http_server().register_async_uri(LATER, None)\n',
            'plain.py': 'from kvmagent import kvmagent\n'
                        'PATH = "/vm/start"\n'
                        'def start(path):\n'
                        '    other = path\n'
                        '    kvmagent.get_http_server().register_async_uri(PATH, None)\n'}))

    def test_a_raw_stream_path_is_checked_too(self):
        self.assertEqual(['agent-path: /host/file/download in agent/kvmagent/tpm.py'], self.agent_stage({
            'tpm.py': 'from kvmagent import kvmagent\n'
                      'kvmagent.get_http_server().register_raw_stream_uri("/host/file/download", None)\n'
                      'kvmagent.get_http_server().register_raw_stream_uri("/plugin/tpm/download", None)\n'}))

    def test_an_agent_path_removed_outside_the_prefix_is_refused(self):
        # the agent fails a load that removes another path too
        self.assertEqual(['agent-path: /host/echo in agent/kvmagent/tpm.py'], self.agent_stage({
            'tpm.py': 'from kvmagent import kvmagent\n'
                      'kvmagent.get_http_server().unregister_uri("/host/echo")\n'
                      'kvmagent.get_http_server().unregister_uri("/plugin/tpm/v1")\n'}))

    def test_own_module_must_be_imported_relatively(self):
        # the loader gives each plugin a package of its own, absolute imports of its modules do not resolve
        self.assertEqual(['disallowed-agent-import: helpers in agent/kvmagent/tpm.py'],
                         self.agent_stage({'tpm.py': 'import helpers\n', 'helpers.py': ''}))


UI_PART = {'remote': 'ui/remote/', 'routes': 'ui/routes.json', 'menus': 'ui/menus.json', 'slots': 'ui/slots.json',
           'i18n': 'ui/locale/'}


class TestUiCheck(CheckCase):
    def ui_stage(self, ui=None, files=None, requires=None, api_classes=None, driver_api_classes=None):
        stage = os.path.join(self.tmp, 'ui-stage')
        shutil.rmtree(stage, ignore_errors=True)
        os.makedirs(stage)
        with open(os.path.join(self.tmp, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': requires or {'contract': '>=1.8'},
                            'ui': ui if ui is not None else dict(UI_PART)}, f)
        content = {
            'ui/remote/mf-manifest.json': json.dumps({'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'singleton': True}]}),
            'ui/routes.json': '[{"path": "/plugin/tpm/x", "module": "./X"}]',
            'ui/menus.json': '[{"key": "tpm.x", "parent": "network.service", "title": "tpm.menu", "route": "/plugin/tpm/x", "order": 1}]',
            'ui/slots.json': '[{"slot": "detail.tab", "resource": "Host", "module": "./Tab", "title": "tpm.tab"}]',
            'ui/locale/zh-CN.json': '{"tpm.menu": "x", "tpm.tab": "y"}',
            'ui/locale/en-US.json': '{"tpm.menu": "x", "tpm.tab": "y"}',
        }
        content.update(files or {})
        for name, text in content.items():
            if text is None:
                continue
            path = os.path.join(stage, *name.split('/'))
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, 'w') as f:
                f.write(text)
        shutil.copy(os.path.join(self.tmp, 'plugin.yaml'), stage)
        if api_classes:
            os.makedirs(os.path.join(stage, 'lib'), exist_ok=True)
            with zipfile.ZipFile(os.path.join(stage, 'lib', 'tpm.jar'), 'w') as jar:
                for name, supers in api_classes.items():
                    jar.writestr(name.replace('.', '/') + '.class', make_class(name, supers=supers))
        if driver_api_classes:
            os.makedirs(os.path.join(stage, 'drivers'), exist_ok=True)
            with zipfile.ZipFile(os.path.join(stage, 'drivers', 'driver.jar'), 'w') as jar:
                for name, supers in driver_api_classes.items():
                    jar.writestr(name.replace('.', '/') + '.class', make_class(name, supers=supers))
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        return zpkg_tool.check(stage, {BUILD: self.war}, {BUILD: jdeps})

    def test_the_files_plugin_yaml_names_are_in_the_package(self):
        gone = {'ui/routes.json': None, 'ui/menus.json': None}
        self.assertEqual(['ui/routes.json in ui.routes is not in the package', 'ui/menus.json in ui.menus is not in the package'],
                         self.ui_stage(files=gone))
        self.assertEqual([], self.ui_stage({k: v for k, v in UI_PART.items() if v not in gone}, gone))

    def test_a_script_that_cannot_run_again_is_named_not_refused(self):
        def run(**scripts):
            shutil.rmtree(os.path.join(self.tmp, 'ui-stage'), ignore_errors=True)
            self.ui_stage(files=dict(('db/%s.sql' % n, sql) for n, sql in scripts.items()))
            with mock.patch.object(sys, 'argv', ['zpkg_tool.py', 'check', '--plugin-dir', os.path.join(self.tmp, 'ui-stage'),
                                                 '--platform-war', self.tmp]), \
                    mock.patch.object(zpkg_tool, 'platform_build_id', return_value=BUILD), \
                    mock.patch.object(zpkg_tool, 'check', return_value=[]), \
                    mock.patch('sys.stdout', new_callable=io.StringIO) as out, self.assertRaises(SystemExit) as end:
                zpkg_tool.main()
            return end.exception.code, out.getvalue().split('\n')[:-1]
        table = 'CREATE TABLE IF NOT EXISTS `zstack`.`NetTaskVO` (`uuid` varchar(32) NOT NULL);'
        self.assertEqual((0, []), run(V1__a=table, V2__b="CALL ADD_COLUMN('NetTaskVO', 'extra', 'varchar(8)', 1, NULL);"))
        alter = 'ALTER TABLE `zstack`.`NetTaskVO` ADD COLUMN `extra` varchar(8)'
        self.assertEqual((0, ['db/V2__b.sql: may fail when it runs again after a stop half way (a script that was delivered '
                              'must stay as it is): %s' % alter]), run(V1__a=table, V2__b=alter + ';'))

    def test_words_are_for_texts_every_named_release_has(self):
        rules = zpkg_tool.installer_rules(self.war)

        def release(name, **texts):
            path = os.path.join(self.tmp, name)
            with tarfile.open(path, 'w:gz') as tar:
                for language, own in texts.items():
                    # the folder of the modules holds a link to it
                    info = tarfile.TarInfo('./node_modules/.pnpm/@zstack+i18n@file+..+packages+i18n/node_modules/'
                                           + rules.UI_TEXTS % language.replace('_', '-'))
                    data = json.dumps(own).encode('utf-8')
                    info.size = len(data)
                    tar.addfile(info, io.BytesIO(data))
            return path

        def run(texts, *releases):
            self.ui_stage(ui={'terms': 'ui/terms.json'}, requires={'contract': '>=1.8'},
                          files={'ui/terms.json': json.dumps(texts)})
            argv = ['zpkg_tool.py', 'check', '--plugin-dir', os.path.join(self.tmp, 'ui-stage'), '--platform-war', self.war]
            with mock.patch.object(sys, 'argv', argv + (['--ui'] + list(releases) if releases else [])), \
                    mock.patch.object(zpkg_tool, 'platform_build_id', return_value=BUILD), \
                    mock.patch.object(zpkg_tool, 'check', return_value=[]), \
                    mock.patch('sys.stdout', new_callable=io.StringIO) as out, self.assertRaises(SystemExit) as end:
                zpkg_tool.main()
            return end.exception.code, out.getvalue().split('\n')[:-1]
        first = release('a.tgz', zh_CN={'a.b': '{n} 项', 'a.c': 'x'}, en_US={'a.b': '{n} items', 'a.c': 'x'})
        second = release('b.tgz', zh_CN={'a.b': '项'}, en_US={'a.b': 'items'})
        texts = {'texts': {'a.b': {'zh-CN': '{n} 个', 'en-US': '{n} pieces'}, 'a.c': {'zh-CN': 'x', 'en-US': 'y'}}}
        self.assertEqual((0, []), run(texts, first))
        self.assertEqual((1, ['ui/terms.json: a.b in %s has the placeholders {n}, the text of the Cloud UI none (%s)' % (language, second)
                              for language in ('zh-CN', 'en-US')]
                          + ['ui/terms.json: the Cloud UI has no text a.c in zh-CN, en-US (%s)' % second]), run(texts, first, second))
        self.assertEqual((0, ['ui/terms.json: text keys not checked, --ui names the zstack_ui.tgz they are for']), run(texts))
        words = {'zh-CN': 'x', 'en-US': 'y'}
        self.assertEqual((0, []), run({'events': [{'namespace': 'ZStack/Host', 'name': 'Down', 'title': words, 'cause': words,
                                                   'solution': words}]}))
        with self.assertRaisesRegex(ValueError, 'no texts of the Cloud UI in .*c.tgz'):
            zpkg_tool.release_texts(rules, release('c.tgz', zh_CN={}))

    def test_the_queries_of_the_platforms_pages_are_no_interface(self):
        def check(module):
            manifest = json.dumps({'shared': [{'name': module, 'singleton': True}]})
            return self.ui_stage(files={'ui/remote/mf-manifest.json': manifest})[0]

        for inner, functions in (
                ('@apollo/client', 'gql, useFeaturePluginListQuery or useFeaturePluginListRead'),
                ('@apollo/client/react', 'gql, useFeaturePluginListQuery or useFeaturePluginListRead'),
                ('@zstack/gql-cloud', 'useFeaturePluginListRead or useFeaturePluginAccount'),
                ('@zstack/gql-cloud/virtual-shared', 'useFeaturePluginListRead or useFeaturePluginAccount')):
            self.assertEqual('ui-shared: the remote binds %s of the platform, use %s of %s' % (inner, functions, zpkg_tool.UI_TOOLKIT),
                             check(inner))
        self.assertEqual('ui-shared: unsupported module @zstack/gql-cloud-other', check('@zstack/gql-cloud-other'))

    def test_an_entry_names_a_module_the_remote_has(self):
        def check(*names):
            exposes = [{'name': name, 'path': './' + name} for name in names]
            return self.ui_stage(files={'ui/remote/mf-manifest.json': json.dumps({'shared': [], 'exposes': exposes})})

        self.assertEqual([], check('X', 'Tab'))
        self.assertEqual(['ui-module: the remote does not have ./Tab (detail.tab Host)'], check('X', 'Tabs'))

    def test_remote_takes_the_react_of_the_shell(self):
        def check(module, required):
            shared = [{'name': module, 'singleton': True, 'requiredVersion': required}]
            return self.ui_stage(files={'ui/remote/mf-manifest.json': json.dumps({'shared': shared})})

        for module in ('react', 'react/jsx-runtime', 'react-dom'):
            for required in ('^19.3.1', '>=19.0.0 <20.0.0'):
                self.assertEqual([], check(module, required))
            for required in ('^18.3.1', '^19.4.0'):
                self.assertEqual(['ui-shared: %s must request a version range containing React 19.3.1' % module], check(module, required))

    # The entry chunk of a built remote maps module ids to the shared modules it takes from the shell.
    CONSUMES = ('__webpack_require__.consumesLoadingData={moduleIdToConsumeDataMapping:{'
                'aD:{shareScope:"default",shareKey:"@zstack/design-biz-cloud",import:null},'
                '"94":{shareScope:"default",shareKey:"@zstack/utils",import:null},'
                'cLM:{shareScope:"default",shareKey:"@zstack/design-biz-cloud/feature-plugin-v1",import:null}}}')

    def export_problems(self, chunk, contract):
        files = {'ui/remote/static/js/index.js': self.CONSUMES, 'ui/remote/static/js/async/r.js': chunk}
        return [p for p in self.ui_stage(files=files, requires={'contract': contract}) if p.startswith('ui-export')]

    def test_remote_uses_only_exports_of_its_lowest_contract(self):
        page = ('push([["r"],{Pg(t,e,i){i.r(e);var a=i("x0U"),n=i("aD"),r=i(94);let o=(0,n.useAuth)();'
                'e.default=()=>(0,a.jsx)(n.FeaturePluginTable,{rows:r.getFileSize(o)})}}])')
        missing = 'ui-export: %s of %s is not in the UI of contract %s (%s)'
        chunk = 'ui/remote/static/js/async/r.js'
        table = missing % ('FeaturePluginTable', '@zstack/design-biz-cloud', '1.8', chunk)
        auth = missing % ('useAuth', '@zstack/design-biz-cloud', '1.8', chunk)
        size = missing % ('getFileSize', '@zstack/utils', '1.8', chunk)
        self.assertEqual([table, size, auth], self.export_problems(page, '>=1.8'))
        # an older contract has no list of its own and is held to the oldest one
        self.assertEqual([table, size, auth], self.export_problems(page, '>=1.7'))
        known = page.replace('useAuth', 'DetailLink').replace('getFileSize', 'AESCipher')
        self.assertEqual([table], self.export_problems(known, '>=1.8'))
        self.assertEqual([], self.export_problems(known.replace('FeaturePluginTable', 'DataTableBiz'), '>=1.8'))
        # a contract newer than every list is held to the newest one
        toolkit = '{Pg(t,e,i){var n=i("cLM");n.FeaturePluginTable,n.NotYetThere}}'
        for contract, held_to in (('>=1.8', '1.8'), ('>=1.9', '1.9'), ('>=1.10', '1.9')):
            self.assertEqual([missing % ('NotYetThere', '@zstack/design-biz-cloud/feature-plugin-v1', held_to, chunk)],
                             self.export_problems(toolkit, contract))
        self.assertEqual([table], self.export_problems('{Pg(t,e,i){(0,i("aD").FeaturePluginTable)()}}', '>=1.8'))

    def test_queries_and_style_classes_are_those_of_the_page_of_the_platform(self):
        chunk = 'ui/remote/static/js/async/r.js'
        remote = 'let q=(0,r.gql)`query A { vm(id: 1) { uuid name } }`;(0,a.jsx)("div",{className:"flex gone"})'

        def check(text, **files):
            with mock.patch('sys.stdout', new_callable=io.StringIO) as out:
                problems = [p for p in self.ui_stage(files=dict(files, **{chunk: text})) if p.startswith(('ui-query', 'ui-style'))]
            return problems, len(out.getvalue().splitlines())

        # a war without its page package
        self.assertEqual(([], 2), check(remote))
        add_page(self.war)
        self.assertEqual((['ui-query: the page server of the platform does not know Vm.name (%s)' % chunk,
                           'ui-style: the platform has no style class gone (%s)' % chunk], 0), check(remote))
        self.assertEqual(([], 0), check(remote.replace(' name', ''), **{'ui/remote/static/css/r.css': '.gone{color:red}'}))
        self.assertEqual((['ui-query: cannot read %s: the end instead of a name in a query' % chunk], 0), check('let q=r.gql`query A { vm(id: 1) {`'))

    def test_reused_short_names_are_not_shared_exports(self):
        # A minifier gives inner functions and other modules the short name of an import they do not use.
        for code in ('let f=(n,r)=>n.Address4+r', 'let f=n=>n.Address4', 'function f({a:n}){return n.Address4}',
                     'for(let n of t)n.Address4', 'try{t()}catch(n){n.Address4}', 'if(t){let a=1,n=t;n.Address4}',
                     'let f=()=>{var q=[1,2],n;return n.Address4}', 't.n.Address4', 'let f="n.Address4",g=/["`]n.Address4/',
                     'let f=`n.Address4 ${`"n.Address4`}`', 'let f={m(n=1){return n.Address4}}'):
            chunk = '{Pg(t,e,i){var n=i("aD");%s},Qx(t,e,i){var n=t;n.Address4}}' % code
            self.assertEqual([], self.export_problems(chunk, '>=1.8'), code)
        for code in ('let f=(r=n.Address4)=>r', 'let f=`${n.Address4}`', 'let f=r=>n.Address4,g=n=>n.b',
                     'if(t){let n=1}n.Address4', 'let f=t/2;n.Address4', 'let {a:r=n.Address4}=t'):
            chunk = '{Pg(t,e,i){var n=i("aD");%s}}' % code
            self.assertEqual(1, len(self.export_problems(chunk, '>=1.8')), code)

    def test_remote_whose_shared_uses_cannot_be_read_is_refused(self):
        self.assertEqual(['ui-export: cannot read how the remote uses ' + zpkg_tool.UI_TOOLKIT],
                         self.ui_stage(files={'ui/remote/static/js/index.js': 'let a=1'}))
        self.assertEqual(['ui-export: cannot read ui/remote/static/js/async/r.js: unbalanced }'],
                         self.export_problems('i("aD")}', '>=1.8'))

    def test_what_the_build_of_a_remote_names_counts_beside_its_scripts(self):
        toolkit, stats, chunk = zpkg_tool.UI_TOOLKIT, 'ui/remote/mf-stats.json', 'ui/remote/static/js/async/r.js'
        table = '{Pg(t,e,i){var n=i("cLM");n.FeaturePluginTable}}'

        def check(names, code=table, entry=self.CONSUMES):
            shared = [{'name': 'react', 'usedExports': ['useGone']}, {'name': toolkit, 'usedExports': names}]
            files = {'ui/remote/static/js/index.js': entry, chunk: code, stats: json.dumps({'shared': shared})}
            return [p for p in self.ui_stage(files=files, requires={'contract': '>=1.8'}) if p.startswith('ui-export')]

        self.assertEqual([], check(['FeaturePluginTable']))
        lacking = ['ui-export: NotYetThere of %s is not in the UI of contract 1.8 (%s)' % (toolkit, stats)]
        self.assertEqual(lacking, check(['FeaturePluginTable', 'NotYetThere']))
        self.assertEqual(['ui-export: %s does not name FeaturePluginTable of %s, which %s takes: build the page again'
                          % (stats, toolkit, chunk)], check(['Button']))
        # scripts that cannot be read, or name the shared modules in another way
        for code, entry in (('i("cLM")}', self.CONSUMES), (table, 'let a=1')):
            self.assertEqual([], check(['FeaturePluginTable'], code, entry))
            self.assertEqual(lacking, check(['NotYetThere'], code, entry))
            self.assertEqual(1, len(check([], code, entry)))

    def test_ui_export_list_is_read_from_the_shell(self):
        def release(name, exports, places):
            path = os.path.join(self.tmp, name)
            shell = ('[{name:"@zstack/design-biz-cloud",version:"1.2.2",factory:()=>Promise.all([__webpack_require__.e("c9")])'
                     '.then(()=>()=>__webpack_require__("ty"))}]')
            with tarfile.open(path, 'w:gz') as tar:
                for n, text in (('zstack-ui/index.js', shell),
                                ('zstack-ui/ty.js', '{ty(e,t,r){r.r(t),r.d(t,{%s});let n=1}}' % exports),
                                ('zstack-ui-server/ui-config/plugin-places.json', json.dumps(places))):
                    info = tarfile.TarInfo('./' + n)
                    info.size = len(text)
                    tar.addfile(info, io.BytesIO(text.encode()))
            return path
        host = {'slots': ['list.toolbar', 'detail.tab', 'action.hide'], 'type': 'Host', 'actions': ['delete', 'start'],
                'count': {'inventory': 'host', 'resourceType': 'HostVO'}}
        first = release('a.tgz', 'Table:()=>n.Table,"useX":()=>a,Text:()=>({Inner:1})',
                        {'Host': dict(host, export=True), 'Zone': {'slots': ['list.toolbar']}})
        second = release('b.tgz', 'Table:()=>n.Table,Text:()=>b,Only:()=>c',
                         {'Host': dict(host, export=True, actions=['delete', 'stop'])})
        out = os.path.join(self.tmp, 'exports.txt')
        with mock.patch.object(sys, 'argv', ['zpkg_tool.py', 'gen-ui-exports', '--contract', '1.5', '--platform-war', self.war,
                                             '--ui', first, second, '--out', out]):
            zpkg_tool.main()
        self.assertEqual({'@zstack/design-biz-cloud': {'Table', 'Text'}, 'list.toolbar': {'Host'}, 'detail.tab': {'Host'},
                          'action.hide': {'Host', 'Host/delete'}, 'export': {'Host'}, 'count': {'Host'}},
                         zpkg_tool.load_ui_exports(out)[1, 5])
        zpkg_tool.write_ui_exports(out, '1.5', {'@zstack/utils': {'b', 'a'}})
        zpkg_tool.write_ui_exports(out, '1.6', {'@zstack/utils': {'a'}})
        zpkg_tool.write_ui_exports(out, '1.5', {'@zstack/utils': {'c', 'a'}})
        self.assertEqual({(1, 5): {'@zstack/utils': {'a', 'c'}}, (1, 6): {'@zstack/utils': {'a'}}},
                         zpkg_tool.load_ui_exports(out))

    def test_places_have_the_names_of_the_page_of_the_lowest_contract(self):
        exports = os.path.join(self.tmp, 'ui-exports.txt')
        names = {'list.toolbar': {'Cluster', 'VmInstance'}, 'list.column': {'Cluster', 'VmInstance'}, 'export': {'VmInstance'},
                 'detail.tab': {'VpcFirewall'}, 'detail.field': {'VpcFirewall'}, 'globalConfig.field': {'VpcFirewall'},
                 'action.hide': {'Cluster', 'Cluster/delete'}, 'list.filter': {'VmInstance', 'VmInstance/cpuNum'}}
        zpkg_tool.write_ui_exports(exports, '1.7', {'@zstack/utils': {'a'}})
        zpkg_tool.write_ui_exports(exports, '1.8', dict(names, **{'@zstack/utils': {'a'}}))
        zpkg_tool.write_ui_exports(exports, '1.9', dict(
            names, **{'@zstack/utils': {'a'}, 'detail.tab': {'VpcFirewall', 'Zone'}, 'action.hide': {'Cluster', 'Cluster/delete', 'Cluster/stop'}}))

        def check(slot, resource, contract='>=1.8', module='./Part', **more):
            entry = dict({'slot': slot, 'resource': resource, 'module': module, 'title': 'tpm.tab'}, **more)
            with mock.patch.object(zpkg_tool, 'UI_EXPORTS', exports):
                return self.ui_stage(files={'ui/slots.json': json.dumps([entry])}, requires={'contract': contract})
        for slot, resource in (('list.toolbar', 'Cluster'), ('list.column', 'Cluster'), ('detail.tab', 'VpcFirewall'),
                               ('detail.field', 'VpcFirewall')):
            self.assertEqual([], check(slot, resource), slot)
        self.assertEqual(['ui-slot: detail.tab Zone requires contract >=1.9'], check('detail.tab', 'Zone'))
        # a contract without a list of its own is held to the newest one before it
        self.assertEqual([], check('detail.tab', 'Zone', '>=1.10'))
        self.assertEqual(['ui-slot: list.toolbar NoSuchList'], check('list.toolbar', 'NoSuchList'))
        # a contract before the first list is held to that one; the kinds without such a name are always the same
        self.assertEqual(['ui-slot: list.toolbar Vip'], check('list.toolbar', 'Vip', '>=1.7'))
        self.assertEqual([], check('form.field', 'CreateVmInstance'))
        self.assertEqual(['ui-slot: form.field VpcFirewall'], check('form.field', 'VpcFirewall'))
        # the keys of the things of the platform at a place
        for slot, resource, key in (('action.hide', 'Cluster', 'delete'), ('list.filter', 'VmInstance', 'cpuNum')):
            self.assertEqual([], check(slot, resource, module=key), slot)
            self.assertEqual(['ui-slot: %s %s absent: there is no such key at this place' % (slot, resource)],
                             check(slot, resource, module='absent'), slot)
        self.assertEqual(['ui-slot: action.hide Cluster stop requires contract >=1.9'], check('action.hide', 'Cluster', module='stop'))
        # what a list can do beside
        self.assertEqual([], check('list.column', 'VmInstance', column='rate', export=True))
        self.assertEqual(['ui-slot: list Cluster does not support "export"'],
                         check('list.column', 'Cluster', column='rate', export=True))

    def test_an_order_is_one_of_a_list_that_opens_in_it(self):
        exports = os.path.join(self.tmp, 'ui-exports.txt')
        zpkg_tool.write_ui_exports(exports, '1.7', {'@zstack/utils': {'a'}})
        zpkg_tool.write_ui_exports(exports, '1.8', {
            '@zstack/utils': {'a'}, 'detail.tab': {'Host'}, 'list.toolbar': {'Host', 'Cluster.Host', 'VmInstance'},
            'list.defaultOrder': {'Host', 'Host/name', 'VmInstance', 'VmInstance/cpuNum'}})

        def check(resource, value, contract='>=1.8', category='tpm'):
            setting = ('<globalConfig><config><category>%s</category><name>list.defaultOrder.%s</name><type>java.lang.String'
                       '</type><defaultValue>%s</defaultValue></config></globalConfig>' % (category, resource, value))
            with mock.patch.object(zpkg_tool, 'UI_EXPORTS', exports):
                found = self.ui_stage(requires={'contract': contract}, files={'classes/globalConfig/tpm.xml': setting})
            return [problem for problem in found if problem.startswith('ui-slot')]
        for resource, value in (('Host', 'name.asc'), ('Host', 'name.desc'), ('VmInstance', 'cpuNum.desc')):
            self.assertEqual([], check(resource, value))
        self.assertEqual(['ui-slot: list Cluster.Host does not support "list.defaultOrder"'], check('Cluster.Host', 'name.asc'))
        for value, key in (('state.asc', 'state'), ('name.up', "'name.up'"), ('name', "'name'"), ('', "''")):
            self.assertEqual(['ui-slot: list.defaultOrder Host %s: there is no such key at this place' % key], check('Host', value))
        self.assertEqual([], check('Cluster.Host', 'name.asc', category='other'))

    def test_valid_ui_part(self):
        self.assertEqual([], self.ui_stage())

    def test_declared_resource_config_category_and_name_are_bound(self):
        files = {'ui/slots.json': '[{"slot":"detail.field","resource":"VmInstance",'
                                  '"module":"./BootDelay","title":"tpm.delay",'
                                  '"resourceConfigs":[{"category":"vm",'
                                  '"name":"bootMenuSplashTimeout"}]}]'}
        self.assertEqual([], self.ui_stage(files=files))
        invalid = [
            '[]',
            '[{"category":"vm"}]',
            '[{"category":"vm","name":"bootMenuSplashTimeout","extra":"x"}]',
            '[{"category":"vm","name":"bootMenuSplashTimeout"},'
            '{"category":"vm","name":"bootMenuSplashTimeout"}]',
            '[{"category":"../vm","name":"bootMenuSplashTimeout"}]',
        ]
        for declaration in invalid:
            bad_files = {'ui/slots.json': files['ui/slots.json'].replace(
                '[{"category":"vm","name":"bootMenuSplashTimeout"}]', declaration)}
            self.assertTrue(any(p.startswith('ui-resource-configs: detail.field VmInstance') for p in self.ui_stage(files=bad_files)),
                            declaration)
        menu = {'key': 'tpm.x', 'route': '/plugin/tpm/x', 'resourceConfigs': [{'category': 'vm', 'name': 'bootMenuSplashTimeout'}]}
        self.assertEqual(['ui-menu-resource-configs: tpm.x'], self.ui_stage(files={'ui/menus.json': json.dumps([menu])}))

    def test_an_entry_of_the_menus_that_is_no_map_is_refused(self):
        for text in ('["tpm.x"]', '{"key": "tpm.x"}', '[null]'):
            self.assertEqual(['ui-menu: invalid entry'], self.ui_stage(files={'ui/menus.json': text}))
        self.assertEqual(['each file of ui/locale must be a map'], self.ui_stage(files={'ui/locale/en-US.json': '["tpm.x"]'}))

    def test_a_broken_page_file_is_named(self):
        for name, text, problem in (('ui/menus.json', '', 'Expecting value: line 1 column 1 (char 0)'),
                                    ('ui/slots.json', '[{]', 'Expecting property name enclosed in double quotes: line 1 column 3 (char 2)'),
                                    ('ui/locale/en-US.json', '', 'Expecting value: line 1 column 1 (char 0)')):
            self.assertEqual(['%s is not valid JSON: %s' % (name, problem)], self.ui_stage(files={name: text}))

    def test_route_and_slot_required_apis_must_be_package_api_message_classes(self):
        base = 'org.zstack.plugin.tpm.APIBaseMsg'
        api = 'org.zstack.plugin.tpm.APIReadMsg'
        inherited_api = 'org.zstack.plugin.tpm.APIQueryReadMsg'
        not_api = 'org.zstack.plugin.tpm.NotAnApi'
        classes = {base: (API_MESSAGE,), api: (base,), inherited_api: ('org.zstack.header.message.APIQueryMessage',),
                   not_api: ()}
        self.platform_classes({API_MESSAGE: ((), ('org.zstack.header.message.Message',), 0x21),
                               'org.zstack.header.message.APIQueryMessage': ((), (API_MESSAGE,), 0x21),
                               'org.zstack.header.message.Message': ((), (), 0x21)})
        files = {
            'ui/routes.json': '[{"path":"/plugin/tpm/x","module":"./Read",'
                              '"requiredApis":["%s"]}]' % inherited_api,
            'ui/slots.json': '[{"slot":"detail.tab","resource":"Host","module":"./Tab",'
                             '"requiredApis":["%s"]}]' % base,
        }
        self.assertEqual([], self.ui_stage(files=files, api_classes=classes))
        bad = dict(files, **{'ui/routes.json': '[{"path":"/plugin/tpm/x","module":"./Read",'
                             '"requiredApis":["%s"]}]' % not_api})
        self.assertIn('ui-required-apis: %s is not a plugin APIMessage class' % not_api,
                      self.ui_stage(files=bad, api_classes=classes))
        driver_api = 'org.zstack.plugin.tpm.APIDriverOnlyMsg'
        driver_file = {'ui/routes.json': '[{"path":"/plugin/tpm/x","module":"./Read",'
                                        '"requiredApis":["%s"]}]' % driver_api}
        self.assertIn('ui-required-apis: %s is not a plugin APIMessage class' % driver_api,
                      self.ui_stage(files=driver_file, driver_api_classes={driver_api: (API_MESSAGE,)}))

    REFUSED = 'ui-required-apis: a slot declares that it calls no interface, but its part takes %s (%s)'

    def test_remote_with_a_slot_that_calls_no_interface_takes_none_of_the_plugins_own_hooks(self):
        note = {'slot': 'form.field', 'resource': 'CreateVmInstance', 'module': './Note', 'title': 'tpm.tab'}
        chunk = 'ui/remote/static/js/async/r.js'

        def check(names, slot):
            toolkit = '{Pg(t,e,i){var n=i("cLM");%s}}' % ','.join('n.' + name for name in names)
            problems = self.ui_stage(files={
                'ui/remote/static/js/index.js': self.CONSUMES, chunk: toolkit, 'ui/routes.json': '[]',
                'ui/menus.json': '[]', 'ui/slots.json': json.dumps([slot])})
            return [p for p in problems if p.startswith('ui-required-apis')]

        silent = dict(note, requiredApis=[])
        self.assertEqual([], check(['Alert', 'HelperDoc', '__esModule'], silent))
        refused = self.REFUSED
        # it takes input and reads the platform as its user; the interface of the plugin stays closed
        self.assertEqual([], check(['Input', 'gql', 'useFeaturePluginListQuery', 'useFeaturePluginAccount'], silent))
        operations = dict(silent, platformActions=[self.ATTACH])
        for name in ('useFeaturePluginQuery', 'useFeaturePluginRead', 'FeaturePluginResourceFilter'):
            for slot in (silent, operations):
                self.assertEqual([refused % (name, chunk)], check(['Input', name], slot))
        for name in ('useFeaturePluginAction', 'useFeaturePluginImageUpload'):
            self.assertEqual([refused % (name, chunk)], check(['Input', name], silent))
            self.assertEqual([], check(['Input', name], operations))
        # a search field has no code of its own
        field = dict(silent, slot='list.filter', resource='VmInstance', module='description')
        self.assertEqual([], check(['FeaturePluginResourceFilter'], field))

    # The entry script of a built remote names its scripts and what it loads for each part.
    EXPOSES = ('__webpack_require__.u=e=>`static/js/async/${({0:"__federation_expose_Note",k:"__federation_expose_List"})[e]||e}.js`;'
               '__webpack_require__.initializeExposesData={moduleMap:{'
               '"./Note":()=>Promise.all([__webpack_require__.e("j"),__webpack_require__.e(1),__webpack_require__.e(0)])'
               '.then(()=>()=>__webpack_require__("Uc")),'
               '"./List":()=>Promise.all([__webpack_require__.e(1),__webpack_require__.e("k")])'
               '.then(()=>()=>__webpack_require__("RT"))},shareScope:"default"}')

    def test_a_part_that_calls_the_interface_may_stand_beside_one_that_calls_none(self):
        folder = 'ui/remote/static/js/async/'
        note, shared, own, late = (folder + n for n in ('__federation_expose_Note.4a.js', '1.76.js', '__federation_expose_List.4b.js', 'm.4a.js'))

        stats, both = 'ui/remote/mf-stats.json', '{Pg(t,e,i){var n=i("cLM");n.%s}}'

        def check(script, name='useFeaturePluginRead', module='./Note', entry=self.EXPOSES, more='', code=both, named=(), **slot):
            files = {'ui/remote/static/js/index.js': self.CONSUMES + ';' + entry, note: more, script: code.replace('%s', name),
                     stats: json.dumps({'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'usedExports': list(named)}]})}
            slots = [dict({'slot': 'form.field', 'resource': 'CreateVmInstance', 'module': module, 'title': 'tpm.tab', 'requiredApis': []}, **slot),
                     {'slot': 'form.field', 'resource': 'CreateVmInstance', 'module': './List', 'title': 'tpm.tab'}]
            problems = self.ui_stage(files=dict(files, **{'ui/routes.json': '[]', 'ui/menus.json': '[]', 'ui/slots.json': json.dumps(slots)}))
            return [p for p in problems if p.startswith('ui-required-apis')]

        self.assertEqual([], check(own))
        # its own script, one that both parts load and one that a script loads later
        for script in (note, shared, late):
            self.assertEqual([self.REFUSED % ('useFeaturePluginRead', script)], check(script))
        refused = [self.REFUSED % ('useFeaturePluginRead', own)]
        # one part imports the other: the entry loads the script of ./List for ./Note as well, or a script loads it
        self.assertEqual(refused, check(own, entry=self.EXPOSES.replace('__webpack_require__.e("j")', '__webpack_require__.e("k")')))
        self.assertEqual(refused, check(own, more='{Px(t,e,i){i.e("k").then(e)}}'))
        # a part or an entry that cannot be read is held to every script
        self.assertEqual(refused, check(own, module='./Other'))
        self.assertEqual(refused, check(own, entry=''))
        # a script of two such parts runs operations when one of them names them
        for actions, problems in (({'platformActions': [self.ATTACH]}, []), ({}, [self.REFUSED % ('useFeaturePluginAction', shared)])):
            self.assertEqual(problems, check(shared, 'useFeaturePluginAction', **actions))
        # what the build names counts where the scripts show it, and for every part where none shows it or one cannot be read
        self.assertEqual([], check(own, named=['useFeaturePluginRead']))
        # both take it: the script of the part that may not is the one that is named
        self.assertEqual([self.REFUSED % ('useFeaturePluginRead', note)],
                         check(own, more=both % 'useFeaturePluginRead', named=['useFeaturePluginRead']))
        for lost in {'named': ['Input', 'useFeaturePluginRead'], 'name': 'Input'}, {'named': ['useFeaturePluginRead'], 'more': 'i("cLM")}'}:
            self.assertEqual([self.REFUSED % ('useFeaturePluginRead', stats)], check(own, **lost))

    ATTACH = 'org.zstack.header.network.l2.APIAttachL2NetworkToClusterMsg'

    def platform_operations(self):
        """The platform's jar with operations and what is none."""
        message, sync, rest = zpkg_tool.API_MESSAGE, zpkg_tool.API_SYNC_CALL, (zpkg_tool.REST_REQUEST, {'path': '/x'})
        self.platform_classes({
            message: ((), ('java.lang.Object',)), sync: ((), (message,)),
            'org.zstack.header.APICreateMessage': ((), (message,)),
            self.ATTACH: ((), (message,), 0x21, (rest,)),
            'org.zstack.header.image.APIAddImageMsg': ((), ('org.zstack.header.APICreateMessage',), 0x21, (rest,)),
            'org.zstack.header.vm.APIQueryVmInstanceMsg': ((), (sync,), 0x21, (rest,)),
            'org.zstack.header.vm.APIInternalMsg': ((), (message,)),
            'org.zstack.header.vm.VmInstanceVO': ((), ('java.lang.Object',)),
        })

    def test_every_entry_may_name_operations_of_the_platform(self):
        self.platform_operations()
        names = [self.ATTACH, 'org.zstack.header.image.APIAddImageMsg']
        slot = {'slot': 'detail.tab', 'resource': 'Host', 'module': './Tab', 'title': 'tpm.tab', 'platformActions': names}
        route = {'path': '/plugin/tpm/x', 'module': './X', 'platformActions': names}

        def check(entry, kind='slots'):
            return self.ui_stage(files={'ui/%s.json' % kind: json.dumps([entry])})

        self.assertEqual([], check(slot))
        self.assertEqual([], check(route, kind='routes'))
        self.assertEqual(['ui-platform-actions: org.zstack.header.vm.APINotThereMsg is not a class of the platform'],
                         check(dict(slot, platformActions=['org.zstack.header.vm.APINotThereMsg'])))
        for name in ('vm.APIQueryVmInstanceMsg', 'vm.APIInternalMsg', 'vm.VmInstanceVO'):
            self.assertEqual(['ui-platform-actions: org.zstack.header.%s is not an operation of the platform: an API message '
                              'with a REST route, answered by an event' % name],
                             check(dict(slot, platformActions=['org.zstack.header.' + name])))

    def test_optional_locale_translates_a_subset_of_plugin_keys(self):
        self.assertEqual([], self.ui_stage(files={'ui/locale/fr-FR.json': '{"tpm.tab": "Onglet"}'}))
        self.assertIn('ui-i18n: menu', self.ui_stage(files={'ui/locale/fr-FR.json': '{"menu": "Menu"}'}))
        self.assertIn('ui-i18n: tpm.new', self.ui_stage(files={'ui/locale/ja-JP.json': '{"tpm.new": "New"}'}))
        self.assertIn('ui-i18n: tpm.tab', self.ui_stage(files={'ui/locale/de-DE.json': '{"tpm.tab": 3}'}))

    def test_ui_bff_is_refused(self):
        # plugin code does not run in the BFF, which all users share and which cannot unload it
        self.assertEqual(['ui-bff: ui/bff/'], self.ui_stage(files={'ui/bff/index.js': ''}))


class TestAllowlist(unittest.TestCase):
    def missing_entries(self, path):
        allow, deny = zpkg_tool.load_allowlist(path)
        sources = set()
        for root, _, files in os.walk(REPO):
            if '/src/main/java/' in root + '/':
                for f in files:
                    if f.endswith('.java') or f.endswith('.groovy'):
                        rel = os.path.join(root, f).split('/src/main/java/', 1)[1]
                        sources.add(rel.rsplit('.', 1)[0].replace('/', '.'))
        return [p for p in allow + deny if '*' not in p and p.split('$')[0] not in sources]

    def test_contract_services_entries_exist(self):
        self.assertEqual([], self.missing_entries(os.path.join(HERE, 'contract-services.txt')))


class TestPack(CheckCase):
    def make_stage(self):
        stage = os.path.join(self.tmp, 'stage')
        os.makedirs(os.path.join(stage, 'lib'))
        os.makedirs(os.path.join(stage, 'classes', 'serviceConfig'))
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.0'}}, f)
        with open(os.path.join(stage, 'lib', 'tpm-1.0.0.jar'), 'w') as f:
            f.write('jar')
        with open(os.path.join(stage, 'classes', 'serviceConfig', 'tpm.xml'), 'w') as f:
            f.write('<service/>')
        with open(os.path.join(stage, 'README'), 'w') as f:
            f.write('not packed')
        return stage

    def test_pack_manifest_matches_ctl_rule(self):
        pkg = zpkg_tool.pack(self.make_stage(), self.tmp)
        self.assertEqual('tpm-1.0.0.zpkg', os.path.basename(pkg))
        with tarfile.open(pkg, 'r:gz') as tar:
            names = sorted(m.name for m in tar.getmembers() if m.isfile())
            manifest = tar.extractfile(zpkg_tool.MANIFEST).read().decode('utf-8').splitlines()
            expected = ['%s  %s' % (hashlib.sha256(tar.extractfile(n).read()).hexdigest(), n)
                        for n in names if n != zpkg_tool.MANIFEST]
        self.assertEqual(['META-INF/MANIFEST.sha256', 'classes/serviceConfig/tpm.xml', 'lib/tpm-1.0.0.jar', 'plugin.yaml'], names)
        self.assertEqual(expected, manifest)

    def test_pack_includes_agent_files(self):
        stage = self.make_stage()
        os.makedirs(os.path.join(stage, 'agent', 'kvmagent'))
        with open(os.path.join(stage, 'agent', 'kvmagent', 'a.py'), 'w') as f:
            f.write('import os\n')
        pkg = zpkg_tool.pack(stage, self.tmp)
        with tarfile.open(pkg, 'r:gz') as tar:
            manifest = tar.extractfile(zpkg_tool.MANIFEST).read().decode('utf-8')
        self.assertIn('  agent/kvmagent/a.py\n', manifest)

    def test_pack_and_sign_keep_execute_bits_only(self):
        stage = self.make_stage()
        os.makedirs(os.path.join(stage, 'agent', 'kvmagent'))
        for name, mode in (('a.py', 0o664), ('tool.sh', 0o775)):
            path = os.path.join(stage, 'agent', 'kvmagent', name)
            with open(path, 'w') as f:
                f.write('#!/bin/sh\n')
            os.chmod(path, mode)
        key = os.path.join(self.tmp, 'key.pem')
        with open(os.devnull, 'w') as null:
            subprocess.check_call(['openssl', 'genrsa', '-out', key, '2048'], stdout=null, stderr=null)
        pkg = zpkg_tool.pack(stage, self.tmp)
        zpkg_tool.sign(pkg, key)
        with tarfile.open(pkg, 'r:gz') as tar:
            modes = dict((m.name, m.mode) for m in tar.getmembers())
        self.assertEqual(0o644, modes['agent/kvmagent/a.py'])
        self.assertEqual(0o755, modes['agent/kvmagent/tool.sh'])
        self.assertEqual(0o644, modes[zpkg_tool.SIGNATURE])

    def test_pack_includes_ui_files(self):
        stage = self.make_stage()
        os.makedirs(os.path.join(stage, 'ui', 'remote'))
        for name in ('ui/remote/mf-manifest.json', 'ui/routes.json'):
            with open(os.path.join(stage, *name.split('/')), 'w') as f:
                f.write('{}')
        pkg = zpkg_tool.pack(stage, self.tmp)
        with tarfile.open(pkg, 'r:gz') as tar:
            names = [m.name for m in tar.getmembers() if m.isfile()]
            manifest = tar.extractfile(zpkg_tool.MANIFEST).read().decode('utf-8')
        for name in ('ui/remote/mf-manifest.json', 'ui/routes.json'):
            self.assertIn(name, names)
            self.assertIn('  %s\n' % name, manifest)

    def test_sign_then_openssl_verifies(self):
        key, pub = os.path.join(self.tmp, 'key.pem'), os.path.join(self.tmp, 'pub.pem')
        with open(os.devnull, 'w') as null:
            subprocess.check_call(['openssl', 'genrsa', '-out', key, '2048'], stdout=null, stderr=null)
            subprocess.check_call(['openssl', 'rsa', '-in', key, '-pubout', '-out', pub], stdout=null, stderr=null)
        pkg = zpkg_tool.pack(self.make_stage(), self.tmp)
        zpkg_tool.sign(pkg, key)
        with tarfile.open(pkg, 'r:gz') as tar:
            for name in (zpkg_tool.MANIFEST, zpkg_tool.SIGNATURE):
                with open(os.path.join(self.tmp, os.path.basename(name)), 'wb') as f:
                    f.write(tar.extractfile(name).read())
        self.assertEqual(0, subprocess.call(['openssl', 'dgst', '-sha256', '-verify', pub, '-signature',
                                             os.path.join(self.tmp, 'zpkg.sig'), os.path.join(self.tmp, 'MANIFEST.sha256')],
                                            stdout=subprocess.DEVNULL))


class TestTemplate(unittest.TestCase):
    def test_template_builds_with_weaving(self):
        # a plugin's own @Transactional takes effect only woven at build time, as the platform's classes are
        if not shutil.which('mvn'):
            self.skipTest('mvn is not on PATH')
        tmp = tempfile.mkdtemp()
        try:
            project = os.path.join(tmp, 'example')
            shutil.copytree(os.path.join(HERE, 'template'), project, ignore=shutil.ignore_patterns('target'))
            repo = os.environ.get('ZPKG_TEST_M2_REPO')
            subprocess.check_call(['mvn', '-B', '-q', '-o', 'package'] + (['-Dmaven.repo.local=%s' % repo] if repo else []),
                                  cwd=project)
            with zipfile.ZipFile(os.path.join(project, 'target', 'example-1.0.0.jar')) as jar:
                _, strings, _ = zpkg_tool.class_info(jar.read('org/zstack/plugin/example/ExampleTransactional.class'))
            self.assertIn('org/springframework/transaction/aspectj/AnnotationTransactionAspect', strings)
        finally:
            shutil.rmtree(tmp)


class TestStaging(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.project = os.path.join(self.tmp, 'hsm')
        os.makedirs(os.path.join(self.project, 'target'))
        open(os.path.join(self.project, 'pom.xml'), 'w').close()
        open(os.path.join(self.project, 'target', 'hsm-test-1.0.0.jar'), 'w').close()

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def stage(self, desc, ui_dir=None):
        with open(os.path.join(self.project, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump(desc, f)
        stage = zpkg_tool.staging(self.project, self.tmp, ui_dir)
        return sorted(os.path.relpath(os.path.join(d, n), stage) for d, _, ns in os.walk(stage) for n in ns)

    def test_ui_project_goes_to_ui(self):
        # the UI part is a package in zstack-ui-next: its build output is the remote module
        ui = os.path.join(self.tmp, 'ui')
        for name in ('dist/mf-manifest.json', 'dist/static/js/index.js', 'routes.json', 'menus.json', 'slots.json',
                     'locale/zh-CN.json', 'locale/en-US.json', 'src/index.ts', 'package.json'):
            os.makedirs(os.path.dirname(os.path.join(ui, name)), exist_ok=True)
            open(os.path.join(ui, name), 'w').close()
        self.assertEqual(['lib/hsm-test-1.0.0.jar', 'plugin.yaml', 'ui/locale/en-US.json', 'ui/locale/zh-CN.json',
                          'ui/menus.json', 'ui/remote/mf-manifest.json', 'ui/remote/static/js/index.js', 'ui/routes.json',
                          'ui/slots.json'],
                         self.stage({'id': 'hsm-test', 'version': '1.0.0'}, ui))

    def test_ui_only_unpacked_package_stages_external_ui_and_preserves_payload(self):
        project = os.path.join(self.tmp, 'ui-only')
        os.makedirs(os.path.join(project, 'classes'))
        with open(os.path.join(project, 'plugin.yaml'), 'w') as f:
            f.write('id: sample\nversion: 1.0.0\n')
        with open(os.path.join(project, 'classes', 'kept.txt'), 'w') as f:
            f.write('payload')
        ui = os.path.join(self.tmp, 'ui-only-source')
        for name, content in (('dist/mf-manifest.json', '{}'), ('dist/new.js', 'new'),
                              ('routes.json', 'routes'), ('menus.json', 'menus'),
                              ('slots.json', 'slots'), ('locale/zh-CN.json', '{}'),
                              ('locale/en-US.json', '{}')):
            target = os.path.join(ui, name)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(target, 'w') as f:
                f.write(content)
        stage = zpkg_tool.staging(project, self.tmp, ui)
        with open(os.path.join(stage, 'classes', 'kept.txt')) as f:
            self.assertEqual('payload', f.read())
        self.assertTrue(os.path.exists(os.path.join(stage, 'ui', 'remote', 'new.js')))
        self.assertTrue(os.path.exists(os.path.join(stage, 'ui', 'menus.json')))
        self.assertTrue(os.path.exists(os.path.join(stage, 'ui', 'locale', 'zh-CN.json')))
        self.assertIn('ui/remote/new.js', zpkg_tool.package_files(stage))
        self.assertEqual(project, zpkg_tool.staging(project, self.tmp))

    def test_ui_only_package_with_existing_ui_rejects_external_ui_dir(self):
        project = os.path.join(self.tmp, 'existing-ui')
        os.makedirs(os.path.join(project, 'ui'))
        with open(os.path.join(project, 'plugin.yaml'), 'w') as f:
            f.write('id: sample\nversion: 1.0.0\n')
        with self.assertRaisesRegex(SystemExit, 'already has ui/'):
            zpkg_tool.staging(project, self.tmp, self.tmp)

    def test_project_jar_goes_to_lib(self):
        self.assertEqual(['lib/hsm-test-1.0.0.jar', 'plugin.yaml'], self.stage({'id': 'hsm-test', 'version': '1.0.0'}))

    def test_project_jar_declared_as_driver_goes_to_drivers(self):
        desc = {'id': 'hsm-test', 'version': '1.0.0', 'drivers': ['drivers/hsm-test-1.0.0.jar']}
        self.assertEqual(['drivers/hsm-test-1.0.0.jar', 'plugin.yaml'], self.stage(desc))


PLUGIN_EXTENSIONS = 'org.zstack.core.plugin.FeaturePlugin'
PLUGIN_EXTENSION = PLUGIN_EXTENSIONS + 'RuntimeExtensionPoint'
SPRING_FILES = os.path.join(REPO, 'conf', 'springConfigXml')
PREMIUM_SPRING_FILES = os.path.join(REPO, 'premium', 'conf', 'springConfigXml')


def plugin_extensions(path):
    """(bean id, interface) -> the order of its extension of the plugin framework, in a spring file."""
    found = {}
    for bean in ET.parse(path).iter():
        if bean.tag.split('}')[-1] == 'bean' and bean.get('id'):
            for e in bean.iter():
                if e.tag.split('}')[-1] == 'extension' and (e.get('interface') or '').startswith(PLUGIN_EXTENSIONS):
                    found[bean.get('id'), e.get('interface').split('.')[-1]] = e.get('order')
    return found


def extensions_premium_lacks(conf, premium):
    """'<file>: <bean id>[ order <order>]' of each plugin extension of a spring file of conf that the file of the same
    name in premium, which the war takes instead (build/pom.xml), does not declare, or declares with another order."""
    missing = []
    for path in sorted(glob.glob(os.path.join(conf, '**', '*.xml'), recursive=True)):
        name = os.path.relpath(path, conf)
        other = os.path.join(premium, name)
        if os.path.exists(other):
            theirs = plugin_extensions(other)
            missing += ['%s: %s %s%s' % (name, bean[0], bean[1], '' if order is None else ' order %s' % order)
                        for bean, order in sorted(plugin_extensions(path).items())
                        if bean not in theirs or theirs[bean] != order]
    return missing


class TestPremiumSpringFiles(unittest.TestCase):
    """A plugin extension added to a spring file of zstack whose premium copy the war takes is dead in the war unless
    premium's copy has it too (AccountManager.xml in stage 1, resourceConfig.xml in build 6)."""
    def setUp(self):
        if not os.path.isdir(PREMIUM_SPRING_FILES):
            self.skipTest('premium is not checked out at %s' % PREMIUM_SPRING_FILES)

    def test_premium_copies_keep_the_plugin_extensions(self):
        self.assertEqual([], extensions_premium_lacks(SPRING_FILES, PREMIUM_SPRING_FILES))

    def test_the_packer_has_the_contract_floor_of_each_check_of_the_war(self):
        files = {os.path.basename(path): path for folder in (SPRING_FILES, PREMIUM_SPRING_FILES)
                 for path in glob.glob(os.path.join(folder, '*.xml'))}
        declared = {}
        for path in files.values():
            for bean in ET.parse(path).iter():
                if bean.get('class') == 'org.zstack.core.plugin.DeclaredCheck$Point' and len(bean) == 2:
                    declared[bean[0].get('value')] = int(bean[1].get('value'))
        self.assertEqual(dict.fromkeys(zpkg_tool.CHECKS_1_9, 9), declared)

    def test_a_premium_copy_without_the_line_is_found(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, tmp)
        conf, premium = os.path.join(tmp, 'conf'), os.path.join(tmp, 'premium')
        os.makedirs(conf)
        os.makedirs(premium)
        shutil.copy(os.path.join(SPRING_FILES, 'resourceConfig.xml'), conf)
        with open(os.path.join(PREMIUM_SPRING_FILES, 'resourceConfig.xml')) as f:
            lines = f.readlines()
        kept = [l for l in lines if PLUGIN_EXTENSION not in l]
        self.assertEqual(len(lines) - 1, len(kept))
        with open(os.path.join(premium, 'resourceConfig.xml'), 'w') as f:
            f.writelines(kept)
        self.assertEqual(['resourceConfig.xml: ResourceConfigFacade FeaturePluginRuntimeExtensionPoint order 45'], extensions_premium_lacks(conf, premium))

    def test_a_line_without_an_order_is_compared_too(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, tmp)
        spring = ('<beans xmlns="http://www.springframework.org/schema/beans" xmlns:zstack="http://zstack.org/schema/zstack">'
                  '<bean id="Facade" class="org.zstack.Facade"><zstack:plugin>%s</zstack:plugin></bean></beans>')
        for folder, extension in (('conf', '<zstack:extension interface="%s"/>' % PLUGIN_EXTENSION), ('premium', '')):
            os.makedirs(os.path.join(tmp, folder))
            with open(os.path.join(tmp, folder, 'facade.xml'), 'w') as f:
                f.write(spring % extension)
        self.assertEqual(['facade.xml: Facade FeaturePluginRuntimeExtensionPoint'], extensions_premium_lacks(os.path.join(tmp, 'conf'),
                                                                          os.path.join(tmp, 'premium')))


class TestMetricCatalog(unittest.TestCase):
    def test_metric_and_label_additions_are_compatible(self):
        previous = ('# namespace\tmetric\tlabels\n'
                    'ZStack/LoadBalancer\tLoadBalancerBackendSessionNumber\tListenerUuid,NicIpAddress\n')
        current = ('ZStack/LoadBalancer\tLoadBalancerBackendSessionNumber\t'
                   'ListenerUuid,NicIpAddress,ServerGroupUuid\n'
                   'ZStack/LoadBalancer\tLoadBalancerBackendRefusedSessionNumber\t'
                   'ListenerUuid,NicIpAddress\n')
        self.assertEqual([], zpkg_tool.metric_catalog_problems(previous, current))

    def test_metric_removal_or_rename_is_refused(self):
        previous = 'ZStack/LoadBalancer\tLoadBalancerBackendSessionNumber\tListenerUuid,NicIpAddress\n'
        removed = 'ZStack/LoadBalancer\tLoadBalancerBackendRefusedSessionNumber\tListenerUuid,NicIpAddress\n'
        self.assertEqual(['metric-catalog-removed: ZStack/LoadBalancer/LoadBalancerBackendSessionNumber'],
                         zpkg_tool.metric_catalog_problems(previous, removed))

    def test_label_removal_is_refused(self):
        previous = 'ZStack/LoadBalancer\tLoadBalancerBackendSessionNumber\tListenerUuid,NicIpAddress\n'
        current = 'ZStack/LoadBalancer\tLoadBalancerBackendSessionNumber\tListenerUuid\n'
        self.assertEqual(['metric-catalog-label-removed: ZStack/LoadBalancer/LoadBalancerBackendSessionNumber label NicIpAddress'],
                         zpkg_tool.metric_catalog_problems(previous, current))

    def test_real_namespace_catalog_has_stable_labels_and_refuses_removal(self):
        platform_lib = os.environ.get('ZPKG_TEST_PLATFORM_LIB') or os.path.join(
            REPO, 'build', 'target', 'zstack', 'WEB-INF', 'lib')
        if not os.path.isdir(platform_lib):
            self.skipTest('unpacked platform library is unavailable')
        current = zpkg_tool.metric_catalog_text(platform_lib)
        entries = zpkg_tool.metric_catalog_entries(current)
        key = ('ZStack/LoadBalancer', 'LoadBalancerBackendSessionNumber')
        self.assertEqual(set(['ListenerUuid', 'NicIpAddress']), entries[key])

        removed = '\n'.join(line for line in current.splitlines()
                              if 'LoadBalancerBackendSessionNumber' not in line) + '\n'
        self.assertIn('metric-catalog-removed: ZStack/LoadBalancer/LoadBalancerBackendSessionNumber',
                      zpkg_tool.metric_catalog_problems(current, removed))
        renamed = current.replace('LoadBalancerBackendSessionNumber', 'LoadBalancerBackendConnectionCount')
        self.assertIn('metric-catalog-removed: ZStack/LoadBalancer/LoadBalancerBackendSessionNumber',
                      zpkg_tool.metric_catalog_problems(current, renamed))


class TestOneListOfPageSlots(unittest.TestCase):
    """The packer, zstack-ctl and the page know the same slots and places. The other two repositories stand beside this
    one, or where ZPKG_TEST_UTILITY_REPO and ZPKG_TEST_UI_REPO say."""
    def setUp(self):
        war = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, war)
        add_installer(self, war)
        self.rules = zpkg_tool.installer_rules(war)

    def page(self, *names):
        path = os.path.join(beside(self, 'ZPKG_TEST_UI_REPO', 'zstack-ui-next', 'ui-next'), 'packages', 'products', 'cloud', *names)
        with open(path, encoding='utf-8') as f:
            return f.read()

    def toolkit(self, name):
        return self.page('shared', 'design-biz', 'src', 'feature-plugin', name)

    def test_the_page_has_every_name_of_the_packer(self):
        # the page may be ahead by the names of its next release; one that it lost would break installed plugins
        page = self.rules.ui_named_places(json.loads(self.page('bff', 'src', 'ui-config', 'plugin-places.json')))
        packer = zpkg_tool.ui_contract_places()
        self.assertEqual([], sorted(packer[max(packer)] - page))

    def test_a_key_with_another_name_keeps_the_former_one(self):
        places = {'Listener': {'slots': ['action.hide'], 'actions': ['delete.listener'],
                               'renamed': {'actions': {'delete': 'delete.listener'}}}}
        self.assertEqual({('action.hide', 'Listener'), ('action.hide', 'Listener', 'delete'),
                          ('action.hide', 'Listener', 'delete.listener')}, self.rules.ui_named_places(places))

    def test_lists_of_one_query_have_the_same_search_fields(self):
        slots, keys = ['list.column', 'list.filter'], {'state': {'queryType': 'input'}, 'cpuNum': {'queryType': 'range'}}
        shared = {'VmInstance': {'slots': slots, 'searchKeys': keys}, 'Host.VmInstance': {'slots': slots, 'keysOf': 'VmInstance'},
                  'Tag.VmInstance': {'slots': ['list.column'], 'keysOf': 'VmInstance'}}
        written_out = {name: {'slots': place['slots'], 'searchKeys': keys} for name, place in shared.items()}
        self.assertEqual(self.rules.ui_named_places(written_out), self.rules.ui_named_places(shared))
        self.assertIn(('list.filter', 'Host.VmInstance', 'cpuNum'), self.rules.ui_named_places(shared))

    def test_a_related_object_has_the_search_fields_of_its_list(self):
        slots = ['list.column', 'list.filter']
        places = {'LoadBalancer': {'slots': slots, 'searchKeys': {'name': {}}, 'related': {'vip': 'PublicNetwork.Vip'}},
                  'VpcVrouter.LoadBalancer': {'slots': slots, 'keysOf': 'LoadBalancer'},
                  'Tag.LoadBalancer': {'slots': ['list.column'], 'keysOf': 'LoadBalancer'},
                  'Vip': {'slots': slots, 'searchKeys': {'ip': {}, 'ipVersion': {'listOnly': True}}},
                  'PublicNetwork.Vip': {'slots': slots, 'keysOf': 'Vip'}}
        self.assertEqual(
            {('list.filter', name, key) for name in ('LoadBalancer', 'VpcVrouter.LoadBalancer') for key in ('name', 'vip.ip')}
            | {('list.filter', name, key) for name in ('Vip', 'PublicNetwork.Vip') for key in ('ip', 'ipVersion')},
            {place for place in self.rules.ui_named_places(places) if len(place) == 3})

    def test_every_call_of_the_toolkit_is_sorted(self):
        """What a part that calls no interface of its plugin may take: a new hook of the toolkit needs a decision."""
        reads_the_platform = {'useFeaturePluginListQuery', 'useFeaturePluginListRead', 'useFeaturePluginAccount'}
        calls = set(re.findall(r'\buseFeaturePlugin\w+|\bFeaturePluginResourceFilter\b', self.toolkit('toolkit-v1.ts')))
        self.assertEqual(sorted(calls), sorted(reads_the_platform | zpkg_tool.UI_OWN_API_EXPORTS | zpkg_tool.UI_OPERATION_EXPORTS))

    def test_the_page_has_the_same_slots(self):
        table = re.search(r'FEATURE_PLUGIN_SLOTS = (\{.*?\n\}) as const;', self.toolkit('slots.ts'), re.S).group(1)
        page = json.loads(re.sub(r',(\s*[\]}])', r'\1', table))
        self.assertEqual(sorted(self.rules.UI_SLOTS), sorted((kind, name) for kind in page for name in page[kind]))


if __name__ == '__main__':
    unittest.main()
