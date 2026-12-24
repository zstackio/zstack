import glob
import hashlib
import importlib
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
HOT_LIST = os.path.join(HERE, 'hotload-v2.txt')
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


def module_package(tmp, files=None, slots=None, builds=(BUILD,), version='5.5.48.157.1', name='compute'):
    """A module package: its plugin.yaml and {path in the package: bytes}, e.g. mn/WEB-INF/lib/<jar>."""
    desc = {'id': '%s-module' % name, 'type': 'module', 'module': name, 'version': version, 'activation': 'R',
            'platform': {'builds': list(builds)}, 'owns': {'mn': [], 'agent': [], 'ui': [], 'bff': []}}
    if slots:
        desc['provides'] = {'uiSlots': slots}
    path = os.path.join(tmp, '%s-%s.zpkg' % (desc['id'], version))
    with tarfile.open(path, 'w:gz') as tar:
        for n, data in sorted(dict(files or {}, **{'plugin.yaml': yaml.safe_dump(desc).encode()}).items()):
            info = tarfile.TarInfo(n)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return path


def plugin_class(name, annotation, methods, base):
    """A class file of the plugin with an annotation (or none), the methods given and a super class."""
    return make_class(name, (), (base,), annotations=(annotation,) if annotation else (), methods=methods)


REQUIRES_COMPUTE = {'sdk': '>=1.0 <2', 'plugins': [{'id': 'compute-module', 'version': '>=5.5.48.157.1'}]}


class CheckCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.war = os.path.join(self.tmp, 'war')
        self.platform = os.path.join(self.war, 'WEB-INF', 'lib')
        os.makedirs(self.platform)
        for jar in ('header-5.5.0.jar', 'compute-5.5.0.jar', 'gson-2.8.5.jar'):
            open(os.path.join(self.platform, jar), 'w').close()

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

    def run_check(self, *args, **kwargs):
        return self.run_full(*args, **kwargs)[0]

    def run_full(self, refs=(), classes=None, desc=None, plugin_jars=(), global_configs=None, supers=None,
                 class_files=None, drivers=False, agent=False, migrations=None, module_packages=(), files=None):
        stage = os.path.join(self.tmp, 'stage')
        shutil.rmtree(stage, ignore_errors=True)
        os.makedirs(os.path.join(stage, 'lib'))
        d = {'id': 'tpm', 'version': '1.0.0', 'requires': {'sdk': '>=1.0 <2'}, 'mn': {'entities': []},
             'platform': {'builds': [BUILD]}}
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
        if drivers:
            os.makedirs(os.path.join(stage, 'drivers'))
            with zipfile.ZipFile(os.path.join(stage, 'drivers', 'tpm-driver.jar'), 'w') as jar:
                jar.writestr('org/zstack/tpm/Driver.class', make_class('org.zstack.tpm.Driver'))
        if agent:
            os.makedirs(os.path.join(stage, 'agent', 'kvmagent'))
            with open(os.path.join(stage, 'agent', 'kvmagent', 'tpm.py'), 'w') as f:
                f.write('import os\n')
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
        return zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps}, module_packages)


class TestCheck(CheckCase):
    def test_host_targets_require_explicit_pairs_and_contract(self):
        pair = {'hosts': ['ky10sp3-x86_64', 'h84r-aarch64']}
        d = {'requires': {'contract': '>=1.6'}, 'platform': None}
        self.assertEqual([], self.run_check(desc=dict(d, applicability=pair)))
        self.assertIn('host applicability requires contract >=1.6', self.run_check(desc={'applicability': pair}))
        for bad in ({'hosts': []}, {'hosts': 'h84r-x86_64'}, {'hosts': ['h84r-*']},
                    dict(pair, arch=['x86_64']), {'hostOs': ['h84r'], 'arch': ['aarch64']}):
            self.assertTrue(any('applicability' in e for e in self.run_check(desc=dict(d, applicability=bad))))

    def test_reference_outside_hot_list_makes_restart(self):
        problems, activation, reasons = self.run_full(refs=['org.zstack.compute.vm.VmInstanceBase'])
        self.assertEqual([], problems)
        self.assertEqual('R', activation)
        self.assertIn('startup-reference: org.zstack.compute.vm.VmInstanceBase', reasons)

    def test_hot_list_only_stays_hot(self):
        refs = ['org.zstack.header.host.HostVO', 'org.zstack.header.allocator.HostAllocatorFilterExtensionPoint']
        self.assertEqual(([], 'H', []), self.run_full(refs=refs))

    def test_restart_plugin_with_drivers_is_refused(self):
        problems, activation, _ = self.run_full(refs=['org.zstack.compute.vm.VmInstanceBase'], drivers=True)
        self.assertEqual('R', activation)
        self.assertIn('restart-with-drivers: drivers/', problems)

    def test_restart_plugin_with_agent_part_is_built(self):
        problems, activation, _ = self.run_full(refs=['org.zstack.compute.vm.VmInstanceBase'], agent=True)
        self.assertEqual(('R', []), (activation, problems))

    def test_restart_plugin_migrations_may_add(self):
        sql = ("""-- drop table TpmVO when the plugin is gone
CREATE TABLE IF NOT EXISTS `zstack`.`TpmVO` (`uuid` varchar(32) NOT NULL, PRIMARY KEY (`uuid`));
ALTER TABLE `TpmVO` ADD COLUMN `name` varchar(255) DEFAULT NULL, ADD COLUMN state varchar(32) NOT NULL DEFAULT 'On';
ALTER TABLE TpmVO ADD INDEX idxName (name), DROP INDEX idxOld, DROP FOREIGN KEY fkOld;
/* RENAME TABLE TpmVO TO Tpm2VO */
INSERT INTO TpmVO (uuid, name) VALUES ('a', 'DROP TABLE x; rename table y');
DROP PROCEDURE IF EXISTS addTpm;
""")
        problems, activation, _ = self.run_full(refs=['org.zstack.compute.vm.VmInstanceBase'],
                                                migrations={'V2__tpm.sql': sql})
        self.assertEqual(('R', []), (activation, problems))

    def test_restart_plugin_migrations_that_drop_rename_or_change_are_refused(self):
        bad = ['DROP TABLE TpmVO', 'drop view TpmView', 'RENAME TABLE TpmVO TO Tpm2VO',
               'ALTER TABLE TpmVO DROP COLUMN name', 'ALTER TABLE TpmVO ADD COLUMN a int, DROP name',
               'ALTER TABLE TpmVO RENAME TO Tpm2VO', 'ALTER TABLE TpmVO RENAME COLUMN name TO label',
               'ALTER TABLE TpmVO CHANGE name name varchar(64)', 'ALTER TABLE TpmVO MODIFY COLUMN name varchar(16)',
               'ALTER TABLE `TpmVO` ADD COLUMN `size` bigint NOT NULL']
        problems, _, _ = self.run_full(refs=['org.zstack.compute.vm.VmInstanceBase'],
                                       migrations={'V1__tpm.sql': 'CREATE TABLE TpmVO (name varchar(255));',
                                                   'V2__tpm.sql': ';\n'.join(bad) + ';\n'})
        self.assertEqual(['restart-migration: V2__tpm.sql: %s' % s for s in bad], problems)

    def test_migrations_change_only_tables_the_package_creates(self):
        # reading a table of the platform, a temporary table and a procedure are the package's own business
        own = """CREATE TABLE IF NOT EXISTS `zstack`.`TpmVO` (`uuid` varchar(32), at timestamp ON UPDATE CURRENT_TIMESTAMP,
    FOREIGN KEY (`uuid`) REFERENCES `VmInstanceEO` (`uuid`) ON DELETE CASCADE);
CREATE TEMPORARY TABLE Seen AS SELECT uuid FROM VmInstanceEO;
INSERT INTO Seen SELECT uuid FROM VmInstanceEO;
UPDATE `zstack`.`TpmVO` SET name = '; UPDATE HostEO SET x = 1' WHERE uuid IN (SELECT uuid FROM VmInstanceEO);
INSERT INTO TpmVO (uuid) VALUES ('a') ON DUPLICATE KEY UPDATE name = REPLACE(name, 'a', 'b');
ALTER TABLE TpmVO MODIFY COLUMN name varchar(16), DROP COLUMN old;
CREATE INDEX idxName ON TpmVO (name);
DELIMITER $$
CREATE PROCEDURE addY() BEGIN IF 1 THEN ALTER TABLE TpmVO ADD COLUMN y int; END IF; END $$
CREATE PROCEDURE fill(IN kind varchar(32)) BEGIN UPDATE TpmVO SET name = kind; END $$
DELIMITER ;
CALL fill('HostEO');
CALL ADD_COLUMN('TpmVO', 'z', 'varchar(32)', 1, NULL); # CALL ADD_COLUMN('HostEO', 'z', 'varchar(32)', 1, NULL);
CALL `zstack`.CREATE_INDEX("tpmvo", "idxZ", "z");
INSERT INTO TpmVO (name) VALUES ("CALL DROP_COLUMN('HostEO', 'z')");
DELETE a FROM TpmVO a JOIN TpmVO b ON a.name = b.name AND a.uuid > b.uuid;
DELETE t.* FROM `zstack`.`TpmVO` AS t LEFT JOIN VmInstanceEO v ON v.uuid = t.uuid WHERE v.uuid IS NULL;
UPDATE TpmVO t JOIN Seen s ON f(t.uuid, s.uuid),(SELECT uuid, MAX(IFNULL(y, 1)) y FROM VmInstanceEO) v SET t.y = v.y;
SET FOREIGN_KEY_CHECKS = 1;
"""
        self.assertEqual(([], 'H', []), self.run_full(migrations={'V1__tpm.sql': own}))
        bad = ['ALTER TABLE `zstack`.`HostEO` ADD COLUMN x int', "insert ignore into SystemTagVO (uuid) values ('a')",
               'REPLACE SystemTagVO VALUES (1)', 'UPDATE TpmVO, HostEO SET x = 1', 'DELETE FROM other.TpmVO',
               'DROP TABLE IF EXISTS TpmVO, HostEO', 'TRUNCATE HostEO', 'CREATE UNIQUE INDEX i ON HostEO (x)',
               'CREATE TRIGGER t BEFORE INSERT ON HostEO FOR EACH ROW SET NEW.x = 1',
               "CALL ADD_COLUMN('HostEO', 'x', 'varchar(32)', 1, NULL)", 'call `zstack`.`CREATE_INDEX` ("zstack.HostEO", "i", "x")',
               'DELETE t, h FROM TpmVO t JOIN HostEO h ON h.uuid = t.uuid',
               'DELETE FROM h USING TpmVO t, `zstack`.`HostEO` AS h WHERE h.uuid = t.uuid',
               "CREATE PROCEDURE q() BEGIN CALL DROP_COLUMN('HostEO', 'x')", 'END',
               'DELIMITER $$ CREATE TRIGGER t AFTER UPDATE ON HostEO FOR EACH ROW BEGIN SET @x = 1', 'END',
               "DELIMITER // CALL ADD_COLUMN('HostEO', 'x', 'int', 1, NULL)// DELIMITER",
               'CREATE PROCEDURE p() BEGIN ALTER TABLE HostEO ADD x int']
        problems, _, _ = self.run_full(migrations={'V1__tpm.sql': own, 'V2__tpm.sql': ';\n'.join(bad) + ';\nEND;\n'})
        self.assertEqual(['foreign-table: V2__tpm.sql: %s' % s for s in bad if s != 'END'], problems)
        # the join may only read the table, which a subquery can do as well
        bad = ['UPDATE TpmVO t LEFT JOIN `zstack`.`HostEO` h ON t.uuid = h.uuid SET t.x = h.x', 'UPDATE TpmVO AS t, HostEO AS h SET h.x = 1']
        problems, _, _ = self.run_full(migrations={'V1__tpm.sql': own, 'V2__tpm.sql': ';\n'.join(bad) + ';\n'})
        self.assertEqual(['foreign-table: V2__tpm.sql: an UPDATE may read it only in a subquery in brackets: %s' % s for s in bad],
                         problems)
        # what a procedure of the platform changes cannot be read, but for those that get the table first
        bad = ['CALL cleanupUsedIpVO()', 'CALL other.fill()', "CALL RENAME_TABLE('TpmVO', 'TpmKeyVO')",
               "CALL ADD_COLUMN(@t, 'x', 'int', 1, NULL)"]
        problems, _, _ = self.run_full(migrations={'V1__tpm.sql': own, 'V2__tpm.sql': ';\n'.join(bad) + ';\n'})
        self.assertEqual(['foreign-procedure: V2__tpm.sql: %s' % s for s in bad], problems)

    def test_in_use_message_may_be_a_map_of_both_locales(self):
        lifecycle = {'inUseQueries': [
            {'sql': 'SELECT name FROM TpmVO', 'message': {'zh-CN': '请先清除：{rows}', 'en-US': 'clear these first: {rows}'}},
            {'sql': 'SELECT uuid FROM TpmVO', 'message': 'clear these first: {rows}'}]}
        self.assertEqual([], self.run_check(desc={'lifecycle': lifecycle}))

    def test_a_map_without_both_locales_is_refused(self):
        # zstack-ctl's rule, shape for shape: every message present that is neither a non-empty text nor a map giving
        # both locales a non-empty text
        for message in ('', ['clear these first'], 0, 3, True, False, {}, {'zh-CN': '请先清除：{rows}'},
                        {'en-US': 'clear these first: {rows}', 'zh-CN': ''},
                        {'en-US': 'clear these first: {rows}', 'zh-CN': 7},
                        {'en_US': 'clear these first: {rows}', 'zh-CN': '请先清除：{rows}'}):
            # the descriptor is read back with its keys sorted
            lifecycle = {'inUseQueries': [{'sql': 'SELECT name FROM TpmVO', 'message': message}]}
            self.assertEqual(['lifecycle.inUseQueries message must be a text or give both zh-CN and en-US: %s'
                              % (message,)], self.run_check(desc={'lifecycle': lifecycle}), message)

    def test_extra_locales_of_an_in_use_message_are_let_through(self):
        lifecycle = {'inUseQueries': [{'sql': 'SELECT name FROM TpmVO', 'message': {
            'en-US': 'clear these first: {rows}', 'ja-JP': '{rows}', 'zh-CN': '请先清除：{rows}'}}]}
        self.assertEqual([], self.run_check(desc={'lifecycle': lifecycle}))

    def test_what_zstack_ctl_refuses_otherwise_is_left_to_it(self):
        # a check without a message, a check that is not a map, a statement that is not one SELECT
        lifecycle = {'inUseQueries': [{'sql': 'SELECT name FROM TpmVO'}, {'sql': 'SELECT 1', 'message': None},
                                      'SELECT name FROM TpmVO', {'sql': 'DELETE FROM TpmVO', 'message': 'x {rows}'}]}
        self.assertEqual([], self.run_check(desc={'lifecycle': lifecycle}))

    def test_a_malformed_lifecycle_is_a_problem(self):
        for lifecycle, problem in ((['inUseQueries'], "lifecycle must be a map: ['inUseQueries']"),
                                   ('cleanup', 'lifecycle must be a map: cleanup'),
                                   ({'inUseQueries': 'SELECT 1'}, 'lifecycle.inUseQueries must be a list: SELECT 1'),
                                   ({'inUseQueries': 3}, 'lifecycle.inUseQueries must be a list: 3'),
                                   ({'cleanup': 'DELETE FROM TpmVO'}, 'lifecycle.cleanup must be a list: DELETE FROM TpmVO'),
                                   ({'cleanup': 3}, 'lifecycle.cleanup must be a list: 3')):
            self.assertEqual([problem], self.run_check(desc={'lifecycle': lifecycle}), lifecycle)

    CLEANUP_FORM = ('lifecycle.cleanup takes one DELETE FROM <table> [WHERE <condition>] per entry, without WHERE only on '
                    'a table of the plugin, and without SELECT, USING, JOIN, ORDER BY, LIMIT, # ; " ` $ \\: %s')

    def test_cleanup_takes_one_delete_from_one_table(self):
        # zstack-ctl's rule (cleanup_reason) and text, on the statement without its comments, in every mode: the rows a
        # statement deletes are fixed by its table and its condition, so a backup can hold them before it runs
        refused = ["DELETE FROM SystemTagVO WHERE resourceUuid = 'a' # x", 'DELETE FROM zstack.SystemTagVO WHERE a = 1',
                   'DELETE FROM SystemTagVO s WHERE s.a = 1', 'DELETE FROM SystemTagVO AS s WHERE s.a = 1',
                   'DELETE LOW_PRIORITY FROM SystemTagVO WHERE a = 1', 'DELETE QUICK FROM SystemTagVO WHERE a = 1',
                   'DELETE IGNORE FROM SystemTagVO WHERE a = 1', 'DELETE s FROM SystemTagVO s WHERE s.a = 1',
                   'DELETE FROM SystemTagVO, TpmVO WHERE a = 1', 'DELETE FROM SystemTagVO USING SystemTagVO WHERE a = 1',
                   'DELETE FROM SystemTagVO WHERE a IN (SELECT uuid FROM TpmVO)',
                   'DELETE FROM SystemTagVO WHERE a = 1 AND b IN (x JOIN y)', 'DELETE FROM SystemTagVO WHERE a = 1 '
                   'ORDER BY b', 'DELETE FROM SystemTagVO WHERE a = 1 limit 5', 'DELETE FROM SystemTagVO',
                   'DELETE FROM TpmVO LIMIT 1', 'DELETE FROM _TpmVO', "DELETE FROM SystemTagVO WHERE a = 'x",
                   'DELETE FROM SystemTagVO WHERE', 'DELETE FROM SystemTagVO WHERE a = 1; DELETE FROM TpmVO',
                   'DELETE FROM SystemTagVO WHERE a = "x"', 'DELETE FROM SystemTagVO WHERE a = `x`',
                   'DELETE FROM SystemTagVO WHERE a = $x', 'DELETE FROM SystemTagVO WHERE a = \'\\\'',
                   'UPDATE SystemTagVO SET a = 1', 'DELETE FROM SystemTagVO WHERE a = 1\nOrDeR\n  By b',
                   'DELETE FROM org.zstack.tpm.TpmVO']
        # keywords in any case across lines, comments removed, a keyword inside a string literal, the plugin's own table
        # (a table its schema files create) without WHERE
        accepted = ["DELETE FROM SystemTagVO WHERE name = 'LIMIT'", "delete\n  from SystemTagVO\twhere name = 'it''s select'",
                    "/* tags */ DELETE FROM SystemTagVO WHERE resourceUuid = 'a' -- the preset", 'DELETE FROM TpmVO']
        schema = {'V1__tpm.sql': 'CREATE TABLE IF NOT EXISTS `zstack`.`TpmVO` (`uuid` varchar(32) NOT NULL);\n'}
        for mode in ({}, {'requires': {'sdk': '>=1.0 <2', 'contract': '>=1.0'}, 'platform': None}):
            desc = dict(mode, lifecycle={'cleanup': refused + accepted})
            self.assertEqual([self.CLEANUP_FORM % s for s in refused],
                             self.run_check(desc=desc, migrations=schema), mode)

    def test_cleanup_own_table_is_what_the_schema_creates(self):
        # as zstack-ctl: a table a schema file creates (even a non-entity join or native-SQL table) may be deleted
        # whole; a declared entity whose table the schema does not create (and an @Table(name=...) class) may not
        schema = {'V1__tpm.sql': 'CREATE TABLE IF NOT EXISTS `zstack`.`TpmRefVO` (`id` bigint NOT NULL);\n'
                                  'CREATE TABLE zstack.TpmActualVO (uuid varchar(32));\n'}
        desc = {'mn': {'entities': ['org.zstack.tpm.TpmDeclaredVO', 'org.zstack.tpm.TpmVO']},
                'lifecycle': {'cleanup': ['DELETE FROM TpmRefVO', 'DELETE FROM TpmActualVO']}}
        # both tables are created by the schema: accepted, though TpmRefVO is no entity and TpmActualVO's entity
        # class name (TpmVO, mapped by @Table(name="TpmActualVO")) differs
        self.assertEqual([], self.run_check(desc=desc, migrations=schema))
        # a declared entity the schema does not create, and the mapped entity's own class name, are not own tables
        refused = {'mn': {'entities': ['org.zstack.tpm.TpmDeclaredVO', 'org.zstack.tpm.TpmVO']},
                   'lifecycle': {'cleanup': ['DELETE FROM TpmDeclaredVO', 'DELETE FROM TpmVO']}}
        self.assertEqual([self.CLEANUP_FORM % s for s in ('DELETE FROM TpmDeclaredVO', 'DELETE FROM TpmVO')],
                         self.run_check(desc=refused, migrations=schema))
        # a table another database qualifies, and a temporary table, are not the plugin's
        other = {'lifecycle': {'cleanup': ['DELETE FROM OtherVO', 'DELETE FROM TmpVO']}}
        self.assertEqual([self.CLEANUP_FORM % s for s in ('DELETE FROM OtherVO', 'DELETE FROM TmpVO')],
                         self.run_check(desc=other, migrations={
                             'V1.sql': 'CREATE TABLE `other`.`OtherVO` (`id` bigint);\n'
                                       'CREATE TEMPORARY TABLE zstack.TmpVO (id bigint);\n'}))

    def test_every_existing_plugins_cleanup_passes(self):
        # premium's trusted-ip, vm-lifetime-retire and project-retire-notice, the net-probe example, probe-registry;
        # each own table read from its schema files' CREATE TABLE, as zstack-ctl does
        existing = {'trusted-ip': (['DELETE FROM TrustedIpVO'],
                                   ['CREATE TABLE `zstack`.`TrustedIpVO` (`uuid` varchar(32));']),
                    'vm-lifetime-retire': ([
                        "DELETE FROM SystemTagVO WHERE resourceUuid = 'f66eaeea6d73423cb72b11c4ad58937b'",
                        "DELETE FROM AccountResourceRefVO WHERE resourceUuid = 'f66eaeea6d73423cb72b11c4ad58937b'",
                        "DELETE FROM EventSubscriptionVO WHERE uuid = 'f66eaeea6d73423cb72b11c4ad58937b'",
                        "DELETE FROM ResourceVO WHERE uuid = 'f66eaeea6d73423cb72b11c4ad58937b'",
                        'DELETE FROM VmLifetimeRetireVO'],
                        ['CREATE TABLE `zstack`.`VmLifetimeRetirePolicyVO` (`uuid` varchar(32));',
                         'CREATE TABLE `zstack`.`VmLifetimeRetireVO` (`uuid` varchar(32));']),
                    'project-retire-notice': ([
                        "DELETE FROM SystemTagVO WHERE resourceUuid = 'e273a3ae25bd450a97bd2842c6101cf6'",
                        "DELETE FROM AccountResourceRefVO WHERE resourceUuid = 'e273a3ae25bd450a97bd2842c6101cf6'",
                        "DELETE FROM EventSubscriptionVO WHERE uuid = 'e273a3ae25bd450a97bd2842c6101cf6'",
                        "DELETE FROM ResourceVO WHERE uuid = 'e273a3ae25bd450a97bd2842c6101cf6'",
                        'DELETE FROM ProjectRetireNoticeVO'],
                        ['CREATE TABLE `zstack`.`ProjectRetireNoticeVO` (`uuid` varchar(32));']),
                    'net-probe': (['DELETE FROM NetProbeResultVO', 'DELETE FROM NetProbeTaskVO'],
                                  ['CREATE TABLE IF NOT EXISTS `zstack`.`NetProbeTaskVO` (`uuid` varchar(32));',
                                   'CREATE TABLE IF NOT EXISTS `zstack`.`NetProbeResultVO` (`uuid` varchar(32));']),
                    'probe-registry': ([
                        "DELETE FROM SystemTagVO WHERE resourceUuid = '5f0b1e7c2a8d4c3e9b6a1d2f3e4c5b6a'",
                        "DELETE FROM AccountResourceRefVO WHERE resourceUuid = '5f0b1e7c2a8d4c3e9b6a1d2f3e4c5b6a'",
                        "DELETE FROM EventSubscriptionVO WHERE uuid = '5f0b1e7c2a8d4c3e9b6a1d2f3e4c5b6a'",
                        "DELETE FROM ResourceVO WHERE uuid = '5f0b1e7c2a8d4c3e9b6a1d2f3e4c5b6a'"],
                        ['CREATE TABLE `zstack`.`ProbeRegistryRecordVO` (`uuid` varchar(32));'])}
        for key, (statements, creates) in existing.items():
            self.assertEqual([], self.run_check(desc={'lifecycle': {'cleanup': statements}},
                             migrations={'V1.sql': '\n'.join(creates)}), key)

    def test_a_version_zstack_ctl_cannot_keep_is_refused(self):
        for version in ('1.2.4_1', '1.2.4+b5'):
            self.assertEqual(['version: %s: only letters, digits, dots and hyphens' % version],
                             self.run_check(desc={'version': version}))
        for version in ('1.2.4-rc1', 1.2):
            self.assertEqual([], self.run_check(desc={'version': version}))

    def test_hot_plugin_migrations_may_drop_a_table_of_the_package(self):
        self.assertEqual(([], 'H', []), self.run_full(migrations={'V1__tpm.sql': 'CREATE TABLE TpmVO (x int);',
                                                                  'V2__tpm.sql': 'DROP TABLE TpmVO;'}))

    def test_allowed_inventory_reference(self):
        self.assertEqual([], self.run_check(refs=['org.zstack.header.vm.VmInstanceInventory']))

    def test_deny_overrides_allow(self):
        problems, activation, reasons = self.run_full(refs=['org.zstack.header.vm.VmInstanceSpec'])
        self.assertEqual(([], 'R'), (problems, activation))
        self.assertIn('startup-reference: org.zstack.header.vm.VmInstanceSpec', reasons)
        allow, deny = ['org.zstack.header.vm.*'], ['org.zstack.header.vm.VmInstanceSpec']
        self.assertFalse(zpkg_tool.allowed('org.zstack.header.vm.VmInstanceSpec', allow, deny))
        self.assertTrue(zpkg_tool.allowed('org.zstack.header.vm.VmNicInventory', allow, deny))

    def test_calling_kvmagent_is_allowed(self):
        # what javac emits for sending KVMHostAsyncHttpCallMsg to a host with a callback and an AgentResponse subclass
        refs = ['org.zstack.core.cloudbus.CloudBusCallBack', 'org.zstack.header.core.AsyncBackup',
                'org.zstack.header.host.HostConstant', 'org.zstack.kvm.KVMHostAsyncHttpCallMsg',
                'org.zstack.kvm.KVMAgentCommands', 'org.zstack.kvm.KVMAgentCommands$AgentCommand',
                'org.zstack.kvm.KVMAgentCommands$AgentResponse']
        self.assertEqual([], self.run_check(refs=refs))

    def test_other_agent_commands_make_restart(self):
        self.assertEqual(['startup-reference: org.zstack.kvm.KVMAgentCommands$AttachNicCommand'],
                         self.run_full(refs=['org.zstack.kvm.KVMAgentCommands$AttachNicCommand'])[2])

    def test_reading_hosts_is_allowed(self):
        # what javac emits for checking a host with Q/HostVO_ and a foreign key to HostEO
        refs = ['org.zstack.header.host.HostVO', 'org.zstack.header.host.HostVO_',
                'org.zstack.header.host.HostEO', 'org.zstack.header.host.HostStatus']
        self.assertEqual([], self.run_check(refs=refs))

    def test_reading_hosts_woven_is_allowed(self):
        # the AspectJ compiler of the template names the declaring metamodel of HostVO_.uuid, HostAO_
        self.assertEqual([], self.run_check(refs=['org.zstack.header.host.HostAO_']))

    def test_host_base_class_makes_restart(self):
        self.assertEqual(([], 'R', ['startup-reference: org.zstack.header.host.HostAO']),
                         self.run_full(refs=['org.zstack.header.host.HostAO']))

    def test_hooks_read_at_start_make_restart(self):
        # spec N1, C8 and S1: their consumers reach only what was registered when the platform started
        hooks = ['org.zstack.header.network.l2.L2NetworkRealizationExtensionPoint',
                 'org.zstack.header.vm.AfterReleaseVmNicExtensionPoint',
                 'org.zstack.header.storage.addon.primary.PrimaryStorageControllerSvc',
                 'org.zstack.header.storage.addon.primary.PrimaryStorageNodeSvc']
        problems, activation, reasons = self.run_full(refs=hooks)
        self.assertEqual(([], 'R'), (problems, activation))
        self.assertEqual(sorted('startup-reference: ' + h for h in hooks), sorted(reasons))

    def test_jdk_reference_is_not_checked(self):
        self.assertEqual([], self.run_check())

    def test_error_code_prefix(self):
        classes = {'org.zstack.tpm.TpmErrors': ('ORG_ZSTACK_PLUGIN_TPM_10000', 'ORG_ZSTACK_CORE_PLUGIN_10002')}
        self.assertEqual(['error-code-prefix: ORG_ZSTACK_CORE_PLUGIN_10002'], self.run_check(classes=classes))

    def test_the_tables_that_kept_a_package_installed_are_named_as_gone(self):
        self.assertEqual(['lifecycle.inUse is no longer supported, declare lifecycle.inUseQueries'],
                         self.run_check(desc={'lifecycle': {'inUse': ['TpmVO']}}))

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
        # a hot-loaded plugin may declare a String config secret with no default or value
        self.assertEqual([], self.run_check(global_configs={'tpm.xml': self._secret_config()}))

        # only a hot-loaded plugin's config may be secret; a restart-taking plugin's is refused
        problems, activation, _ = self.run_full(refs=['org.zstack.compute.vm.VmInstanceBase'],
                                                global_configs={'tpm.xml': self._secret_config()})
        self.assertEqual('R', activation)
        self.assertIn('config-secret: tpm.xml: the config tpm.key is declared secret;'
                      " only a hot-loaded plugin's config may be", problems)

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

        # the element is read as the node's XML reader reads an xsd:boolean: '1' (and ' 1 ') is true, so a
        # restart-taking plugin's '<secret>1</secret>' is refused here, not at the node's start
        problems, activation, _ = self.run_full(refs=['org.zstack.compute.vm.VmInstanceBase'],
                                                global_configs={'tpm.xml': self._secret_config(secret='1')})
        self.assertEqual('R', activation)
        self.assertIn('config-secret: tpm.xml: the config tpm.key is declared secret;'
                      " only a hot-loaded plugin's config may be", problems)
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

    def test_query_api_makes_restart_not_refused(self):
        # the platform registers query APIs at start only
        classes = {'org.zstack.tpm.APIQueryTpmMsg': (), 'org.zstack.tpm.APIQueryTpmKeyMsg': ()}
        supers = {'org.zstack.tpm.APIQueryTpmMsg': ['org.zstack.header.query.APIQueryMessage'],
                  'org.zstack.tpm.APIQueryTpmKeyMsg': ['org.zstack.tpm.APIQueryTpmMsg']}
        self.platform_has('org.zstack.header.query.APIQueryMessage')
        self.assertEqual(([], 'R', ['startup-registration: org.zstack.tpm.APIQueryTpmKeyMsg (query API)',
                                    'startup-registration: org.zstack.tpm.APIQueryTpmMsg (query API)']),
                         self.run_full(classes=classes, supers=supers))

    def test_other_startup_registrations_make_restart(self):
        classes = {'org.zstack.tpm.TpmInventory': ('Lorg/zstack/header/search/Inventory;',),
                   'org.zstack.tpm.TpmVO': (zpkg_tool.ENTITY,),
                   'org.zstack.tpm.TpmJob': ('Lorg/zstack/header/longjob/LongJobFor;',),
                   'org.zstack.tpm.TpmNamespace': (),
                   'org.zstack.tpm.TpmMetrics': ()}
        supers = {'org.zstack.tpm.TpmVO': ['org.zstack.header.vo.ResourceVO'],
                  'org.zstack.tpm.TpmNamespace': ['org.zstack.zwatch.namespace.AbstractNamespace'],
                  'org.zstack.tpm.TpmMetrics': ['java.lang.Object', 'org.zstack.zwatch.datatype.Namespace']}
        self.platform_has('org.zstack.header.vo.ResourceVO', 'org.zstack.zwatch.namespace.AbstractNamespace',
                          'org.zstack.zwatch.datatype.Namespace')
        problems, activation, reasons = self.run_full(classes=classes, supers=supers,
                                                      desc={'mn': {'entities': ['org.zstack.tpm.TpmVO']}})
        self.assertEqual(([], 'R'), (problems, activation))
        self.assertEqual(['startup-registration: org.zstack.tpm.TpmInventory (inventory)',
                          'startup-registration: org.zstack.tpm.TpmJob (long job)',
                          'startup-registration: org.zstack.tpm.TpmMetrics (zwatch namespace)',
                          'startup-registration: org.zstack.tpm.TpmNamespace (zwatch namespace)',
                          'startup-registration: org.zstack.tpm.TpmVO (resource)'], reasons)

    def test_system_tag_definitions_make_restart(self):
        # the platform reads @TagDefinition classes at start only
        classes = {'org.zstack.tpm.TpmSystemTags': ('Lorg/zstack/header/tag/TagDefinition;',)}
        self.assertEqual(([], 'R', ['startup-registration: org.zstack.tpm.TpmSystemTags (system tag)']),
                         self.run_full(classes=classes))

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
                            'platform': {'builds': [BUILD]}}, f)
        with zipfile.ZipFile(os.path.join(stage, 'drivers', 'hsm.jar'), 'w') as jar:
            jar.writestr('org/zstack/hsm/Driver.class', make_class('org.zstack.hsm.Driver'))
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        with open(jdeps, 'w') as f:
            f.write('      -> org.zstack.abstraction.crypto.CryptoClientDriver    header-5.5.0.jar\n')
        self.assertEqual(([], 'H', []), zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps}))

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

    def test_build_id_from_platform_commits(self):
        commits = 'zstack-utility %s\nzstack %s\npremium %s\nzstack-ui-next %s\n' % ('c' * 40, 'a' * 40, 'b' * 40, 'd' * 40)
        canonical = ''.join('%s %s\n' % kv for kv in sorted(
            [('premium', 'b' * 40), ('zstack', 'a' * 40), ('zstack-ui-next', 'd' * 40), ('zstack-utility', 'c' * 40)]))
        expected = '5.5.48.157@' + hashlib.sha1(canonical.encode()).hexdigest()[:12]
        self.assertEqual(expected, zpkg_tool.platform_commits_build('ZStack 5.5.48.157\n', commits))
        war = os.path.join(self.tmp, 'war')
        os.makedirs(war)
        for name, text in (('VERSION', 'ZStack Cloud 5.5.48.157\n'), ('git-commit', 'commit %s\n' % ('e' * 40)),
                           ('platform-commits', commits)):
            with open(os.path.join(war, name), 'w') as f:
                f.write(text)
        self.assertEqual(expected, zpkg_tool.platform_build_id(war))

    def test_platform_commits_missing_a_repo_is_refused(self):
        commits = 'zstack %s\npremium %s\nzstack-utility %s\n' % ('a' * 40, 'b' * 40, 'c' * 40)
        with self.assertRaises(SystemExit) as e:
            zpkg_tool.platform_commits_build('ZStack 5.5.48.157', commits)
        self.assertIn('zstack-ui-next', str(e.exception))

    def test_platform_build_id(self):
        war = os.path.join(self.tmp, 'war')
        os.makedirs(war)
        with open(os.path.join(war, 'VERSION'), 'w') as f:
            f.write('ZStack Cloud 5.5.48\n')
        with open(os.path.join(war, 'git-commit'), 'w') as f:
            f.write('commit f51ec9fa31711ee44a59f88d671543f5a8715b8f\nAuthor: x\n')
        self.assertEqual('5.5.48@f51ec9fa3171', zpkg_tool.platform_build_id(war))

    def test_member_references(self):
        war = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING})
        stage = self.plugin('api.ping("x");', war)
        with zipfile.ZipFile(os.path.join(stage, 'lib', 'tpm-1.0.0.jar')) as z:
            refs = zpkg_tool.member_references(z.read('org/zstack/plugin/tpm/Caller.class'))
        self.assertIn(('Methodref', 'org.zstack.fake.Api', 'ping', '(Ljava/lang/String;)V'), refs)

    def test_missing_method_is_reported(self):
        new = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING})
        old = self.war('b', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITHOUT_PING})
        stage = self.plugin('api.ping("x");', new)
        self.assertEqual([], zpkg_tool.missing_members(stage, os.path.join(new, 'WEB-INF', 'lib')))
        self.assertEqual(['missing-member: org.zstack.fake.Api.ping(Ljava/lang/String;)V'],
                         zpkg_tool.missing_members(stage, os.path.join(old, 'WEB-INF', 'lib')))

    def test_missing_class_is_reported(self):
        new = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING})
        old = self.war('b', {'org/zstack/fake/Base.java': BASE})
        stage = self.plugin('api.hello();', new)
        self.assertEqual(['missing-class: org.zstack.fake.Api'],
                         zpkg_tool.missing_members(stage, os.path.join(old, 'WEB-INF', 'lib')))

    def test_a_class_the_contract_no_longer_has_is_reported_with_what_took_its_place(self):
        fake = {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITH_PING}
        former = 'package org.zstack.header.plugin.contract;\npublic class %s { }\n'
        new = self.war('a', dict(fake, **{'org/zstack/header/plugin/contract/%s.java' % name: former % name
                                          for name in ('LoginResultHook', 'NeverThere')}))
        package = 'org.zstack.header.plugin.contract.'
        stage = self.plugin('new %sLoginResultHook(); new %sNeverThere();' % (package, package), new)
        self.assertEqual(['missing-class: %sLoginResultHook is no longer supported, declare AuditRecordHook' % package,
                          'missing-class: %sNeverThere' % package],
                         zpkg_tool.missing_members(stage, os.path.join(self.war('b', fake), 'WEB-INF', 'lib')))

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
        self.assertEqual([], zpkg_tool.missing_members(stage, os.path.join(new, 'WEB-INF', 'lib')))
        self.assertEqual(['missing-member: org.zstack.plugin.tpm.MyApi.ping(Ljava/lang/String;)V'],
                         zpkg_tool.missing_members(stage, os.path.join(old, 'WEB-INF', 'lib')))

    def test_plugin_using_a_class_only_in_a_module_package_needs_it(self):
        # the extension point a plugin implements is in the module's hook version, not in the platform
        platform = self.war('platform', {'org/zstack/fake/Base.java': BASE})
        compile_jar(self.tmp, {'org/zstack/fake/Old.java': 'package org.zstack.fake;\npublic class Old { }\n'},
                    os.path.join(platform, 'WEB-INF', 'lib', 'compute-5.5.0.jar'))
        hooks = os.path.join(self.tmp, 'hooks-compute-5.5.0.jar')
        compile_jar(self.tmp, {'org/zstack/fake/Api.java': API_WITH_PING}, hooks,
                    os.path.join(platform, 'WEB-INF', 'lib', 'header-5.5.0.jar'))
        with open(hooks, 'rb') as f:
            pkg = module_package(self.tmp, {'mn/WEB-INF/lib/compute-5.5.0.jar': f.read()})
        stage = self.plugin('api.ping("x");', self.war('build', {'org/zstack/fake/Base.java': BASE,
                                                                 'org/zstack/fake/Api.java': API_WITH_PING}))
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': REQUIRES_COMPUTE, 'mn': {'entities': []},
                            'platform': {'builds': [BUILD]}}, f)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        self.assertIn('missing-class: org.zstack.fake.Api',
                      zpkg_tool.check(stage, {BUILD: platform}, HOT_LIST, {BUILD: jdeps})[0])
        self.assertEqual([], zpkg_tool.check(stage, {BUILD: platform}, HOT_LIST, {BUILD: jdeps}, [pkg])[0])

    def test_inherited_member_is_found(self):
        war = self.war('a', {'org/zstack/fake/Base.java': BASE, 'org/zstack/fake/Api.java': API_WITHOUT_PING})
        stage = self.plugin('api.hello(); api.toString();', war)
        self.assertEqual([], zpkg_tool.missing_members(stage, os.path.join(war, 'WEB-INF', 'lib')))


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

    def test_check_uses_contract_15_rbac_allowlist(self):
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        body = ('new RBAC.PermissionBuilder().normalAPIs(String.class);')
        roles = rbac_info('roleBuilder().name("reader").uuid("12345678901234567890123456789012")'
                          '.permissionsByName("read").build();')
        stage = self.stage(body, {'contract': '>=1.5'}, roles)
        problems = zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps})[0]
        self.assertFalse([p for p in problems if p.startswith('contract-non-admin-permission:')])
        denied = self.stage(NORMAL, {'contract': '>=1.5'})
        problems = zpkg_tool.check(denied, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps})[0]
        self.assertIn(NORMAL_LINE, problems)

    def test_contract_15_allows_only_the_class_overload_of_normal_apis(self):
        self.assertEqual([], zpkg_tool.non_admin_permissions(
            self.stage('new RBAC.PermissionBuilder().normalAPIs(String.class);', {'contract': '>=1.5'}),
            {'requires': {'contract': '>=1.5'}}))
        self.assertEqual([NORMAL_LINE], zpkg_tool.non_admin_permissions(
            self.stage('new RBAC.PermissionBuilder().normalAPIs("org.zstack.plugin.tpm.**");',
                       {'contract': '>=1.5'}), {'requires': {'contract': '>=1.5'}}))

    def test_a_permission_of_a_plugin_names_no_target_resources(self):
        desc = {'requires': {'contract': '>=1.5'}}
        stage = self.stage('new RBAC.PermissionBuilder().targetResources(String.class);', desc['requires'])
        self.assertEqual([line('Rbac', RBAC_CLASS + '$PermissionBuilder.targetResources')],
                         zpkg_tool.non_admin_permissions(stage, desc))

    def test_contract_15_allows_only_role_builder_contract_methods(self):
        body = ('new RBACInfo().roleBuilder().name("trial.reader").uuid("12345678901234567890123456789012")'
                '.permissionsByName("trial.read").build();')
        self.assertEqual([], zpkg_tool.non_admin_permissions(
            self.stage('', {'contract': '>=1.5'}, rbac_info(body)), {'requires': {'contract': '>=1.5'}}))
        self.assertEqual([line('Rbac', RBAC_CLASS + '$RoleBuilder.actions')], zpkg_tool.non_admin_permissions(
            self.stage('new RBACInfo().roleBuilder().actions("*");', {'contract': '>=1.5'}, rbac_info('')),
            {'requires': {'contract': '>=1.5'}}))

    def test_contract_14_does_not_admit_contract_15_rbac_members(self):
        body = ('new RBAC.PermissionBuilder().normalAPIs(String.class);')
        self.assertEqual([line('Rbac', RBAC_CLASS + '$PermissionBuilder.normalAPIs')],
                         zpkg_tool.non_admin_permissions(self.stage(body, {'contract': '>=1.4'}),
                                                        {'requires': {'contract': '>=1.4'}}))
        self.assertEqual([line('Rbac', RBAC_PACKAGE + 'RBAC$RoleBuilder')],
                         zpkg_tool.non_admin_permissions(
                             self.stage('new RBACInfo().roleBuilder();', {'contract': '>=1.4'}, rbac_info('')),
                             {'requires': {'contract': '>=1.4'}}))

    def test_contract_mode_refuses_roles_role_contributions_and_readable_resources(self):
        body = ('new RBAC.RoleBuilder().name("r").build(); new RBAC.RoleContributorBuilder().roleName("r").build();'
                ' new RBAC.GlobalReadableResourceBuilder().build();')
        self.assertEqual(['contract-non-admin-permission: org.zstack.plugin.tpm.Rbac uses '
                          'org.zstack.header.identity.rbac.RBAC$%s' % b
                          for b in ('GlobalReadableResourceBuilder', 'RoleBuilder', 'RoleContributorBuilder')],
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
        body = ('Object o = RBAC.Role.class; Object e = RBACEntityFormatter.class;'
                ' boolean b = o instanceof APIPermissionChecker; Object g = (RBAC.GlobalReadableResource) o;')
        sources = {'org/zstack/plugin/tpm/Holder.java':
                   'package org.zstack.plugin.tpm; '
                   'public class Holder { java.util.List<org.zstack.header.identity.rbac.PolicyMatcher> l; }'}
        self.assertEqual(sorted([line('Holder', RBAC_PACKAGE + 'PolicyMatcher')] +
                                [line('Rbac', RBAC_PACKAGE + c) for c in ('RBAC$Role', 'RBACEntityFormatter',
                                                                         'APIPermissionChecker',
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

    def test_contract_2_does_not_implicitly_enable_contract_15_members(self):
        desc = {'requires': {'contract': '>=2.0'}}
        stage = self.stage('new RBAC.PermissionBuilder().normalAPIs(String.class);', {'contract': '>=2.0'})
        self.assertEqual([line('Rbac', RBAC_CLASS + '$PermissionBuilder.normalAPIs')],
                         zpkg_tool.non_admin_permissions(stage, desc))

    def test_an_rbac_info_like_the_existing_plugins_passes(self):
        sources = rbac_info('permissionBuilder().name("tpm").adminOnlyAPIs("org.zstack.plugin.tpm.**").build();')
        self.assertEqual([], zpkg_tool.non_admin_permissions(self.stage('', CONTRACT, sources)))

    def test_check_refuses_them_in_contract_mode_only(self):
        # jdeps output: an empty file, as test_plugin_using_a_class_only_in_a_module_package_needs_it does
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        self.assertIn(NORMAL_LINE, zpkg_tool.check(self.stage(NORMAL, CONTRACT), {BUILD: self.war}, HOT_LIST,
                                                   {BUILD: jdeps})[0])
        self.assertNotIn(NORMAL_LINE, zpkg_tool.check(self.stage(NORMAL, {'sdk': '>=1.0 <2'}), {BUILD: self.war},
                                                      HOT_LIST, {BUILD: jdeps})[0])

    def test_earlier_design_is_unaffected(self):
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        sources = dict(rbac_info('registerAPIPermissionChecker(null, true, null);'))
        sources['org/zstack/plugin/tpm/APIRunMsg.java'] = ('package org.zstack.plugin.tpm; '
                                                           '@org.zstack.header.identity.rbac.SuppressRBACCheck '
                                                           'public class APIRunMsg { }')
        body = 'RBAC.roles.clear(); Object o = RBAC.Role.class;'

        def refused(requires):
            problems = zpkg_tool.check(self.stage(body, requires, sources), {BUILD: self.war}, HOT_LIST,
                                       {BUILD: jdeps})[0]
            return [p for p in problems if p.startswith('contract-non-admin-permission:')]
        self.assertEqual(4, len(refused(CONTRACT)))
        self.assertEqual([], refused({'sdk': '>=1.0 <2'}))


class TestModulePackages(CheckCase):
    def test_module_package_must_be_required_by_the_plugin(self):
        pkg = module_package(self.tmp)
        self.assertEqual([], self.run_check(desc={'requires': REQUIRES_COMPUTE}, module_packages=[pkg]))
        self.assertIn('module-package-not-required: compute-module', self.run_check(module_packages=[pkg]))
        later = {'sdk': '>=1.0 <2', 'plugins': [{'id': 'compute-module', 'version': '>=5.5.48.157.2'}]}
        self.assertIn('module-package-not-required: compute-module',
                      self.run_check(desc={'requires': later}, module_packages=[pkg]))

    def test_module_package_must_be_bound_to_the_checked_build(self):
        pkg = module_package(self.tmp, builds=['5.5.0@000000000001'])
        self.assertIn('module-package-build-mismatch: compute-module',
                      self.run_check(desc={'requires': REQUIRES_COMPUTE}, module_packages=[pkg]))


class TestBuildsMatch(CheckCase):
    def test_builds_must_match_checked_wars(self):
        problems = self.run_check(desc={'platform': {'builds': ['a@000000000001']}})
        self.assertIn('platform-builds-mismatch: declared a@000000000001 checked %s' % BUILD, problems)

    def test_undeclared_builds_mismatch(self):
        problems = self.run_check(desc={'platform': None})
        self.assertIn('platform-builds-mismatch: declared  checked %s' % BUILD, problems)


# requires.contract values and whether they are a contract spec; zstack-ctl's test_feature_plugin has the same table
CONTRACT_SPECS = [('>=1.0', True), ('>=2.13', True), ('1.0', False), ('>1.0', False), ('>=1', False),
                  ('>=1.0 <2', False), ('>= 1.0', False), ('>=1.0.0', False), ('>=1.0\n', False), ('>=١.٠', False), (1.0, False),
                  (1, False), ('', False), (0, False), (False, False), (None, False)]


class TestContractMode(CheckCase):
    def test_contract_spec_verdicts(self):
        for spec, valid in CONTRACT_SPECS:
            problems = self.run_check(desc={'requires': {'sdk': '>=1.0 <2', 'contract': spec}, 'platform': None})
            self.assertEqual(valid, 'contract-spec: %r' % (spec,) not in problems, repr(spec))

    def test_contract_mode_refuses_platform_builds(self):
        problems = self.run_check(desc={'requires': CONTRACT})
        self.assertIn('contract-platform-builds: platform.builds', problems)
        self.assertFalse([p for p in problems if p.startswith('platform-builds-mismatch')])

    def test_contract_mode_refuses_module_requirement(self):
        requires = dict(CONTRACT, plugins=[{'id': 'compute-module', 'version': '>=5.5.48.157.1'}, 'net-probe'])
        self.assertEqual(['contract-module-requirement: compute-module'],
                         self.run_check(desc={'requires': requires, 'platform': None}))

    def test_contract_mode_needs_no_platform_builds(self):
        self.assertEqual(([], 'H', []), self.run_full(desc={'requires': CONTRACT, 'platform': None}))


MESSAGE = 'org.zstack.header.message.Message'
API_MESSAGE = 'org.zstack.header.message.APIMessage'
# a plugin.yaml in contract mode
CONTRACT_DESC = {'requires': {'contract': '>=1.0'}, 'platform': None}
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

    def test_query_condition_requires_contract_1_6(self):
        condition = 'org.zstack.header.query.QueryCondition'
        self.plain(condition)
        for floor in ('1.2', '1.5', '1.6'):
            desc = dict(CONTRACT_DESC, requires={'contract': '>=' + floor})
            expected = [] if floor == '1.6' else ['contract-reference: ' + condition]
            self.assertEqual(expected, self.run_check(refs=[condition], desc=desc))

    def test_external_storage_contract_floor(self):
        builder = 'org.zstack.header.storage.addon.primary.ExternalPrimaryStorageSvcBuilder'
        hook = 'org.zstack.kvm.ExternalPrimaryStorageVolumeTOExtensionPoint'
        monitor = 'org.zstack.storage.ceph.primary.KVMCephVolumeTO$MonInfo'
        self.platform_classes({builder: ((), (), INTERFACE), hook: ((), (), INTERFACE), monitor: ((), (), 0)})
        refs = [builder, hook, monitor]
        desc = dict(CONTRACT_DESC, requires={'contract': '>=1.5'})
        self.assertEqual(['contract-reference: ' + ref for ref in refs], self.run_check(refs=refs, desc=desc))
        desc['requires']['contract'] = '>=1.6'
        self.assertEqual(([], 'H', []), self.run_full(refs=refs, desc=desc))

    def test_vm_health_check_contract_floor(self):
        check = 'org.zstack.header.plugin.contract.VmHealthCheck'
        context = 'org.zstack.header.plugin.contract.VmHealthContext'
        review = 'org.zstack.header.plugin.contract.VmHealthReview'
        self.platform_classes({check: ((), (), INTERFACE), context: ((), (), 0), review: ((), (), INTERFACE)})
        refs = [check, context, review]
        desc = dict(CONTRACT_DESC, requires={'contract': '>=1.7'})
        self.assertEqual(['contract-reference: ' + ref for ref in refs], self.run_check(refs=refs, desc=desc))
        desc['requires']['contract'] = '>=1.8'
        self.assertEqual(([], 'H', []), self.run_full(refs=refs, desc=desc))

    def test_commands_over_ssh_contract_floor(self):
        refs = ['org.zstack.utils.ssh.' + name for name in ('Ssh', 'SshException', 'SshResult')]
        self.plain(*refs)
        desc = dict(CONTRACT_DESC, requires={'contract': '>=1.8'})
        self.assertEqual(['contract-reference: ' + ref for ref in refs], self.run_check(refs=refs, desc=desc))
        desc['requires']['contract'] = '>=1.9'
        self.assertEqual(([], 'H', []), self.run_full(refs=refs, desc=desc))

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

    def test_types_the_contract_no_longer_has_are_refused_with_what_took_their_place(self):
        package = 'org.zstack.header.plugin.contract.'
        desc = dict(CONTRACT_DESC, requires={'contract': '>=1.8'})
        self.assertEqual(['contract-reference: %sNetworkLinkHealthPolicy is no longer supported, declare VmHealthCheck' % package],
                         self.run_check(refs=[package + 'NetworkLinkHealthPolicy'], desc=desc))
        self.assertEqual(['contract-reference: %sNeverThere' % package], self.run_check(refs=[package + 'NeverThere'], desc=desc))
        with open(zpkg_tool.CONTRACT_SERVICES, encoding='utf-8') as f:
            contract = set(line.strip() for line in f)
        for former, now in zpkg_tool.REPLACED_TYPES.items():
            self.assertNotIn(former, contract)
            self.assertIn(package + now.split()[0], contract)

    def test_contract_mode_checks_against_the_generated_list_and_the_services(self):
        self.platform_classes({'org.zstack.header.vm.VmInstanceVO': ((), (), 0x21, ('Ljavax/persistence/Entity;',))})
        self.plain('org.zstack.iam2.attribute.project.Retire')
        self.assertEqual(([], 'H', []), self.run_full(refs=['org.zstack.header.vm.VmInstanceVO',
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

    def test_contract_mode_refuses_startup_registrations(self):
        # ruling 1: no contract plugin takes effect with a restart
        self.assertEqual(['contract-startup-registration: org.zstack.tpm.TpmJob (long job)'],
                         self.run_check(classes={'org.zstack.tpm.TpmJob': ('Lorg/zstack/header/longjob/LongJobFor;',)},
                                        desc=CONTRACT_DESC))

    def test_long_job_requires_own_api_and_matching_uninstall_metadata(self):
        self.platform_has('org.zstack.header.longjob.LongJob')
        job = 'org.zstack.tpm.ExportJob'
        api = 'org.zstack.tpm.APIPlugin_tpm_ExportMsg'
        desc = {'platform': None, 'requires': {'contract': '>=1.5'}, 'mn': {'longJobs': [api]}}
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

        def problems(methods, base=None, desc=CONTRACT_DESC):
            files = {'org.zstack.tpm.TpmInventory': plugin_class('org.zstack.tpm.TpmInventory', inventory, methods,
                                                                    base or 'java.lang.Object')}
            if base:
                files[base] = plugin_class(base, None, [one, many], 'java.lang.Object')
            return [p for p in self.run_check(class_files=files, desc=desc) if 'Inventory' in p]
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
        # the earlier design keeps its checks
        self.assertEqual([], [p for p in problems([], desc={}) if p.startswith('contract-inventory')])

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
        self.assertEqual(([], 'H', []), self.run_full(refs=refs, classes=entity, desc=dict(
            CONTRACT_DESC, mn={'entities': ['org.zstack.tpm.TpmCredentialVO']})))

    def test_contract_mode_still_refuses_resources(self):
        # a plugin's own resource type is not part of contract 1.1
        self.platform_has('org.zstack.header.vo.ResourceVO')
        self.assertEqual(['contract-startup-registration: org.zstack.tpm.TpmVO (resource)'],
                         self.run_check(classes={'org.zstack.tpm.TpmVO': ()},
                                        supers={'org.zstack.tpm.TpmVO': ['org.zstack.header.vo.ResourceVO']},
                                        desc=CONTRACT_DESC))

    def test_contract_resource_must_be_own_declared_direct_entity(self):
        base, child = 'org.zstack.header.vo.ResourceVO', 'org.zstack.tpm.TpmVO'
        self.platform_has(base)
        desc = {'platform': None, 'requires': {'contract': '>=1.5'}, 'mn': {'entities': [child]}}
        requested = {child: (zpkg_tool.ENTITY,)}
        self.assertEqual(([], 'H', []), self.run_full(classes=requested, supers={child: [base]}, desc=desc))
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
                'platform': None, 'requires': {'contract': contract}, 'mn': {'entities': [thing, plain]}})
        text = ('the package opens APIs to projects and stores resources (TpmVO): declare all its APIs in adminOnlyAPIs, or'
                ' require contract >=1.8 and let every one of these resources implement OwnedByAccount')
        self.assertEqual([], refused('>=1.8', {thing: [base, owner]}))
        self.assertEqual([text], refused('>=1.7', {thing: [base, owner]}))
        self.assertEqual([text], refused('>=1.8', {thing: [base]}))
        self.assertEqual([], refused('>=1.7', {thing: [base]}, dict(classes, **{rights: ('adminOnlyAPIs',)})))
        self.assertEqual(['a plugin entity that implements OwnedByAccount must extend ResourceVO, the platform keeps an'
                          ' owner for resources only: ' + plain],
                         refused('>=1.8', {thing: [base, owner], plain: ['java.lang.Object', owner]}))

    def test_earlier_design_still_restarts_for_tag_definitions(self):
        self.assertEqual(([], 'R', ['startup-registration: org.zstack.tpm.TpmTags (system tag)']),
                         self.run_full(classes={'org.zstack.tpm.TpmTags': ('Lorg/zstack/header/tag/TagDefinition;',)}))

    def test_contract_mode_keeps_the_deny_lines(self):
        self.plain('org.zstack.header.vm.VmInstanceSpec')
        self.assertEqual('data structures', zpkg_tool.contract_classes(self.platform)['org.zstack.header.vm.VmInstanceSpec'])
        self.assertEqual(['contract-reference: org.zstack.header.vm.VmInstanceSpec'],
                         self.run_check(refs=['org.zstack.header.vm.VmInstanceSpec'], desc=CONTRACT_DESC))

    def test_earlier_design_keeps_the_hot_list(self):
        # a generated class off hotload-v2.txt still makes an earlier-design plugin R
        self.plain('org.zstack.iam2.attribute.project.Retire', 'org.zstack.kvm.KVMAgentCommands$AttachNicCommand')
        self.assertEqual(([], 'H', []), self.run_full(refs=['org.zstack.iam2.attribute.project.Retire']))
        self.assertEqual(([], 'R', ['startup-reference: org.zstack.kvm.KVMAgentCommands$AttachNicCommand']),
                         self.run_full(refs=['org.zstack.kvm.KVMAgentCommands$AttachNicCommand']))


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
        return zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST)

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
                             self.check_annotated(source % self.OUTSIDE)[0], place)

    def test_a_contract_class_named_in_an_annotation_passes(self):
        for place, source in self.PLACES.items():
            self.assertEqual(([], 'H', []), self.check_annotated(source % self.INSIDE), place)

    def test_an_enum_value_outside_the_contract_is_refused(self):
        self.assertEqual(['contract-reference: org.zstack.sdk.ImageStatus'], self.check_annotated(
            'public class Caller { @org.zstack.header.message.Pick(status = org.zstack.sdk.ImageStatus.Ready)'
            ' String f; }')[0])
        self.assertEqual(([], 'H', []), self.check_annotated(
            'public class Caller { @org.zstack.header.message.Pick(state = org.zstack.header.vm.VmInstanceState.Running)'
            ' String f; }'))

    def test_nested_class_of_a_listed_holder_passes(self):
        self.assertEqual(([], 'H', []), self.check('new org.zstack.kvm.KVMAgentCommands.PingCmd()'))

    def test_a_nested_class_with_a_line_of_its_own_is_open_without_its_outer_class(self):
        spec = 'org.zstack.header.vm.VmInstanceSpec'
        image = 'new %s.ImageSpec()' % spec
        self.assertEqual(([], 'H', []), self.check(image, '>=1.9'))
        self.assertEqual(['contract-reference: ' + spec, 'contract-reference: %s$ImageSpec' % spec],
                         self.check(image, '>=1.8')[0])
        # the outer class made, called, and kept by another class of the plugin
        for use in ('new %s()', '((%s) null).getImageSpec()'):
            self.assertEqual(['contract-reference: ' + spec],
                             self.check('new Object[]{%s, %s}' % (image, use % spec), '>=1.9')[0], use)
        self.assertEqual(['contract-reference: ' + spec], self.check_sources({
            'org/zstack/plugin/tpm/Caller.java': 'package org.zstack.plugin.tpm; class Caller { Object o = %s; }' % image,
            'org/zstack/plugin/tpm/Keeper.java': 'package org.zstack.plugin.tpm; class Keeper { %s spec; }' % spec}, '>=1.9')[0])
        for nested in ('IsoSpec', 'VolumeSpec'):
            self.assertIn('contract-reference: %s$%s' % (spec, nested), self.check('new %s.%s()' % (spec, nested), '>=1.9')[0])

    def test_a_plugin_hears_a_platform_event_with_its_data_and_unsubscribes(self):
        # the data class nested in a *CanonicalEvents class, and EventFacade.off with its parameter type
        self.assertEqual(([], 'H', []), self.check(
            'new Object[]{new org.zstack.header.vm.VmCanonicalEvents.VmStateChangedData(), new Runnable() {'
            ' public void run() { ((org.zstack.core.cloudbus.EventFacade) null).off(null); } }}'))
        # a class nested in a platform class outside the contract is still refused
        self.assertEqual(['contract-reference: org.zstack.compute.vm.VmQuotaUtil',
                          'contract-reference: org.zstack.compute.vm.VmQuotaUtil$VmQuotaStruct'],
                         self.check('new Object[]{new org.zstack.header.vm.VmCanonicalEvents.VmStateChangedData(),'
                                    ' new org.zstack.compute.vm.VmQuotaUtil.VmQuotaStruct()}')[0])

    def test_nested_class_of_an_unlisted_outer_class_is_refused_with_the_outer_class(self):
        self.assertEqual(['contract-reference: org.zstack.compute.vm.VmQuotaUtil',
                          'contract-reference: org.zstack.compute.vm.VmQuotaUtil$VmQuotaStruct'],
                         self.check('new org.zstack.compute.vm.VmQuotaUtil.VmQuotaStruct()')[0])


class TestAgentCheck(CheckCase):
    def agent_stage(self, files, contract=None, **agent):
        stage = os.path.join(self.tmp, 'agent-stage')
        os.makedirs(os.path.join(stage, 'agent', 'kvmagent'), exist_ok=True)
        bound = {'requires': {'contract': contract}} if contract else {'requires': {'sdk': '>=1.0 <2'},
                                                                       'platform': {'builds': [BUILD]}}
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump(dict(bound, id='tpm', version='1.0.0', kvmagent=dict(agent, plugins='agent/kvmagent/')), f)
        for name, content in files.items():
            with open(os.path.join(stage, 'agent', 'kvmagent', name), 'w') as f:
                f.write(content)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        return zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps})[0]

    def test_router_part_requires_declared_executable(self):
        stage = os.path.join(self.tmp, 'router-stage')
        program = os.path.join(stage, 'agent', 'vrouter', 'x86_64', 'plugin')
        os.makedirs(os.path.dirname(program))
        desc = {'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.7'},
                'vrouter': {'binary': 'agent/vrouter/{arch}/plugin'}}
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()

        def check():
            with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
                yaml.safe_dump(desc, f)
            return zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps})[0]

        self.assertTrue(check())
        with open('/bin/true', 'rb') as f:
            image = bytearray(f.read())
        image[18:20] = (62).to_bytes(2, 'little')
        with open(program, 'wb') as f:
            f.write(image)
        os.chmod(program, 0o600)
        self.assertTrue(check())
        os.chmod(program, 0o700)
        self.assertEqual([], check())
        desc['vrouter']['guestOsTypes'] = ['openEuler 22.03']
        self.assertEqual([], check())
        for systems in (None, [], 'VyOS 1.2.0', ['VyOS 1.1.7'], [['unknown']], ['VyOS 1.2.0'] * 2):
            desc['vrouter']['guestOsTypes'] = systems
            self.assertTrue(check())
        del desc['vrouter']['guestOsTypes']
        for invalid in (image[:20], image[:18] + (183).to_bytes(2, 'little') + image[20:]):
            with open(program, 'wb') as f:
                f.write(invalid)
            self.assertTrue(any('architecture' in reason for reason in check()))
        with open(program, 'wb') as f:
            f.write(image)
        desc['requires']['contract'] = '>=1.6'
        self.assertTrue(check(), 'a router part needs contract 1.7')
        desc['requires']['contract'] = '>=1.7'
        desc['vrouter'].update(runOn='master', limits={'memoryMiB': 128, 'cpuPercent': 20, 'pids': 64, 'dataMiB': 256},
                               permissions=['kernel-log', 'network'], fillIns=['haproxy', 'firewall', 'dnsmasq'])
        self.assertEqual([], check())
        for key, value in (('runOn', 'backup'), ('limits', {'memoryMiB': 129}), ('limits', {'disk': 1}),
                           ('permissions', ['root']), ('fillIns', ['keepalived']), ('sudo', True)):
            saved = desc['vrouter'].get(key)
            desc['vrouter'][key] = value
            self.assertTrue(check(), '%s: %s was accepted' % (key, value))
            if saved is None:
                del desc['vrouter'][key]
            else:
                desc['vrouter'][key] = saved
        desc['vrouter']['loadBalancerInstances'] = True
        self.assertEqual(['vrouter.loadBalancerInstances requires contract >=1.9'], check())
        desc['requires']['contract'] = '>=1.9'
        self.assertEqual([], check())
        desc['vrouter']['loadBalancerInstances'] = 'some'
        self.assertTrue(check(), 'neither true nor false')
        del desc['vrouter']['loadBalancerInstances']
        del desc['vrouter']['binary']
        self.assertTrue(check(), 'a program the descriptor does not declare')
        os.remove(program)
        self.assertEqual([], check(), 'a fill-in-only router part')
        desc['vrouter'] = {'binary': 'agent/vrouter/{arch}/plugin'}
        self.assertTrue(check(), 'a declared program that is missing')
        with open(program, 'wb') as f:
            f.write(image)
        os.chmod(program, 0o700)
        del desc['vrouter']
        self.assertTrue(check())

    def test_a_router_cut_must_fit_one_router_command(self):
        stage = os.path.join(self.tmp, 'router-big')
        program = os.path.join(stage, 'agent', 'vrouter', 'x86_64', 'plugin')
        os.makedirs(os.path.dirname(program))
        with open('/bin/true', 'rb') as f:
            image = bytearray(f.read())
        image[18:20] = (62).to_bytes(2, 'little')
        with open(program, 'wb') as f:
            f.write(bytes(image) + os.urandom(zpkg_tool.ROUTER_CUT_LIMIT))
        os.chmod(program, 0o700)
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.7'},
                            'vrouter': {'binary': 'agent/vrouter/{arch}/plugin'}}, f)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        problems = zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps})[0]
        self.assertTrue(any('x86_64' in p and 'MB' in p for p in problems), problems)

    def test_a_router_package_keeps_its_manifest_within_what_zvr_reads(self):
        stage = os.path.join(self.tmp, 'router-many')
        os.makedirs(os.path.join(stage, 'ui'))
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'contract': '>=1.7'},
                            'vrouter': {'fillIns': ['dnsmasq']}}, f)
        jdeps = os.path.join(self.tmp, 'jdeps.txt')
        open(jdeps, 'w').close()
        def problems():
            return zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps})[0]
        self.assertFalse(any('manifest' in p for p in problems()))
        # a line is 64 hex, two spaces, the path and a newline: about 80 bytes
        for i in range(14000):
            open(os.path.join(stage, 'ui', 'f%05d.txt' % i), 'w').close()
        self.assertTrue(any('manifest' in p for p in problems()))

    def test_the_router_services_are_in_the_contract_from_1_7(self):
        for name in ('org.zstack.header.plugin.contract.RouterPluginCommands',
                     'org.zstack.header.plugin.contract.RouterFillIns'):
            self.assertTrue(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 7))))
            self.assertFalse(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 6))))

    def test_the_checks_a_plugin_puts_on_its_own_settings_are_in_the_contract_from_1_7(self):
        for name in ('org.zstack.core.config.GlobalConfigValidatorExtensionPoint',
                     'org.zstack.core.config.GlobalConfigException',
                     'org.zstack.resourceconfig.ResourceConfig',
                     'org.zstack.resourceconfig.ResourceConfigValidatorExtensionPoint',
                     'org.zstack.resourceconfig.ResourceConfigUpdateExtensionPoint',
                     'org.zstack.resourceconfig.ResourceConfigDeleteExtensionPoint'):
            self.assertTrue(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 7))), name)
            self.assertFalse(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 6))), name)


    def test_the_types_of_1_8_need_1_8(self):
        for name in ('org.zstack.header.plugin.contract.HostCandidateFilter',
                     'org.zstack.header.plugin.contract.HostCandidatePreference',
                     'org.zstack.header.plugin.contract.OperationCheck',
                     'org.zstack.header.plugin.contract.DeclaredDefault',
                     'org.zstack.header.plugin.contract.VmHealthCheck',
                     'org.zstack.header.plugin.contract.PluginDeploymentQuery',
                     'org.zstack.core.thread.CoalesceQueue',
                     'org.zstack.core.thread.ReturnValueCoalesceQueue',
                     'org.zstack.tag.SystemTagCreator',
                     'org.zstack.core.db.QueryMore',
                     'org.zstack.header.host.HostNUMANode',
                     'org.zstack.header.vm.VmInstanceDeletionPolicyManager$VmInstanceDeletionPolicy'):
            self.assertTrue(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 8))), name)
            self.assertFalse(zpkg_tool.allowed(name, *zpkg_tool.load_allowlist(zpkg_tool.CONTRACT_SERVICES, (1, 7))), name)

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
            return zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps})[0]

        code = "from zstacklib.utils import plugin\nself.config['register_sync_uri']('/plugin/tpm/ping', handler)\n"
        self.assertEqual([], check(code))
        self.assertTrue(any('agent-path:' in p for p in check(code.replace('/plugin/tpm/ping', '/console/ping'))))
        self.assertTrue(any('disallowed-agent-import' in p for p in check('from kvmagent import sdk')))
        self.assertTrue(any('consoleproxy requires' in p for p in check(code, dict(desc, requires={'contract': '>=1.4'}))))

    def test_disallowed_agent_import(self):
        self.assertEqual(['disallowed-agent-import: kvmagent.plugins.vm_plugin in agent/kvmagent/tpm.py'],
                         self.agent_stage({'tpm.py': 'from kvmagent.plugins import vm_plugin\n'}))

    def test_agent_part_over_10_mb_is_refused(self):
        # every host gets the agent part in one command
        problems = self.agent_stage({'blob.py': '# ' + os.urandom(12 * 1024 * 1024).hex() + '\n'})
        self.assertEqual(1, len(problems))
        self.assertTrue(problems[0].startswith('agent-too-large: '), problems)

    def test_a_plugin_changes_listed_fields_of_commands_alone(self):
        def check(fields, contract='>=1.9'):
            return self.agent_stage({'tpm.py': 'from kvmagent import sdk\n'}, contract, commandFields=fields)
        self.assertEqual([], check({uri: list(fields) for uri, fields in zpkg_tool.COMMAND_FIELDS.items()}))
        self.assertEqual(['kvmagent.commandFields: vni of the host command /network/l2vxlan/createbridge is not a field '
                          'a plugin may change',
                          'kvmagent.commandFields: dstport of the host command /vm/start is not a field a plugin may '
                          'change'], check({'/vm/start': ['dstport'],
                                            '/network/l2vxlan/createbridge': ['dstport', 'vni']}))
        listed = {'/network/l2vxlan/createbridge': ['dstport']}
        for wrong in ((listed, '>=1.8'), (None,), ({},), (['dstport'],), ({'/network/l2vxlan/createbridge': 'dstport'},),
                      ({'/network/l2vxlan/createbridge': []},), ({'/network/l2vxlan/createbridge': [1]},)):
            self.assertEqual(['kvmagent.commandFields requires contract >=1.9 and names, for the path of each command, '
                              'the fields the plugin changes'], check(*wrong), wrong)

    def test_allowed_agent_imports(self):
        self.assertEqual([], self.agent_stage({
            'tpm.py': 'import os\nfrom zstacklib.utils import http, jsonobject\nfrom kvmagent import kvmagent, sdk\n'
                      'from . import helpers as h\n',
            'helpers.py': 'import json\n'}))

    def test_metric_families_are_allowed(self):
        # a collector registered with sdk.register_metric_collector returns prometheus metric families
        self.assertEqual([], self.agent_stage({
            'tpm.py': 'from prometheus_client.core import GaugeMetricFamily\n'}))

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


# entries globalConfig.field: the setting named, the contract, texts beside title and description, and the refusal (None:
# accepted); zstack-ctl's test_feature_plugin has the same table
SETTING_XML = '<globalConfig>%s</globalConfig>' % ''.join(
    '<config><category>tpm</category><name>%s</name><type>java.lang.%s</type>%s</config>' % setting for setting in (
        ('featureEnabled', 'Boolean', '<defaultValue>false</defaultValue>'), ('keepDays', 'Integer', '<defaultValue>7</defaultValue>'),
        ('maxRows', 'Long', '<defaultValue>1000</defaultValue>'), ('server', 'String', '<defaultValue></defaultValue>'),
        ('pin', 'String', '<secret>true</secret>'), ('ratio', 'Double', '<defaultValue>0.5</defaultValue>')))
SETTING_SHAPE = 'globalConfig.field takes <category>.<name> of a setting, not %s'
SETTING_UNKNOWN = 'globalConfig.field %s is no setting of type Boolean, Integer, Long or String that this package declares'
SETTING_CONTRACT = 'globalConfig.field %s needs requires.contract >=1.8: before it a page shows only the true/false settings of a plugin'
SETTING_SECRET = 'globalConfig.field %s is a secret setting of the platform, which a plugin cannot show'
SETTING_LABEL = 'invalid native UI label'
SETTING_CASES = [
    ('vm.uniqueVmName', '>=1.5', {}, None),
    ('kvm.reservedMemory', '>=1.7', {}, None),
    ('mevoco.threadPool.size_2', '>=1.8', {'unit': 'threads', 'empty': 'none'}, None),
    ('tpm.featureEnabled', '>=1.5', {}, None),
    ('tpm.keepDays', '>=1.8', {'unit': 'days'}, None),
    ('tpm.maxRows', '>=1.8', {}, None),
    ('tpm.server', '>=1.8', {'empty': 'not forwarded', 'value.udp': 'UDP', 'value.a.b:1': 'A'}, None),
    ('tpm.pin', '>=1.8', {}, None),
    ('tpm.keepDays', '>=1.7', {}, SETTING_CONTRACT % 'tpm.keepDays'),
    ('tpm.maxRows', '>=1.5', {}, SETTING_CONTRACT % 'tpm.maxRows'),
    ('tpm.server', '>=1.7', {}, SETTING_CONTRACT % 'tpm.server'),
    ('tpm.pin', '>=1.7', {}, SETTING_CONTRACT % 'tpm.pin'),
    ('tpm.absent', '>=1.8', {}, SETTING_UNKNOWN % 'tpm.absent'),
    ('tpm.ratio', '>=1.8', {}, SETTING_UNKNOWN % 'tpm.ratio'),
    ('virtualRouter.vrouter.password', '>=1.8', {}, SETTING_SECRET % 'virtualRouter.vrouter.password'),
    ('zwatch.receiver.signatureSecret', '>=1.7', {}, SETTING_SECRET % 'zwatch.receiver.signatureSecret'),
    ('zwatch.receiver.TOKEN', '>=1.8', {}, SETTING_SECRET % 'zwatch.receiver.TOKEN'),
    ('console.vnc.token.timeout', '>=1.8', {}, None),
    ('./Other', '>=1.8', {}, SETTING_SHAPE % './Other'),
    ('uniqueVmName', '>=1.8', {}, SETTING_SHAPE % 'uniqueVmName'),
    ('vm.', '>=1.8', {}, SETTING_SHAPE % 'vm.'),
    ('vm.name\n', '>=1.8', {}, SETTING_SHAPE % 'vm.name\n'),
    ([], '>=1.8', {}, 'invalid native UI declaration'),
    ('vm.uniqueVmName', '>=1.7', {'unit': 'days'}, SETTING_LABEL),
    ('vm.uniqueVmName', '>=1.8', {'value': 'x'}, SETTING_LABEL),
    ('vm.uniqueVmName', '>=1.8', {'value.': 'x'}, SETTING_LABEL),
    ('vm.uniqueVmName', '>=1.8', {'units': 'x'}, SETTING_LABEL),
    ('vm.uniqueVmName', '>=1.8', {'unit': ' '}, SETTING_LABEL),
]


class TestUiCheck(CheckCase):
    def ui_stage(self, ui=None, files=None, module_packages=(), requires=None, api_classes=None, driver_api_classes=None):
        stage = os.path.join(self.tmp, 'ui-stage')
        shutil.rmtree(stage, ignore_errors=True)
        os.makedirs(stage)
        with open(os.path.join(self.tmp, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': requires or {'sdk': '>=1.0 <2'},
                            'ui': ui if ui is not None else dict(UI_PART),
                            'platform': None if (requires or {}).get('contract') else {'builds': [BUILD]}}, f)
        content = {
            'ui/remote/mf-manifest.json': '{}',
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
        return zpkg_tool.check(stage, {BUILD: self.war}, HOT_LIST, {BUILD: jdeps}, module_packages)[0]

    def test_project_landing_declaration_is_data_only(self):
        def check(value, version='>=1.5', extra=None):
            files = dict.fromkeys(['ui/remote/mf-manifest.json', 'ui/routes.json', 'ui/menus.json',
                                   'ui/slots.json', 'ui/locale/en-US.json', 'ui/locale/zh-CN.json'])
            files['ui/defaults.json'] = json.dumps(value) if value is not None else None
            files.update(extra or {})
            return self.ui_stage(ui={'defaults': 'ui/defaults.json'}, files=files, requires={'contract': version})

        policy = {'iam2.uniqueContext': ['project']}
        self.assertEqual(['ui-defaults: ui default sso.landingProject is no longer supported, declare iam2.uniqueContext'],
                         check({'sso.landingProject': 'soleProject'}))
        for targets in (['project'], ['zone'], ['project', 'zone'], ['zone', 'project']):
            self.assertEqual([], check({'iam2.uniqueContext': targets}, '>=1.6'))
            self.assertEqual(['ui-defaults: iam2.uniqueContext requires contract >=1.6'],
                             check({'iam2.uniqueContext': targets}))
        for targets in ([], 'project', ['project', 'project'], ['account'], ['zone', 'other']):
            self.assertIn('ui-defaults: unsupported declaration', check({'iam2.uniqueContext': targets}))
        for version in ('>=1.4', '>=2.0'):
            self.assertIn('ui-defaults: requires contract >=1.5', check(policy, version))
        for bad in ({}, [], dict(policy, projectUuid='a')):
            self.assertIn('ui-defaults: unsupported declaration', check(bad))
        self.assertIn('ui-defaults: expected only ui/defaults.json', check(None))
        self.assertIn('ui-defaults: expected only ui/defaults.json', check(policy, extra={'ui/remote/app.js': ''}))

    def test_only_published_native_actions_and_widgets(self):
        ui = {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}
        slot = {'slot': 'action.hide', 'resource': 'L3Network', 'module': 'set.share.mode', 'title': 'tpm.flag'}
        labels = '{"tpm.flag":"Flag"}'

        def check(entries, contract='>=1.5', **extra):
            files = {'ui/slots.json': json.dumps(entries), 'ui/locale/en-US.json': labels,
                     'ui/locale/zh-CN.json': labels, **extra}
            files.update(dict.fromkeys(['ui/routes.json', 'ui/remote/mf-manifest.json']))
            files.setdefault('ui/menus.json', None)
            return self.ui_stage(ui=ui, files=files, requires={'contract': contract})

        self.assertEqual([], check([slot, dict(slot, module='cancel.share'),
                                    dict(slot, module='share'), dict(slot, module='revoke')]))
        self.assertTrue(check([slot], '>=1.4'))
        self.assertTrue(check([slot], **{'ui/remote/app.js': 'unused'}))
        for entries in ([slot, slot], [dict(slot, resource='Host')], [dict(slot, module='delete')],
                        [dict(slot, module='./Other')], [dict(slot, module='name\n')],
                        [dict(slot, title='tpm.absent')], [dict(slot, handler='run')]):
            self.assertTrue(check(entries), entries)
        # from contract 1.8 a list or detail page has a name, and the names file knows its buttons
        public = dict(slot, resource='PublicNetwork')
        self.assertEqual([], check([public, dict(public, module='delete'), dict(slot, resource='FlatNetwork'),
                                    dict(slot, resource='PublicNetwork.Owner', module='share')], '>=1.8'))
        self.assertEqual(['ui-slot: action.hide PublicNetwork share: there is no such key at this place', 'ui-slot: action.hide L3Network'],
                         check([public, dict(public, module='share'), slot], '>=1.8'))
        self.assertEqual(['invalid native UI declaration'], check([public, public], '>=1.8'))
        self.assertEqual(['unpublished action.hide binding'], check([public], '>=1.7'))

    def test_a_package_hides_what_the_page_names_for_all_or_for_users_only(self):
        ui = {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}
        labels = '{"tpm.flag":"Flag"}'

        def check(entries, contract='>=1.9'):
            files = {'ui/slots.json': json.dumps(entries), 'ui/locale/en-US.json': labels, 'ui/locale/zh-CN.json': labels}
            files.update(dict.fromkeys(['ui/routes.json', 'ui/remote/mf-manifest.json', 'ui/menus.json']))
            return self.ui_stage(ui=ui, files=files, requires={'contract': contract})

        def hide(kind, resource, module, **more):
            return dict({'slot': kind, 'resource': resource, 'module': module, 'title': 'tpm.flag'}, **more)
        address = hide('field.hide', 'VmInstance', 'consoleAddress')
        entries = [address, hide('field.hide', 'Cluster', 'cpuArchitecture'), hide('column.hide', 'Cluster', 'architecture'),
                   hide('column.hide', 'VmInstance', 'memorySize'), hide('setting.hide', 'Cluster', 'mevoco.overProvisioning.memory'),
                   hide('setting.hide', 'GlobalConfig', 'host.cpu.overProvisioning.ratio')]
        self.assertEqual([], check(entries))
        self.assertEqual([], check([dict(e, **{'for': 'users'}) for e in entries]))
        for entry in entries:
            for contract in ('>=1.5', '>=1.8'):
                self.assertEqual(['ui slot %s %s in this form requires contract >=1.9' % (entry['slot'], entry['resource'])],
                                 check([entry], contract))
            self.assertEqual(['ui-slot: %s %s absent: there is no such key at this place' % (entry['slot'], entry['resource'])],
                             check([dict(entry, module='absent')]))
        self.assertEqual(['ui-slot: field.hide GlobalConfig'], check([dict(address, resource='GlobalConfig')]))
        for bad in ([address, address], [address, dict(address, **{'for': 'users'})], [dict(address, **{'for': 'admins'})],
                    [dict(address, **{'for': ['users']})], [dict(address, **{'for': None})], [dict(address, requiredApis=[])],
                    [dict(address, title='other.flag')], [hide('action.hide', 'Cluster', 'delete', **{'for': 'users'})]):
            self.assertEqual(['invalid native UI declaration'], check(bad), bad)
        self.assertEqual(['invalid native UI label'], check([dict(address, title='tpm.absent')]))

    def test_a_card_that_counts_names_lists_and_conditions_only(self):
        ui = {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}
        labels = '{"tpm.nets":"Networks","tpm.on":"Enabled"}'
        count = {'lists': ['FlatNetwork', 'VpcNetwork'],
                 'groups': [{'title': 'tpm.on', 'conditions': [{'key': 'state', 'op': '=', 'value': 'Enabled'}]}]}
        card = {'slot': 'dashboard.card', 'resource': 'Tenant', 'module': 'count', 'title': 'tpm.nets', 'count': count}

        def check(entries, contract='>=1.8'):
            files = dict({'ui/slots.json': json.dumps(entries), 'ui/locale/en-US.json': labels, 'ui/locale/zh-CN.json': labels},
                         **dict.fromkeys(['ui/routes.json', 'ui/remote/mf-manifest.json', 'ui/menus.json']))
            return self.ui_stage(ui=ui, files=files, requires={'contract': contract})

        self.assertEqual([], check([card]))
        self.assertEqual([], check([card, dict(card, resource='Dashboard')]))
        self.assertEqual([], check([dict(card, count=dict(count, lists=['RouteTable']))]))
        # the rows of this list are not one inventory
        self.assertEqual(['ui-slot: list Host does not support "count"'], check([dict(card, count=dict(count, lists=['Vip', 'Host']))]))
        self.assertEqual(['ui slot dashboard.card Tenant in this form requires contract >=1.8'], check([card], '>=1.7'))
        for entries in ([card, card], [dict(card, module='vmState')], [dict(card, count={})], [dict(card, resource='Host')],
                        [dict(card, title='tpm.absent')], [dict(card, accountUuid='other')]):
            self.assertTrue(check(entries), entries)

    def test_a_card_on_the_administrators_screen_or_the_inspection_page_needs_1_9(self):
        screen = {'slot': 'dashboard.card', 'resource': 'Monitor', 'module': './Card', 'title': 'tpm.tab'}
        page = dict(screen, resource='Inspection')
        count = dict(screen, module='count', count={'lists': ['Vip']})
        shared = json.dumps({'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'singleton': True}]})

        def check(entries, contract='>=1.9'):
            return self.ui_stage(files={'ui/slots.json': json.dumps(entries), 'ui/remote/mf-manifest.json': shared},
                                 requires={'contract': contract})

        self.assertEqual([], check([screen, page, count]))
        for entry in (screen, page, count):
            self.assertEqual(['ui slot dashboard.card %s requires contract >=1.9' % entry['resource']], check([entry], '>=1.8'))
        self.assertEqual(['dashboard.card Inspection: the platform counts on Dashboard, Tenant and Monitor only'],
                         check([dict(count, resource='Inspection')]))

    def test_remote_package_may_declare_native_kinds(self):
        toolbar = {'slot': 'list.toolbar', 'resource': 'VmInstance', 'module': './Filter', 'title': 'tpm.tab'}
        cpu = {'slot': 'list.filter', 'resource': 'VmInstance', 'module': 'cpuNum', 'title': 'tpm.cpu'}
        column = {'slot': 'list.column', 'resource': 'VmInstance', 'module': 'metrics', 'title': 'tpm.metrics', 'export': True}
        card = {'slot': 'dashboard.card', 'resource': 'Tenant', 'module': 'count', 'title': 'tpm.vms', 'count': {'lists': ['VmInstance']}}
        native = [cpu, dict(cpu, module='lastHost'),
                  {'slot': 'console.action', 'resource': 'VmInstance', 'module': 'send.file', 'title': 'tpm.sendFile'},
                  {'slot': 'globalConfig.field', 'resource': 'VmInstance', 'module': 'vm.uniqueVmName', 'title': 'tpm.flag'},
                  {'slot': 'action.hide', 'resource': 'L3Network', 'module': 'set.share.mode', 'title': 'tpm.hide'}]
        texts = dict.fromkeys(['tpm.menu', 'tpm.tab'] + [e['title'] for e in native + [column, card]] + ['tpm.flag.description'], 'x')
        manifest = json.dumps({'shared': [
            {'name': name, 'singleton': True, 'requiredVersion': '^19.3.1' if name in ('react', 'react-dom') else None}
            for name in ('react', 'react-dom', 'react-intl', '@zstack/design-biz-cloud/feature-plugin-v1')]})

        def check(entries, version='>=1.6', labels=texts):
            labels = json.dumps(labels)
            return self.ui_stage(files={'ui/slots.json': json.dumps(entries), 'ui/remote/mf-manifest.json': manifest,
                                        'ui/locale/zh-CN.json': labels, 'ui/locale/en-US.json': labels},
                                 requires={'contract': version})

        self.assertEqual([], check([toolbar] + native))
        # the networks have a name for each of their lists from 1.8 on
        self.assertEqual(['ui-slot: action.hide L3Network'], check([toolbar, column, card] + native, '>=1.8'))
        native_18 = [e for e in native if e['slot'] != 'action.hide']
        self.assertEqual([], check([toolbar, column, card] + native_18, '>=1.8'))
        for entry in native:
            self.assertTrue(check([toolbar, entry], '>=1.5'), entry)
        for entry in (column, card):
            self.assertTrue(check([toolbar, entry], '>=1.7'), entry)
        for title in ('tpm.cpu', 'tpm.vms', 'tpm.metrics', 'tpm.flag.description'):
            self.assertTrue(check([toolbar, column, card] + native_18, '>=1.8',
                                  dict((k, v) for k, v in texts.items() if k != title)), title)
        for entries in ([toolbar, cpu, cpu], [toolbar, dict(cpu, module='./Cpu')], [toolbar, dict(cpu, title='other.cpu')],
                        [toolbar, dict(native[-1], module='share.other')],
                        [toolbar, dict(native[-2], module='vm.root.password')], [toolbar, dict(native[-3], module='./Send')]):
            self.assertTrue(check(entries), entries)


    def test_list_declarations_name_a_native_field_only(self):
        ui = {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}
        slot = {'slot': 'list.filter', 'resource': 'VmInstance', 'module': 'description', 'title': 'tpm.flag'}
        labels = '{"tpm.flag":"Flag"}'

        def check(entries, contract='>=1.5', **extra):
            files = {'ui/slots.json': json.dumps(entries), 'ui/locale/en-US.json': labels,
                     'ui/locale/zh-CN.json': labels, **extra}
            files.update(dict.fromkeys(['ui/routes.json', 'ui/remote/mf-manifest.json']))
            files.setdefault('ui/menus.json', None)
            return self.ui_stage(ui=ui, files=files, requires={'contract': contract})

        self.assertEqual([], check([slot]))
        self.assertTrue(check([slot], '>=1.4'))
        self.assertTrue(check([slot], **{'ui/remote/app.js': 'unused'}))
        for entries in ([slot, slot], [dict(slot, resource='Host')], [dict(slot, module='vm.name')],
                        [dict(slot, module='./Other')], [dict(slot, module='name\n')],
                        [dict(slot, title='tpm.absent')], [dict(slot, query='a')]):
            self.assertTrue(check(entries), entries)

    def test_a_search_field_may_belong_to_a_related_object(self):
        exports = os.path.join(self.tmp, 'ui-exports.txt')
        fields = {'LoadBalancer', 'LoadBalancer/name'}
        zpkg_tool.write_ui_exports(exports, '1.8', {'@zstack/utils': {'a'}, 'list.filter': fields})
        zpkg_tool.write_ui_exports(exports, '1.9', {'@zstack/utils': {'a'}, 'list.filter': fields | {'LoadBalancer/vip.ip'}})

        def check(field, contract='>=1.9'):
            slot = {'slot': 'list.filter', 'resource': 'LoadBalancer', 'module': field, 'title': 'tpm.flag', 'requiredApis': []}
            files = {'ui/slots.json': json.dumps([slot]), 'ui/locale/en-US.json': '{"tpm.flag":"Address"}',
                     'ui/locale/zh-CN.json': '{"tpm.flag":"Address"}'}
            files.update(dict.fromkeys(['ui/routes.json', 'ui/remote/mf-manifest.json', 'ui/menus.json']))
            with mock.patch.object(zpkg_tool, 'UI_EXPORTS', exports):
                return self.ui_stage(ui={'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}, files=files, requires={'contract': contract})

        self.assertEqual([], check('name', '>=1.8'))
        self.assertEqual([], check('vip.ip'))
        self.assertEqual(['list.filter vip.ip requires contract >=1.9'], check('vip.ip', '>=1.8'))
        self.assertEqual(['ui-slot: list.filter LoadBalancer host.name: there is no such key at this place'], check('host.name'))
        for field in ('vip.l3Network.name', 'vip.', '.ip', 'vip..ip', 'vip.ip\n', 'Vip.ip'):
            self.assertEqual(['invalid list.filter field'], check(field), field)
        for tag in ('__systemTag__', '__userTag__'):
            self.assertEqual(['list.filter %s: a tag is no field of a search, a part in list.toolbar can set it as a condition '
                              'with setFilterCondition' % tag], check(tag))

    def test_settings_on_the_global_settings_page(self):
        ui = {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}
        slot = {'slot': 'globalConfig.field', 'resource': 'VmInstance', 'module': 'vm.uniqueVmName', 'title': 'tpm.flag'}
        texts = {'tpm.flag': 'Flag', 'tpm.flag.description': 'Toggle flag'}

        def check(entries, contract='>=1.8', labels=texts, chinese=None, more=None):
            files = {'ui/slots.json': entries, 'ui/locale/en-US.json': labels, 'ui/locale/zh-CN.json': chinese or labels}
            files = {name: json.dumps(value) for name, value in dict(files, **(more or {})).items()}
            files.update(dict.fromkeys(['ui/routes.json', 'ui/remote/mf-manifest.json', 'ui/menus.json']))
            files['classes/globalConfig/tpm.xml'] = SETTING_XML
            return self.ui_stage(ui=ui, files=files, requires={'contract': contract})

        # the same cases as zstack-ctl's test_feature_plugin: the packer and zstack-ctl refuse the same settings for the same reason
        for module, contract, more, reason in SETTING_CASES:
            labels = dict(texts, **{'tpm.flag.' + key: text for key, text in more.items()})
            self.assertEqual([reason] if reason else [], check([dict(slot, module=module)], contract, labels), (module, contract, more))
        self.assertTrue(check([slot], '>=1.4'))
        self.assertEqual(['ui-slot: globalConfig.field NoSuchPage'], check([dict(slot, resource='NoSuchPage')]))
        self.assertEqual([], check([dict(slot, resource='SecurityGroup')]))
        self.assertEqual(['ui-slot: globalConfig.field SecurityGroup requires contract >=1.8'],
                         check([dict(slot, resource='SecurityGroup')], '>=1.7'))
        for entries in ([slot, slot], [dict(slot, title='tpm.other')],
                        [dict(slot, requiredApis=['a.b'])], [dict(slot, title='other.flag')], [dict(slot, unit='days')]):
            self.assertTrue(check(entries), entries)
        self.assertTrue(check([slot], labels={'tpm.flag': 'Flag'}))
        self.assertTrue(check([slot], more={'ui/remote/app.js': 'unused'}))
        unit = dict(texts, **{'tpm.flag.unit': 'days'})
        self.assertEqual([], check([slot], labels=unit, chinese=unit))
        self.assertTrue(check([slot], labels=unit, chinese=texts))

    def test_console_action_may_open_a_window_of_the_plugin(self):
        window = {'slot': 'console.action', 'resource': 'VmInstance', 'module': './Window', 'title': 'tpm.tab', 'requiredApis': []}
        manifest = json.dumps({'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'singleton': True}]})

        def check(entries, contract='>=1.8'):
            return self.ui_stage(files={'ui/slots.json': json.dumps(entries), 'ui/remote/mf-manifest.json': manifest},
                                 requires={'contract': contract})

        self.assertEqual([], check([window, dict(window, module='./Other')]))
        self.assertIn('ui slot console.action VmInstance in this form requires contract >=1.8', check([window], '>=1.7'))
        for entries in ([window, window], [dict(window, module='../Window')], [dict(window, title='tpm.absent')],
                        [dict(window, resource='Host')]):
            self.assertTrue(check(entries), entries)

    def test_replaced_forms_are_named_with_the_form_that_took_their_place(self):
        def slot(kind, resource, module='./Part'):
            return {'slot': kind, 'resource': resource, 'module': module, 'title': 'tpm.tab'}

        for entry, form in ((slot('list.exportColumn', 'VmInstance', 'metrics'), 'list.column with "export": true'),
                            (slot('form.requiredField', 'CreateVmInstance'), 'form.field with "required": true'),
                            (slot('monitor.widget', 'Tenant', 'vmState'), 'dashboard.card on Tenant with the module count')):
            for contract in ('>=1.6', '>=1.8'):
                self.assertIn('ui slot %s is no longer supported, declare %s' % (entry['slot'], form),
                              self.ui_stage(files={'ui/slots.json': json.dumps([entry])}, requires={'contract': contract}))
        texts = '{"tpm.menu": "x", "tpm.tab": "y", "tpm.term.iam2.login": "a"}'
        self.assertIn('ui texts tpm.term.* is no longer supported, declare ui/terms.json',
                      self.ui_stage(files={'ui/locale/zh-CN.json': texts, 'ui/locale/en-US.json': texts}))

    def test_terms_replace_texts_of_the_platform(self):
        words = {'zh-CN': 'x', 'en-US': 'y'}
        terms = {'texts': {'project.login': words}, 'events': [
            {'namespace': 'ZStack/Host', 'name': 'Down', 'title': words, 'cause': words, 'solution': words}]}

        def check(value, contract='>=1.8', ui=None, **files):
            none = dict.fromkeys(['ui/remote/mf-manifest.json', 'ui/routes.json', 'ui/menus.json', 'ui/slots.json',
                                  'ui/locale/zh-CN.json', 'ui/locale/en-US.json'])
            return self.ui_stage(ui=ui or {'terms': 'ui/terms.json'}, requires={'contract': contract},
                                 files=dict(none, **{'ui/terms.json': json.dumps(value) if value is not None else None}, **files))

        self.assertEqual([], check(terms))
        self.assertEqual(['ui/terms.json requires contract >=1.8'], check(terms, '>=1.7'))
        self.assertEqual([], check(terms, ui={'terms': 'ui/terms.json', 'i18n': 'ui/locale/'},
                                   **{'ui/locale/zh-CN.json': '{"tpm.a": "x"}', 'ui/locale/en-US.json': '{"tpm.a": "x"}'}))
        self.assertEqual(['ui-missing: ui/terms.json'], check(None))
        self.assertTrue(check(terms, **{'ui/remote/app.js': 'x'}))
        self.assertEqual(['ui/terms.json: invalid texts a.b en-US'], check({'texts': {'a.b': {'zh-CN': 'x'}}}))
        self.assertEqual(['ui/terms.json: invalid texts project.login zh-CN, not a plain label of up to 48 characters'],
                         check({'texts': {'project.login': dict(words, **{'zh-CN': '登录！'})}}))

    def test_a_script_that_cannot_run_again_is_named_not_refused(self):
        def run(**scripts):
            shutil.rmtree(os.path.join(self.tmp, 'ui-stage'), ignore_errors=True)
            self.ui_stage(files=dict(('db/%s.sql' % n, sql) for n, sql in scripts.items()))
            with mock.patch.object(sys, 'argv', ['zpkg_tool.py', 'check', '--plugin-dir', os.path.join(self.tmp, 'ui-stage'),
                                                 '--platform-war', self.tmp]), \
                    mock.patch.object(zpkg_tool, 'platform_build_id', return_value=BUILD), \
                    mock.patch.object(zpkg_tool, 'check', return_value=([], 'H', [])), \
                    mock.patch('sys.stdout', new_callable=io.StringIO) as out, self.assertRaises(SystemExit) as end:
                zpkg_tool.main()
            return end.exception.code, out.getvalue().split('\n')[1:-1]
        table = 'CREATE TABLE IF NOT EXISTS `zstack`.`NetTaskVO` (`uuid` varchar(32) NOT NULL);'
        self.assertEqual((0, []), run(V1__a=table, V2__b="CALL ADD_COLUMN('NetTaskVO', 'extra', 'varchar(8)', 1, NULL);"))
        alter = 'ALTER TABLE `zstack`.`NetTaskVO` ADD COLUMN `extra` varchar(8)'
        self.assertEqual((0, ['db/V2__b.sql: may fail when it runs again after a stop half way (a script that was delivered '
                              'must stay as it is): %s' % alter]), run(V1__a=table, V2__b=alter + ';'))

    def test_words_are_for_texts_every_named_release_has(self):
        def release(name, **texts):
            path = os.path.join(self.tmp, name)
            with tarfile.open(path, 'w:gz') as tar:
                for language, own in texts.items():
                    # the folder of the modules holds a link to it
                    info = tarfile.TarInfo('./node_modules/.pnpm/@zstack+i18n@file+..+packages+i18n/node_modules/'
                                           + zpkg_tool.UI_TEXTS % language.replace('_', '-'))
                    data = json.dumps(own).encode('utf-8')
                    info.size = len(data)
                    tar.addfile(info, io.BytesIO(data))
            return path

        def run(texts, *releases):
            self.ui_stage(ui={'terms': 'ui/terms.json'}, requires={'contract': '>=1.8'},
                          files={'ui/terms.json': json.dumps(texts)})
            argv = ['zpkg_tool.py', 'check', '--plugin-dir', os.path.join(self.tmp, 'ui-stage'), '--platform-war', self.tmp]
            with mock.patch.object(sys, 'argv', argv + (['--ui'] + list(releases) if releases else [])), \
                    mock.patch.object(zpkg_tool, 'platform_build_id', return_value=BUILD), \
                    mock.patch.object(zpkg_tool, 'check', return_value=([], 'H', [])), \
                    mock.patch('sys.stdout', new_callable=io.StringIO) as out, self.assertRaises(SystemExit) as end:
                zpkg_tool.main()
            return end.exception.code, out.getvalue().split('\n')[1:-1]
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
            zpkg_tool.release_texts(release('c.tgz', zh_CN={}))

    def test_console_action_only_selects_the_native_dialog(self):
        ui = {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}
        slot = {'slot': 'console.action', 'resource': 'VmInstance', 'module': 'send.file', 'title': 'tpm.sendFile'}
        labels = '{"tpm.sendFile":"Send file"}'

        def check(entries, contract='>=1.5', **extra):
            files = {'ui/slots.json': json.dumps(entries), 'ui/locale/en-US.json': labels,
                     'ui/locale/zh-CN.json': labels, **extra}
            files.update(dict.fromkeys(['ui/routes.json', 'ui/remote/mf-manifest.json']))
            files.setdefault('ui/menus.json', None)
            return self.ui_stage(ui=ui, files=files, requires={'contract': contract})

        second = dict(slot, module='execute.command', title='tpm.command')
        translated = json.dumps({'tpm.transfer': 'Transfer', 'tpm.command': 'Command'})
        entries = [dict(slot, title='tpm.transfer'), second]
        both = {'ui/locale/en-US.json': translated, 'ui/locale/zh-CN.json': translated}
        # A button label must not double as a declaration in another UI namespace.
        reserved = 'tpm.list.defaultOrder.VmInstance.title'
        texts = json.dumps({reserved: 'Transfer'})
        self.assertTrue(check([dict(slot, title=reserved)],
                              **{'ui/locale/en-US.json': texts, 'ui/locale/zh-CN.json': texts}))
        self.assertEqual([], check(entries, **both))
        self.assertTrue(check(entries))
        self.assertTrue(check([entries[0], dict(second, module=slot['module'])], **both))
        self.assertEqual([], check([slot]))
        self.assertTrue(check([slot], '>=1.4'))
        for entries in ([], [slot, slot], [dict(slot, module='./Other')], [dict(slot, requiredApis=['a.b'])],
                        [dict(slot, module='https://evil.invalid')], [dict(slot, module=[])],
                        [dict(slot, module='send.file', params={})], [dict(slot, title=None)],
                        [dict(slot, title='other.label')], [dict(slot, resource='Host')]):
            self.assertTrue(check(entries), entries)
        for path, data in [('ui/remote/app.js', 'alert(1)'), ('ui/locale/en-US.json', '{}'),
                           ('ui/locale/zh-CN.json', '{"tpm.sendFile":"  "}'), ('ui/menus.json', '[]')]:
            self.assertTrue(check([slot], **{path: data}), path)

    def test_contract_translations_without_a_remote(self):
        ui = {'i18n': 'ui/locale/'}
        files = dict.fromkeys(['ui/remote/mf-manifest.json', 'ui/routes.json', 'ui/menus.json', 'ui/slots.json'])
        missing = 'ui-missing: ui/remote/mf-manifest.json'
        requires = {'contract': '>=1.4'}
        self.assertEqual([], self.ui_stage(ui=ui, files=files, requires=requires))
        self.assertIn(missing, self.ui_stage(ui=ui, files=files, requires={'contract': '>=1.3'}))
        for extra in ('ui/routes.json', 'ui/remote/app.js', 'ui/slots.json'):
            self.assertIn(missing, self.ui_stage(ui=ui, files={**files, extra: '[]'}, requires=requires))

    def test_page_toolkit_contract(self):
        def check(shared, version='>=1.6'):
            manifest = json.dumps({'shared': shared})
            return self.ui_stage(files={'ui/remote/mf-manifest.json': manifest}, requires={'contract': version})

        toolkit = {'name': '@zstack/design-biz-cloud/feature-plugin-v1', 'singleton': True}
        react = {'name': 'react', 'singleton': True, 'requiredVersion': '^19.3.1'}
        legacy = {'name': '@zstack/design-biz-cloud', 'singleton': True}
        self.assertEqual([], check([legacy], '>=1.5'))
        self.assertEqual([], check([react, toolkit]))
        for version in (None, False, '', '*', '>=1.6.0 <2.0.0'):
            self.assertEqual([], check([dict(toolkit, requiredVersion=version)]))
        for invalid in (True, 0, {}, ' ', '>=1.6.0 bogus'):
            self.assertIn('ui-shared: invalid version range for ' + toolkit['name'],
                          check([dict(toolkit, requiredVersion=invalid)]))
        self.assertIn('ui-shared: toolkit requires contract >=1.6', check([toolkit], '>=1.5'))
        self.assertIn('ui-shared: unsupported module @zstack/design-biz-cloud', check([legacy]))
        self.assertIn('ui-shared: unsupported module @zstack/private', check([dict(legacy, name='@zstack/private')]))
        self.assertIn('ui-shared: unsupported module @zstack/table', check([toolkit, dict(react, name='@zstack/table')]))
        # the queries of the platform's pages are no interface, whatever contract the package asks for
        for version in ('>=1.4', '>=1.5', '>=1.6', '>=1.8'):
            for inner, functions in (
                    ('@apollo/client', 'gql, useFeaturePluginListQuery or useFeaturePluginListRead'),
                    ('@apollo/client/react', 'gql, useFeaturePluginListQuery or useFeaturePluginListRead'),
                    ('@zstack/gql-cloud', 'useFeaturePluginListRead or useFeaturePluginAccount'),
                    ('@zstack/gql-cloud/virtual-shared', 'useFeaturePluginListRead or useFeaturePluginAccount')):
                self.assertIn('ui-shared: the remote binds %s of the platform, use %s of %s' % (inner, functions, toolkit['name']),
                              check([react, dict(legacy, name=inner)], version), (version, inner))
        self.assertEqual([], check([dict(legacy, name='@zstack/gql-cloud-other')], '>=1.5'))
        for invalid in (None, 'react', [{}], [dict(toolkit, singleton=False)], [toolkit, toolkit]):
            self.assertIn('ui-shared: invalid shared modules', check(invalid))

    def test_remote_runs_on_the_shell_react(self):
        # Chunks of real remotes: network-ip-export 1.0.0 (built in a React 18 tree) bundles React 18's JSX runtime.
        # A React 19 remote names the old internals only as the compiler runtime's fallback and still knows
        # react.element (react-is).
        react18 = ('{Qm(e,r,o){var t=o("Wg"),_=Symbol.for("react.element"),n=Symbol.for("react.fragment"),'
                   'p=Object.prototype.hasOwnProperty,f=t.__SECRET_INTERNALS_DO_NOT_USE_OR_YOU_WILL_BE_FIRED.ReactCurrentOwner')
        react19 = ('{ma(e,r){var o=Symbol.for("react.transitional.element");S=null!=(i=y.__CLIENT_INTERNALS_DO_NOT_USE'
                   '_OR_WARN_USERS_THEY_CANNOT_UPGRADE)?i:y.__SECRET_INTERNALS_DO_NOT_USE_OR_YOU_WILL_BE_FIRED,'
                   'l=Symbol.for("react.element")')
        chunk = 'ui/remote/static/js/4d.js'
        refused = 'ui-shared: remote built for React 18 (%s)' % chunk

        def shared(files, requires):
            return [p for p in self.ui_stage(files=files, requires=requires) if p.startswith('ui-shared')]
        for requires in (None, {'contract': '>=1.5'}):
            self.assertEqual([refused], shared({chunk: react18}, requires))
            self.assertEqual([], shared({chunk: react19}, requires))

        toolkit = {'name': '@zstack/design-biz-cloud/feature-plugin-v1', 'singleton': True}
        react = {'name': 'react', 'singleton': True, 'requiredVersion': '^19.3.1'}
        runtime = dict(react, name='react/jsx-runtime')

        def check(modules, extra=None):
            files = {'ui/remote/mf-manifest.json': json.dumps({'shared': modules})}
            files.update(extra or {})
            return shared(files, {'contract': '>=1.6'})
        self.assertEqual([], check([react, runtime, dict(react, name='react-dom'), toolkit]))
        self.assertEqual([], check([dict(react, requiredVersion='>=19.0.0 <20.0.0')]))
        for module in (react, runtime):
            for required in ('^18.3.1', '^19.4.0', None, False, '', '*', '18 || 19', '^0.19.3'):
                self.assertEqual(['ui-shared: %s must request a version range containing React 19.3.1' % module['name']],
                                 check([dict(module, requiredVersion=required)]))
        self.assertEqual([refused], check([react, toolkit], {chunk: react18}))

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
        table = missing % ('FeaturePluginTable', '@zstack/design-biz-cloud', '1.5', chunk)
        auth = missing % ('useAuth', '@zstack/design-biz-cloud', '1.5', chunk)
        size = missing % ('getFileSize', '@zstack/utils', '1.5', chunk)
        self.assertEqual([table, auth, size], self.export_problems(page, '>=1.5'))
        # an older contract has no list of its own and is held to the oldest one
        self.assertEqual([table, auth, size], self.export_problems(page, '>=1.2'))
        known = page.replace('useAuth', 'useFeaturePluginQuery').replace('getFileSize', 'AESCipher')
        self.assertEqual([table], self.export_problems(known, '>=1.5'))
        self.assertEqual([], self.export_problems(known, '>=1.6'))
        # a contract newer than every list is held to the newest one
        toolkit = '{Pg(t,e,i){var n=i("cLM");n.FeaturePluginTable,n.NotYetThere}}'
        for contract, held_to in (('>=1.6', '1.6'), ('>=1.7', '1.7'), ('>=1.8', '1.8'), ('>=1.9', '1.9'), ('>=1.10', '1.9')):
            self.assertEqual([missing % ('NotYetThere', '@zstack/design-biz-cloud/feature-plugin-v1', held_to, chunk)],
                             self.export_problems(toolkit, contract))
        help_link = '{Pg(t,e,i){var n=i("cLM");n.HelperDoc}}'
        self.assertEqual([missing % ('HelperDoc', '@zstack/design-biz-cloud/feature-plugin-v1', '1.6', chunk)],
                         self.export_problems(help_link, '>=1.6'))
        self.assertEqual([], self.export_problems(help_link, '>=1.7'))
        self.assertEqual([table], self.export_problems('{Pg(t,e,i){(0,i("aD").FeaturePluginTable)()}}', '>=1.5'))

    def test_reused_short_names_are_not_shared_exports(self):
        # A minifier gives inner functions and other modules the short name of an import they do not use.
        for code in ('let f=(n,r)=>n.Address4+r', 'let f=n=>n.Address4', 'function f({a:n}){return n.Address4}',
                     'for(let n of t)n.Address4', 'try{t()}catch(n){n.Address4}', 'if(t){let a=1,n=t;n.Address4}',
                     'let f=()=>{var q=[1,2],n;return n.Address4}', 't.n.Address4', 'let f="n.Address4",g=/["`]n.Address4/',
                     'let f=`n.Address4 ${`"n.Address4`}`', 'let f={m(n=1){return n.Address4}}'):
            chunk = '{Pg(t,e,i){var n=i("aD");%s},Qx(t,e,i){var n=t;n.Address4}}' % code
            self.assertEqual([], self.export_problems(chunk, '>=1.5'), code)
        for code in ('let f=(r=n.Address4)=>r', 'let f=`${n.Address4}`', 'let f=r=>n.Address4,g=n=>n.b',
                     'if(t){let n=1}n.Address4', 'let f=t/2;n.Address4', 'let {a:r=n.Address4}=t'):
            chunk = '{Pg(t,e,i){var n=i("aD");%s}}' % code
            self.assertEqual(1, len(self.export_problems(chunk, '>=1.5')), code)

    def test_remote_whose_shared_uses_cannot_be_read_is_refused(self):
        manifest = json.dumps({'shared': [{'name': '@zstack/design-biz-cloud', 'singleton': True}]})
        problems = self.ui_stage(files={'ui/remote/mf-manifest.json': manifest, 'ui/remote/static/js/index.js': 'let a=1'},
                                 requires={'contract': '>=1.5'})
        self.assertIn('ui-export: cannot read how the remote uses @zstack/design-biz-cloud', problems)
        self.assertEqual(['ui-export: cannot read ui/remote/static/js/async/r.js: unbalanced }'],
                         self.export_problems('i("aD")}', '>=1.5'))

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
        self.assertEqual({'@zstack/design-biz-cloud': {'Table', 'Text'}, 'list.toolbar': {'Host'}, 'detail.tab': {'Host'},
                          'action.hide': {'Host', 'Host/delete'}, 'export': {'Host'}, 'count': {'Host'}},
                         zpkg_tool.shell_exports([first, second]))
        out = os.path.join(self.tmp, 'exports.txt')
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
                return self.ui_stage(files={'ui/slots.json': json.dumps([entry]), 'ui/remote/mf-manifest.json': json.dumps(
                    {'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'singleton': True}]})}, requires={'contract': contract})
        for slot, resource in (('list.toolbar', 'Cluster'), ('list.column', 'Cluster'), ('detail.tab', 'VpcFirewall'),
                               ('detail.field', 'VpcFirewall')):
            self.assertEqual([], check(slot, resource), slot)
            self.assertEqual(['ui-slot: %s %s requires contract >=1.8' % (slot, resource)], check(slot, resource, '>=1.7'))
        self.assertEqual(['ui-slot: detail.tab Zone requires contract >=1.9'], check('detail.tab', 'Zone'))
        # a contract without a list of its own is held to the newest one before it
        self.assertEqual([], check('detail.tab', 'Zone', '>=1.10'))
        self.assertEqual(['ui-slot: list.toolbar NoSuchList'], check('list.toolbar', 'NoSuchList'))
        # what earlier contracts had counts only for them; the kinds without such a name are always the same
        self.assertEqual([], check('list.toolbar', 'Vip', '>=1.7'))
        self.assertEqual(['ui-slot: list.toolbar Vip'], check('list.toolbar', 'Vip'))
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
                found = self.ui_stage(requires={'contract': contract}, files={
                    'classes/globalConfig/tpm.xml': setting, 'ui/remote/mf-manifest.json': json.dumps(
                        {'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'singleton': True}]})})
            return [problem for problem in found if problem.startswith('ui-slot')]
        for resource, value in (('Host', 'name.asc'), ('Host', 'name.desc'), ('VmInstance', 'cpuNum.desc')):
            self.assertEqual([], check(resource, value))
        self.assertEqual([], check('VmInstance', 'memorySize.asc', '>=1.7'))
        self.assertEqual(['ui-slot: list Host does not support "list.defaultOrder" requires contract >=1.8'],
                         check('Host', 'name.asc', '>=1.7'))
        self.assertEqual(['ui-slot: list Cluster.Host does not support "list.defaultOrder"'], check('Cluster.Host', 'name.asc'))
        for value, key in (('state.asc', 'state'), ('name.up', "'name.up'"), ('name', "'name'"), ('', "''")):
            self.assertEqual(['ui-slot: list.defaultOrder Host %s: there is no such key at this place' % key], check('Host', value))
        self.assertEqual([], check('Cluster.Host', 'name.asc', category='other'))

    def test_valid_ui_part(self):
        self.assertEqual([], self.ui_stage())

    def test_privileges_rejected(self):
        self.assertIn('ui-field: privileges', self.ui_stage(ui=dict(UI_PART, privileges='ui/privileges.json'),
                                                          files={'ui/privileges.json': '[]'}))

    def test_nonstandard_path_rejected(self):
        self.assertIn('ui-field: routes', self.ui_stage(ui=dict(UI_PART, routes='ui/r.json'), files={'ui/r.json': '[]'}))

    def test_list_action_targets_one_local_page_with_matching_permissions(self):
        slot = dict(slot='list.action', resource='VmInstance', module='./X', title='tpm.tab')
        page = dict(path='/plugin/tpm/x', module='./X')
        def check(entries, routes, version='>=1.5'):
            files = {'ui/slots.json': json.dumps(entries), 'ui/routes.json': json.dumps(routes)}
            return self.ui_stage(files=files, requires={'contract': version})
        self.assertEqual([], check([slot], [page]))
        self.assertTrue(check([slot], [page], '>=1.4'))
        for entries in ([slot, slot], [dict(slot, resource='Host')], [dict(slot, module='./Other')]):
            self.assertTrue(check(entries, [page]))
        for path in ('/plugin/other/x', '/plugin/tpm/../x', '/plugin/tpm/:id', '/plugin/tpm/x?y', '/plugin/tpm/x#y'):
            self.assertTrue(check([slot], [dict(page, path=path)]))
        for routes in ([], [page, dict(page, module='./Other')], [page, dict(page, path='/plugin/tpm/y')],
                       [dict(page, requiredApis=['org.zstack.plugin.tpm.APIReadMsg'])]):
            self.assertTrue(any('list.action' in msg for msg in check([slot], routes)))

    def test_forms_and_toolbars_accept_only_distinct_components_at_declared_locations(self):
        item = {'slot': 'list.toolbar', 'resource': 'Host', 'module': './Setup', 'title': 'tpm.tab'}
        def check(entries, version='>=1.5'):
            files = {'ui/slots.json': json.dumps(entries)}
            if version >= '>=1.6':
                files['ui/remote/mf-manifest.json'] = json.dumps({'shared': [
                    {'name': name, 'singleton': True, 'requiredVersion': '^19.3.1' if name in ('react', 'react-dom') else None}
                    for name in ('react', 'react-dom', 'react-intl', '@zstack/design-biz-cloud/feature-plugin-v1')
                ]})
            return self.ui_stage(files=files, requires={'contract': version})
        tools = [dict(item, resource=r) for r in ('LocalBackupStorage', 'Snapshot', 'Host', 'Vip', 'PublicNetwork', 'BackupJob', 'VmInstance')]
        required = [dict(item, slot='form.field', resource=r, required=True)
                    for r in ('ResizeRootVolume', 'ResizeDataVolume', 'CreateVmInstance', 'CreateL2Network')]
        backup = [dict(item, slot='detail.field', resource='BackupJob')]
        self.assertEqual([], check(backup, '>=1.6'))
        self.assertTrue(check(backup))
        self.assertEqual([], check(required, '>=1.8'))
        self.assertEqual([], check([dict(required[0], required=False), dict(required[0], module='./Other')], '>=1.8'))
        self.assertIn('ui slot form.field ResizeRootVolume in this form requires contract >=1.8', check(required, '>=1.7'))
        # the creation forms contract 1.8 opened, with and without "required"
        opened = [dict(item, slot='form.field', resource=r, module='./Field') for r in zpkg_tool.UI_CREATE_FORMS_18]
        self.assertEqual(14, len(opened))
        self.assertEqual([], check(opened, '>=1.8'))
        self.assertEqual([], check([dict(field, required=True) for field in opened], '>=1.8'))
        self.assertEqual(['ui slot form.field %s in this form requires contract >=1.8' % r
                          for r in zpkg_tool.UI_CREATE_FORMS_18], check(opened, '>=1.7'))
        field = required[0]
        for invalid in ([field, field], [dict(field, resource='CreateOtherNetwork')], [dict(field, required='true')],
                        [dict(field, module='../Setup')], [dict(field, title='tpm.missing')],
                        [dict(field, slot='list.toolbar', resource='Host', required='x', module='x')]):
            self.assertTrue(check(invalid, '>=1.8'))
        self.assertEqual([], check([dict(field, requiredApis=[])], '>=1.8'))
        variant = dict(item, slot='form.variant', resource='CreatePrimaryStorage')
        self.assertEqual([], check([variant], '>=1.6'))
        self.assertTrue(check([variant]))
        self.assertTrue(check([dict(variant, resource='CreateVmInstance')], '>=1.6'))
        self.assertTrue(check([variant, variant], '>=1.6'))
        self.assertEqual([], check(tools + [dict(item, module='./Extra')]))
        self.assertTrue(check(tools, '>=1.4'))
        for bad in ([tools[0], tools[0]], [dict(tools[0], resource='CreateVmInstance')],
                    [dict(tools[0], module='../Export')], [dict(tools[1], title='tpm.missing')],
                    [dict(tools[1], title=None)]):
            self.assertTrue(check(bad))

    def test_replacement_needs_a_unique_platform_block_and_local_component(self):
        item = {'slot': 'replace.block', 'resource': 'L2Create.nicPicker', 'module': './NicPicker', 'title': 'tpm.tab'}
        def check(entries, version='>=1.5'):
            return self.ui_stage(files={'ui/slots.json': json.dumps(entries)}, requires={'contract': version})
        self.assertEqual([], check([item, dict(item, resource='PerformanceAnalysis.exportFilters')]))
        order = dict(item, resource='Directory.siblingOrder', module='./Order')
        self.assertEqual([], check([order]))
        self.assertTrue(check([order, order]))
        self.assertTrue(check([dict(order, resource='Directory.move')]))
        for malformed in (None, {}, [None], [{'slot': 'replace.block'}], [dict(item, resource=[])]):
            self.assertTrue(check(malformed))
        for invalid in ([item, item], [dict(item, resource='Login')], [dict(item, module='../Other')]):
            self.assertTrue(any('invalid or duplicate replace.block' in p for p in check(invalid)))
        self.assertTrue(check([item], '>=1.4'))

    def test_dashboard_card_slot_is_a_supported_platform_slot(self):
        self.assertEqual([], self.ui_stage(files={
            'ui/slots.json': '[{"slot":"dashboard.card","resource":"Dashboard",'
                             '"module":"./DashboardCard","title":"tpm.card"}]'}))
        self.assertIn('ui-slot: dashboard.card Host', self.ui_stage(files={
            'ui/slots.json': '[{"slot":"dashboard.card","resource":"Host",'
                             '"module":"./DashboardCard","title":"tpm.card"}]'}))

    def test_declared_resource_config_category_and_name_are_bound(self):
        files = {'ui/slots.json': '[{"slot":"detail.field","resource":"VmInstance",'
                                  '"module":"./BootDelay","title":"tpm.delay",'
                                  '"resourceConfigs":[{"category":"vm",'
                                  '"name":"bootMenuSplashTimeout"}]}]'}
        self.assertEqual([], self.ui_stage(files=files, requires={'contract': '>=1.5'}))
        for contract in ('>=1.4', '>=2.0'):
            self.assertIn('ui-resource-configs: detail.field VmInstance requires contract >=1.5',
                          self.ui_stage(files=files, requires={'contract': contract}))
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
            self.assertTrue(any(p.startswith('ui-resource-configs: detail.field VmInstance')
                                for p in self.ui_stage(files=bad_files, requires={'contract': '>=1.5'})),
                            declaration)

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
        self.assertEqual([], self.ui_stage(files=files, requires={'contract': '>=1.5'}, api_classes=classes))
        for path in files:
            entry = json.loads(files[path])[0]
            audience = dict(entry, iam2Identities=['OrganizationOperator'])

            def scoped(value):
                scoped_files = dict(files, **{path: json.dumps([value])})
                return self.ui_stage(files=scoped_files, requires={'contract': '>=1.5'}, api_classes=classes)

            self.assertEqual([], scoped(audience))
            for invalid in (None, [], 'OrganizationOperator', ['*'], ['Admin'], ['Other'], [[]],
                            ['ProjectNormalUser', 'ProjectNormalUser']):
                self.assertTrue(any(p.startswith('ui-iam2-identities:') for p in
                                    scoped(dict(entry, iam2Identities=invalid))), invalid)
            for invalid in ({k: v for k, v in audience.items() if k != 'requiredApis'},
                            dict(audience, resourceConfigs=[dict(category='vm', name='bootMenuSplashTimeout')])):
                self.assertTrue(any(p.startswith('ui-iam2-identities:') for p in scoped(invalid)))
        bad = dict(files, **{'ui/routes.json': '[{"path":"/plugin/tpm/x","module":"./Read",'
                             '"requiredApis":["%s"]}]' % not_api})
        self.assertIn('ui-required-apis: %s is not a plugin APIMessage class' % not_api,
                      self.ui_stage(files=bad, requires={'contract': '>=1.5'}, api_classes=classes))
        driver_api = 'org.zstack.plugin.tpm.APIDriverOnlyMsg'
        driver_file = {'ui/routes.json': '[{"path":"/plugin/tpm/x","module":"./Read",'
                                        '"requiredApis":["%s"]}]' % driver_api}
        self.assertIn('ui-required-apis: %s is not a plugin APIMessage class' % driver_api,
                      self.ui_stage(files=driver_file, requires={'contract': '>=1.5'},
                                    driver_api_classes={driver_api: (API_MESSAGE,)}))

    def test_required_apis_contract_shape_and_duplicates_are_checked(self):
        cases = [
            ('[]', 'ui-required-apis: /plugin/tpm/x must be a non-empty list of fully qualified API class names'),
            ('["org.example.ApiMsg", "org.example.ApiMsg"]',
             'ui-required-apis: /plugin/tpm/x contains duplicate API names'),
            ('["not-qualified"]', 'ui-required-apis: /plugin/tpm/x must be a non-empty list of fully qualified API class names'),
        ]
        for value, expected in cases:
            files = {'ui/routes.json': '[{"path":"/plugin/tpm/x","module":"./X",'
                                       '"requiredApis":%s}]' % value}
            self.assertIn(expected, self.ui_stage(files=files, requires={'contract': '>=1.5'}))
        files = {'ui/routes.json': '[{"path":"/plugin/tpm/x","module":"./X",'
                                   '"requiredApis":["org.zstack.plugin.tpm.APIReadMsg"]}]'}
        self.assertIn('ui-required-apis: /plugin/tpm/x requires contract >=1.5',
                      self.ui_stage(files=files, requires={'contract': '>=1.4'}))
        self.assertIn('ui-required-apis: /plugin/tpm/x requires contract >=1.5',
                      self.ui_stage(files=files, requires={'contract': '>=2.0'}))

    def test_slot_that_calls_no_interface_declares_an_empty_list(self):
        note = {'slot': 'form.field', 'resource': 'CreateVmInstance', 'module': './Note', 'title': 'tpm.tab',
                'requiredApis': []}
        toolkit = {'name': '@zstack/design-biz-cloud/feature-plugin-v1', 'singleton': True}

        def check(slots, contract='>=1.7', routes=()):
            return self.ui_stage(files={
                'ui/remote/mf-manifest.json': json.dumps({'shared': [toolkit]}),
                'ui/remote/static/js/index.js': self.CONSUMES,
                'ui/routes.json': json.dumps(list(routes)), 'ui/menus.json': '[]',
                'ui/slots.json': json.dumps(slots)}, requires={'contract': contract})

        self.assertEqual([], check([note]))
        for kind, resource in (('detail.tab', 'Host'), ('list.column', 'SecurityGroupRule'), ('detail.field', 'Cluster'),
                               ('dashboard.card', 'Dashboard')):
            self.assertEqual([], check([dict(note, slot=kind, resource=resource)]), kind)
        self.assertEqual([], check([dict(note, iam2Identities=['ProjectNormalUser'])]))
        refused = 'ui-required-apis: %s must be a non-empty list of fully qualified API class names'
        self.assertEqual([refused % 'form.field CreateVmInstance'], check([note], '>=1.6'))
        page = {'path': '/plugin/tpm/x', 'module': './Page', 'requiredApis': []}
        self.assertIn(refused % '/plugin/tpm/x', check([note], routes=[page]))
        for kind, resource in (('list.toolbar', 'Host'), ('replace.block', zpkg_tool.REPLACE_BLOCKS[0]),
                               ('console.action', 'VmInstance')):
            self.assertIn(refused % ('%s %s' % (kind, resource)), check([dict(note, slot=kind, resource=resource)]))
        configs = dict(note, resourceConfigs=[dict(category='vm', name='bootMenuSplashTimeout')])
        for contract in ('>=1.7', '>=1.8'):
            self.assertIn(refused % 'form.field CreateVmInstance', check([configs], contract))
        # from 1.8 the parts of a list may too, but not the button to a page of the plugin, which opens through a role
        toolbar, action = (dict(note, slot='list.' + kind, resource='VmInstance') for kind in ('toolbar', 'action'))
        self.assertEqual([], check([toolbar, action], '>=1.8'))
        page = {'path': '/plugin/tpm/x', 'module': './Note'}
        self.assertEqual(['invalid or duplicate list.action: VmInstance'], check([toolbar, action], '>=1.8', [page]))
        del action['requiredApis']
        self.assertEqual([], check([toolbar, action], '>=1.8', [page]))
        self.assertEqual(['invalid or duplicate list.action: VmInstance'], check([action]))
        # nor a column whose texts come from the plugin's server part
        for column in (dict(note, slot='list.column', resource='VmInstance', module='rate'),
                       dict(note, slot='list.column', resource='VmInstance', column='rate', export=True)):
            self.assertEqual([refused % 'list.column VmInstance'], check([column], '>=1.8'))
        # from 1.8 it may call operations of the platform
        self.platform_operations()
        attach = dict(note, slot='detail.field', resource='Cluster', platformActions=[self.ATTACH])
        self.assertIn(refused % 'detail.field Cluster', check([attach]))
        self.assertEqual([], check([attach], '>=1.8'))

    def test_remote_with_a_slot_that_calls_no_interface_takes_display_components_only(self):
        note = {'slot': 'form.field', 'resource': 'CreateVmInstance', 'module': './Note', 'title': 'tpm.tab'}
        chunk = 'ui/remote/static/js/async/r.js'

        def check(names, slot, contract='>=1.7'):
            toolkit = '{Pg(t,e,i){var n=i("cLM");%s}}' % ','.join('n.' + name for name in names)
            problems = self.ui_stage(files={
                'ui/remote/static/js/index.js': self.CONSUMES, chunk: toolkit, 'ui/routes.json': '[]',
                'ui/menus.json': '[]', 'ui/slots.json': json.dumps([slot])}, requires={'contract': contract})
            return [p for p in problems if p.startswith('ui-required-apis')]

        silent = dict(note, requiredApis=[])
        self.assertEqual([], check(['Alert', 'HelperDoc', '__esModule'], silent))
        refused = 'ui-required-apis: a slot declares that it calls no interface, but the remote takes %s (%s)'
        for name in ('useFeaturePluginQuery', 'useFeaturePluginListRead', 'gql', 'Input', 'NotYetThere'):
            self.assertEqual([refused % (name, chunk)], check(['Alert', name], silent))
            self.assertEqual([], check(['Alert', name], note))
        # from 1.8 it takes input and reads the platform as its user; the interface of the plugin stays closed
        self.assertEqual([], check(['Input', 'gql', 'useFeaturePluginListQuery', 'useFeaturePluginAccount'], silent, '>=1.8'))
        operations = dict(silent, platformActions=[self.ATTACH])
        for name in ('useFeaturePluginQuery', 'useFeaturePluginRead', 'FeaturePluginResourceFilter'):
            for slot in (silent, operations):
                self.assertEqual([refused % (name, chunk)], check(['Input', name], slot, '>=1.8'))
        for name in ('useFeaturePluginAction', 'useFeaturePluginImageUpload'):
            self.assertEqual([refused % (name, chunk)], check(['Input', name], silent, '>=1.8'))
            self.assertEqual([], check(['Input', name], operations, '>=1.8'))
        # a search field has no code of its own
        field = dict(silent, slot='list.filter', resource='VmInstance', module='description')
        self.assertEqual([], check(['FeaturePluginResourceFilter'], field, '>=1.8'))

    def test_menu_cannot_declare_required_apis_separately(self):
        files = {'ui/menus.json': '[{"key":"tpm.x","parent":"network.service",'
                                  '"title":"tpm.menu","route":"/plugin/tpm/x","order":1,'
                                  '"requiredApis":["org.zstack.plugin.tpm.APIReadMsg"]}]'}
        self.assertIn('ui-menu-required-apis: tpm.x', self.ui_stage(files=files,
                      requires={'contract': '>=1.5'}))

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

    def test_every_entry_may_name_operations_of_the_platform_from_contract_1_8(self):
        self.platform_operations()
        names = [self.ATTACH, 'org.zstack.header.image.APIAddImageMsg']
        slot = {'slot': 'detail.tab', 'resource': 'Host', 'module': './Tab', 'title': 'tpm.tab', 'platformActions': names}
        route = {'path': '/plugin/tpm/x', 'module': './X', 'platformActions': names}
        manifest = json.dumps({'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'singleton': True}]})
        own = 'org.zstack.plugin.tpm.APIReadMsg'

        def check(entry, contract='>=1.8', kind='slots'):
            return [p for p in self.ui_stage(files={'ui/%s.json' % kind: json.dumps([entry]), 'ui/remote/mf-manifest.json': manifest},
                                             requires={'contract': contract}, api_classes={own: (zpkg_tool.API_MESSAGE,)})
                    if not p.startswith('missing-')]

        self.assertEqual([], check(slot))
        self.assertEqual([], check(route, kind='routes'))
        self.assertEqual([], check(dict(slot, requiredApis=[own], iam2Identities=['ProjectNormalUser'])))
        for contract in ('>=1.5', '>=1.7'):
            self.assertIn('ui-platform-actions: detail.tab Host requires contract >=1.8', check(slot, contract))
            self.assertIn('ui-platform-actions: /plugin/tpm/x requires contract >=1.8', check(route, contract, 'routes'))
        for contract in ('>=1.4', '>=2.0'):
            self.assertIn('ui-platform-actions: detail.tab Host requires contract >=1.5', check(slot, contract))
        for name, reason in (('org.zstack.header.vm.APINotThereMsg', ' is not a class of the platform'),
                             ('org.zstack.header.longjob.APISubmitLongJobMsg', ': name the operation itself, it may also run as a long job'),
                             *((setting, ': use resourceConfigs for one resource, globalConfig.field for the global value')
                               for setting in ('org.zstack.core.config.APIUpdateGlobalConfigMsg',
                                               'org.zstack.core.config.APIResetGlobalConfigMsg',
                                               'org.zstack.resourceconfig.APIDeleteResourceConfigMsg')),
                             (own, ': it is not an operation of the platform for plugins')):
            self.assertEqual(['ui-platform-actions: ' + name + reason], check(dict(slot, platformActions=[name])))
        for name in ('vm.APIQueryVmInstanceMsg', 'vm.APIInternalMsg', 'vm.VmInstanceVO'):
            self.assertEqual(['ui-platform-actions: org.zstack.header.%s is not an operation of the platform: an API message '
                              'with a REST route, answered by an event' % name],
                             check(dict(slot, platformActions=['org.zstack.header.' + name])))
        self.assertEqual(['ui-platform-actions: detail.tab Host contains duplicate action names'],
                         check(dict(slot, platformActions=names + names)))
        for wrong in ([], ['org.example.**'], 'org.example.A', [1]):
            self.assertEqual(['ui-platform-actions: detail.tab Host must be a non-empty list of fully qualified action names'],
                             check(dict(slot, platformActions=wrong)))
        menu = {'key': 'tpm.x', 'route': '/plugin/tpm/x', 'platformActions': names}
        self.assertIn('ui-menu-platform-actions: tpm.x', check(menu, kind='menus'))

    def test_the_operation_of_contracts_before_1_8_stays(self):
        entry = {'slot': 'detail.field', 'resource': 'Cluster', 'module': './Field', 'platformActions': [self.ATTACH]}
        for contract in ('>=1.5', '>=1.7'):
            self.assertEqual([], self.ui_stage(files={'ui/slots.json': json.dumps([entry])}, requires={'contract': contract})
                             if contract == '>=1.5' else [p for p in self.ui_stage(
                                 files={'ui/slots.json': json.dumps([entry])}, requires={'contract': contract}) if 'actions' in p])
            for other in (dict(entry, requiredApis=['org.zstack.plugin.tpm.APIReadMsg']), dict(entry, resource='VmInstance'),
                          dict(entry, platformActions=['org.zstack.header.image.APIAddImageMsg'])):
                self.assertIn('ui-platform-actions: detail.field %s requires contract >=1.8' % other['resource'],
                              self.ui_stage(files={'ui/slots.json': json.dumps([other])}, requires={'contract': contract}))

    def test_route_prefix(self):
        self.assertIn('ui-route: /tpm/x', self.ui_stage(files={
            'ui/routes.json': '[{"path": "/tpm/x", "module": "./X"}]',
            'ui/menus.json': '[]'}))

    def test_menu_key_prefix(self):
        self.assertIn('ui-menu: x.tasks', self.ui_stage(files={
            'ui/menus.json': '[{"key": "x.tasks", "parent": "network.service", "title": "tpm.menu", "route": "/plugin/tpm/x", "order": 1}]'}))

    def test_menu_route_must_exist(self):
        self.assertIn('ui-menu: tpm.x', self.ui_stage(files={
            'ui/menus.json': '[{"key": "tpm.x", "parent": "network.service", "title": "tpm.menu", "route": "/plugin/tpm/y", "order": 1}]'}))

    def test_unsupported_slot(self):
        self.assertIn('ui-slot: detail.tab L3Network', self.ui_stage(files={
            'ui/slots.json': '[{"slot": "detail.tab", "resource": "L3Network", "module": "./Tab", "title": "tpm.tab"}]'}))

    def test_platform_slots_include_the_vm_and_project_tabs(self):
        self.assertEqual([], self.ui_stage(files={'ui/slots.json': (
            '[{"slot": "detail.tab", "resource": "VmInstance", "module": "./Tab", "title": "tpm.tab"}, '
            '{"slot": "detail.tab", "resource": "IAM2Project", "module": "./Tab", "title": "tpm.tab"}]')}))

    def test_column_layout_is_opt_in_and_legacy_remote_fields_remain_permissive(self):
        remote = {'slot': 'list.column', 'resource': 'VmInstance', 'module': './Column', 'title': 'tpm.tab'}
        self.assertEqual([], self.ui_stage(files={'ui/slots.json': json.dumps([dict(remote, size='legacy')])}))
        self.assertEqual([], self.ui_stage(files={'ui/slots.json': json.dumps([
            dict(remote, columnLayout={'size': 300})])}))
        # Remote declarations are passed through; the BFF treats malformed layout as no layout.
        self.assertEqual([], self.ui_stage(files={'ui/slots.json': json.dumps([
            dict(remote, columnLayout={'size': 999})])}))

    def test_a_column_of_the_server_part_is_a_list_column(self):
        ui = {'slots': 'ui/slots.json', 'i18n': 'ui/locale/'}
        labels = '{"tpm.statistics":"Statistics"}'
        column = {'slot': 'list.column', 'resource': 'VmInstance', 'module': 'statistics', 'title': 'tpm.statistics'}
        both = dict(column, export=True)

        def check(entries, contract='>=1.8'):
            files = {'ui/slots.json': json.dumps(entries), 'ui/locale/en-US.json': labels, 'ui/locale/zh-CN.json': labels,
                     'ui/remote/mf-manifest.json': None, 'ui/routes.json': None, 'ui/menus.json': None}
            return self.ui_stage(ui=ui, files=files, requires={'contract': contract})

        for entries in ([column], [both, dict(both, resource='Volume')], [column, dict(column, module='other')],
                        [dict(both, columnLayout={'size': 300})]):
            self.assertEqual([], check(entries), entries)
        self.assertEqual(['ui slot list.column VmInstance in this form requires contract >=1.8'], check([column], '>=1.7'))
        for entries in ([column, both], [dict(column, export='true')], [dict(column, module='../other')], [dict(column, path='/x')],
                        [dict(column, title='foreign.title')], [dict(column, title='tpm.absent')], [dict(column, resource='NoSuchList')],
                        [dict(both, columnLayout={'size': 79})]):
            self.assertTrue(check(entries), entries)

    def test_a_drawn_column_names_its_column_on_the_server_to_be_exported(self):
        cell = {'slot': 'list.column', 'resource': 'VmInstance', 'module': './Cell', 'title': 'tpm.tab'}
        named = dict(cell, column='department', export=True)
        manifest = json.dumps({'shared': [{'name': zpkg_tool.UI_TOOLKIT, 'singleton': True}]})

        def check(entries, contract='>=1.8'):
            return self.ui_stage(files={'ui/slots.json': json.dumps(entries), 'ui/remote/mf-manifest.json': manifest},
                                 requires={'contract': contract})

        self.assertEqual([], check([named]))
        self.assertEqual([], check([cell]))
        self.assertTrue(check([named], '>=1.7'))
        for entries in ([dict(cell, export=True)], [dict(named, column='a.b')], [named, dict(cell, module='department')]):
            self.assertTrue(check(entries), entries)

    def test_stage_2_slots_are_platform_slots(self):
        slots = [('list.column', 'SecurityGroupRule'), ('list.column', 'Host.VmInstance'), ('list.column', 'VmInstance'), ('detail.field', 'VmInstance'),
                 ('form.field', 'ResizeRootVolume'), ('form.field', 'ResizeDataVolume')]
        self.assertEqual([], self.ui_stage(files={'ui/slots.json': '[%s]' % ', '.join(
            '{"slot": "%s", "resource": "%s", "module": "./T", "title": "tpm.tab"}' % s for s in slots)}))
        # another resource of these kinds is still refused
        self.assertEqual(['ui-slot: list.column Zone requires contract >=1.8'], self.ui_stage(files={
            'ui/slots.json': '[{"slot": "list.column", "resource": "Zone", "module": "./T", "title": "tpm.tab"}]'}))

    def test_stage_3_slots_are_platform_slots(self):
        slots = [('form.field', 'CreateVmInstance'), ('form.field', 'CreatePrimaryStorage'), ('detail.field', 'Cluster')]
        self.assertEqual([], self.ui_stage(files={'ui/slots.json': '[%s]' % ', '.join(
            '{"slot": "%s", "resource": "%s", "module": "./T", "title": "tpm.tab"}' % s for s in slots)}))
        # another resource of these kinds is still refused
        self.assertEqual(['ui-slot: form.field CreateOtherNetwork'], self.ui_stage(files={
            'ui/slots.json': '[{"slot": "form.field", "resource": "CreateOtherNetwork", "module": "./T", "title": "tpm.tab"}]'}))

    def test_optional_form_fields_requiring_toolkit_161(self):
        for resource in ('CreateL2Network', 'CloneVmInstance'):
            entry = {'slot': 'form.field', 'resource': resource, 'module': './T', 'title': 'tpm.tab'}
            files = {'ui/slots.json': json.dumps([entry]),
                     'ui/remote/mf-manifest.json': json.dumps({'shared': [
                         {'name': '@zstack/design-biz-cloud/feature-plugin-v1', 'singleton': True}]})}
            self.assertEqual('1.6.1', zpkg_tool.UI_TOOLKIT_SLOTS[('form.field', resource)])
            self.assertEqual([], self.ui_stage(files=files, requires={'contract': '>=1.6'}))
            self.assertIn('invalid or duplicate form.field: ' + resource,
                          self.ui_stage(files=files, requires={'sdk': '>=1.0 <2'}))
        unsupported = dict(entry, resource='CreateOtherNetwork')
        unsupported_files = dict(files, **{'ui/slots.json': json.dumps([unsupported])})
        self.assertIn('ui-slot: form.field CreateOtherNetwork',
                      self.ui_stage(files=unsupported_files, requires={'contract': '>=1.6'}))

    def test_plugin_may_use_a_slot_of_a_module_package_it_is_checked_with(self):
        l3_tab = {'ui/slots.json': '[{"slot": "detail.tab", "resource": "L3Network", "module": "./Tab", "title": "tpm.tab"}]'}
        pkg = module_package(self.tmp, slots=[{'slot': 'detail.tab', 'resource': 'L3Network'}])
        self.assertEqual([], self.ui_stage(files=l3_tab, module_packages=[pkg], requires=REQUIRES_COMPUTE))
        self.assertIn('ui-slot: detail.tab L3Network', self.ui_stage(files=l3_tab, requires=REQUIRES_COMPUTE))
        other = module_package(self.tmp, name='iam2', slots=[{'slot': 'detail.tab', 'resource': 'IAM2Project'}])
        requires = {'sdk': '>=1.0 <2', 'plugins': [{'id': 'iam2-module', 'version': '>=5.5.48.157.1'}]}
        self.assertIn('ui-slot: detail.tab L3Network', self.ui_stage(files=l3_tab, module_packages=[other], requires=requires))

    def test_locales_must_match(self):
        self.assertIn('ui-i18n: tpm.a', self.ui_stage(files={
            'ui/locale/zh-CN.json': '{"tpm.menu": "x", "tpm.tab": "y", "tpm.a": "z"}'}))

    def test_optional_locale_translates_a_subset_of_plugin_keys(self):
        self.assertEqual([], self.ui_stage(files={'ui/locale/fr-FR.json': '{"tpm.tab": "Onglet"}'}))
        self.assertIn('ui-i18n: menu', self.ui_stage(files={'ui/locale/fr-FR.json': '{"menu": "Menu"}'}))
        self.assertIn('ui-i18n: tpm.new', self.ui_stage(files={'ui/locale/ja-JP.json': '{"tpm.new": "New"}'}))
        self.assertIn('ui-i18n: tpm.tab', self.ui_stage(files={'ui/locale/de-DE.json': '{"tpm.tab": 3}'}))

    def test_audit_label_requires_the_plugins_service_message_and_class(self):
        name = 'org.zstack.plugin.tpm.APIProbeMsg'
        key = 'tpm.auditApi.' + name
        labels = '{"tpm.menu":"x","tpm.tab":"y","%s":"Probe"}' % key
        xml = '<service><message><name>%s</name></message></service>' % name
        files = {'ui/locale/en-US.json': labels, 'ui/locale/zh-CN.json': labels,
                 'classes/serviceConfig/tpm.xml': xml}
        self.assertIn('ui-audit-api: ' + name, self.ui_stage(files=files))
        stage = os.path.join(self.tmp, 'ui-stage')
        compile_jar(self.tmp, {'APIProbeMsg.java': 'package org.zstack.plugin.tpm; public class APIProbeMsg {}'},
                    os.path.join(stage, 'lib', 'tpm.jar'))
        desc = {'id': 'tpm', 'ui': UI_PART}
        self.assertEqual([], zpkg_tool.ui_problems(stage, desc))
        os.remove(os.path.join(stage, 'classes', 'serviceConfig', 'tpm.xml'))
        self.assertIn('ui-audit-api: ' + name, zpkg_tool.ui_problems(stage, desc))

    def test_locale_keys_must_be_prefixed(self):
        self.assertIn('ui-i18n: menu', self.ui_stage(files={
            'ui/locale/zh-CN.json': '{"tpm.menu": "x", "tpm.tab": "y", "menu": "z"}',
            'ui/locale/en-US.json': '{"tpm.menu": "x", "tpm.tab": "y", "menu": "z"}'}))

    def test_missing_manifest(self):
        self.assertIn('ui-missing: ui/remote/mf-manifest.json', self.ui_stage(files={'ui/remote/mf-manifest.json': None}))

    def test_ui_files_need_a_declared_ui_part(self):
        stage = os.path.join(self.tmp, 'undeclared-ui')
        os.makedirs(os.path.join(stage, 'ui', 'remote'))
        open(os.path.join(stage, 'ui', 'remote', 'mf-manifest.json'), 'w').close()
        self.assertEqual(['ui-field: ui'], zpkg_tool.ui_problems(stage, {'id': 'tpm'}))

    def test_ui_bff_is_refused(self):
        # plugin code does not run in the BFF, which all users share and which cannot unload it
        self.assertEqual(['ui-bff: ui/bff/'], self.ui_stage(files={'ui/bff/index.js': ''}))
        self.assertIn('ui-field: bff', self.ui_stage(ui=dict(UI_PART, bff='ui/bff/')))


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

    def test_allowlist_entries_exist(self):
        self.assertEqual([], self.missing_entries(HOT_LIST))

    def test_contract_services_entries_exist(self):
        self.assertEqual([], self.missing_entries(os.path.join(HERE, 'contract-services.txt')))


class TestPack(CheckCase):
    def make_stage(self):
        stage = os.path.join(self.tmp, 'stage')
        os.makedirs(os.path.join(stage, 'lib'))
        os.makedirs(os.path.join(stage, 'classes', 'serviceConfig'))
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            yaml.safe_dump({'id': 'tpm', 'version': '1.0.0', 'requires': {'sdk': '>=1.0 <2'}}, f)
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

    def test_pack_stamps_activation(self):
        stage = self.make_stage()
        with open(os.path.join(stage, 'plugin.yaml'), 'w') as f:
            f.write('# kept\nid: tpm\nversion: 1.0.0\nactivation: H\nrequires:\n  sdk: ">=1.0 <2"\n')
        zpkg_tool.stamp_activation(stage, 'R')
        pkg = zpkg_tool.pack(stage, self.tmp)
        with tarfile.open(pkg, 'r:gz') as tar:
            text = tar.extractfile('plugin.yaml').read().decode('utf-8')
        self.assertEqual('# kept\nid: tpm\nversion: 1.0.0\nactivation: R\nrequires:\n  sdk: ">=1.0 <2"\n', text)
        zpkg_tool.stamp_activation(stage, 'H')
        with open(os.path.join(stage, 'plugin.yaml')) as f:
            self.assertEqual({'id': 'tpm', 'version': '1.0.0', 'activation': 'H', 'requires': {'sdk': '>=1.0 <2'}},
                             yaml.safe_load(f))

    def test_stamp_adds_missing_activation(self):
        stage = self.make_stage()
        zpkg_tool.stamp_activation(stage, 'H')
        with open(os.path.join(stage, 'plugin.yaml')) as f:
            self.assertEqual('H', yaml.safe_load(f)['activation'])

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
    """The packer, zstack-ctl and the page know the same slots and entry forms. The other two repositories stand beside
    this one, or where ZPKG_TEST_UTILITY_REPO and ZPKG_TEST_UI_REPO say."""
    FIRST, LAST = '# The entry forms of contract 1.8.', '# The end of the part both files hold.'

    def beside(self, variable, *names):
        for path in [os.environ.get(variable)] + [os.path.join(os.path.dirname(REPO), name) for name in names]:
            if path and os.path.isdir(path):
                return path
        self.skipTest('%s is not checked out beside this repository, name it in %s' % (names[0], variable))

    def installer(self):
        return os.path.join(self.beside('ZPKG_TEST_UTILITY_REPO', 'zstack-utility'), 'zstackctl')

    def test_the_installer_holds_the_entry_forms_word_for_word(self):
        parts = []
        for path in (os.path.join(HERE, 'zpkg_tool.py'), os.path.join(self.installer(), 'zstackctl', 'feature_plugin.py')):
            with open(path, encoding='utf-8') as f:
                text = f.read()
            self.assertEqual([1, 1], [text.count(self.FIRST), text.count(self.LAST)], path)
            parts.append(text[text.index(self.FIRST):text.index(self.LAST)])
        self.assertEqual(*parts)

    def test_the_installer_has_the_same_lists(self):
        folder = self.installer()
        sys.path.insert(0, folder)
        try:
            installer = importlib.import_module('zstackctl.feature_plugin')
        finally:
            sys.path.remove(folder)
        for name in ('UI_PATHS', 'UI_LOCALES', 'REPLACE_BLOCKS', 'UI_HIDEABLE_ACTIONS',
                     'UI_TOOLKIT_SLOTS', 'UI_TOOLKIT_18', 'UI_SLOTS', 'SLOT_KINDS', 'UI_OPEN_KINDS', 'TABLE_CHANGE',
                     'CREATED_TABLE'):
            self.assertEqual(getattr(installer, name), getattr(zpkg_tool, name), name)

    def page(self, *names):
        path = os.path.join(self.beside('ZPKG_TEST_UI_REPO', 'zstack-ui-next', 'ui-next'), 'packages', 'products', 'cloud', *names)
        with open(path, encoding='utf-8') as f:
            return f.read()

    def toolkit(self, name):
        return self.page('shared', 'design-biz', 'src', 'feature-plugin', name)

    def test_the_page_has_every_name_of_the_packer(self):
        # the page may be ahead by the names of its next release; one that it lost would break installed plugins
        page = zpkg_tool.ui_named_places(json.loads(self.page('bff', 'src', 'ui-config', 'plugin-places.json')))
        packer = zpkg_tool.ui_contract_places()
        self.assertEqual([], sorted(packer[max(packer)] - page))

    def test_lists_of_one_query_have_the_same_search_fields(self):
        slots, keys = ['list.column', 'list.filter'], {'state': {'queryType': 'input'}, 'cpuNum': {'queryType': 'range'}}
        shared = {'VmInstance': {'slots': slots, 'searchKeys': keys}, 'Host.VmInstance': {'slots': slots, 'keysOf': 'VmInstance'},
                  'Tag.VmInstance': {'slots': ['list.column'], 'keysOf': 'VmInstance'}}
        written_out = {name: {'slots': place['slots'], 'searchKeys': keys} for name, place in shared.items()}
        self.assertEqual(zpkg_tool.ui_named_places(written_out), zpkg_tool.ui_named_places(shared))
        self.assertIn(('list.filter', 'Host.VmInstance', 'cpuNum'), zpkg_tool.ui_named_places(shared))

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
            {place for place in zpkg_tool.ui_named_places(places) if len(place) == 3})

    def test_every_call_of_the_toolkit_is_sorted(self):
        """What a part that calls no interface of its plugin may take: a new hook of the toolkit needs a decision."""
        reads_the_platform = {'useFeaturePluginListQuery', 'useFeaturePluginListRead', 'useFeaturePluginAccount'}
        calls = set(re.findall(r'\buseFeaturePlugin\w+|\bFeaturePluginResourceFilter\b', self.toolkit('toolkit-v1.ts')))
        self.assertEqual(sorted(calls), sorted(reads_the_platform | zpkg_tool.UI_OWN_API_EXPORTS | zpkg_tool.UI_OPERATION_EXPORTS))

    def test_the_page_has_the_same_slots(self):
        table = re.search(r'FEATURE_PLUGIN_SLOTS = (\{.*?\n\}) as const;', self.toolkit('slots.ts'), re.S).group(1)
        page = json.loads(re.sub(r',(\s*[\]}])', r'\1', table))
        self.assertEqual(sorted(zpkg_tool.UI_SLOTS), sorted((kind, name) for kind in page for name in page[kind]))


if __name__ == '__main__':
    unittest.main()
