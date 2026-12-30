package org.zstack.test.integration.kvm.host

import groovy.sql.Sql
import org.zstack.core.config.GlobalConfigBeforeUpdateExtensionPoint
import org.zstack.core.config.GlobalConfigException
import org.zstack.core.convert.PasswordConverter
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.core.encrypt.EncryptFacade
import org.zstack.core.encrypt.EncryptFacadeImpl
import org.zstack.core.encrypt.EncryptGlobalConfig
import org.zstack.core.thread.ThreadFacade
import org.zstack.header.core.encrypt.EncryptEntityMetadataVO
import org.zstack.header.core.encrypt.EncryptEntityMetadataVO_
import org.zstack.header.core.encrypt.EncryptEntityState
import org.zstack.kvm.KVMHostVO
import org.zstack.kvm.KVMHostVO_
import org.zstack.sdk.HostInventory
import org.zstack.sdk.UpdateGlobalConfigAction
import org.zstack.storage.ceph.backup.CephBackupStorageMonVO
import org.zstack.storage.ceph.primary.CephPrimaryStorageMonVO
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.BeanUtils

import javax.persistence.Convert
import javax.persistence.Entity
import javax.persistence.Table
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import static org.junit.Assert.assertThrows

/**
 * Created by kayo on 2018/9/12.
 */
class HostPasswordEncryptCase extends SubCase {
    EnvSpec env

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void setup() {
        useSpring(KvmTest.springSpec)
        spring {
            include("encrypt.xml")
        }
    }

    @Override
    void environment() {
        env = makeEnv {
            zone {
                name = "zone"

                cluster {
                    name = "cluster"

                    kvm {
                        name = "kvm1"
                        managementIp = "127.0.0.1"
                        username = "root"
                        password = "password"
                    }

                    kvm {
                        name = "kvm2"
                        managementIp = "127.0.0.2"
                        username = "root"
                        password = "password"
                    }
                }
            }
        }
    }

    void enableEncryptionConcurrently() {
        def config = EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT
        def threads = bean(ThreadFacade)
        def sql = new Sql(bean(DatabaseFacade).dataSource)
        def lockFree = { sql.firstRow("select is_free_lock(?)", [config.identity])[0] }
        def conversions = new AtomicInteger()
        def converted = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        // The encryption hook has finished, but the mode is still None.
        def pause = { oldConfig, newValue ->
            if (conversions.incrementAndGet() == 1) {
                converted.countDown()
                assert release.await(30, TimeUnit.SECONDS)
            }
        } as GlobalConfigBeforeUpdateExtensionPoint
        def enable = {
            updateGlobalConfig {
                category = config.category
                name = config.name
                value = "LocalEncryption"
            }
        } as Runnable

        config.installLocalBeforeUpdateExtension(pause)
        try {
            def first = CompletableFuture.runAsync(enable)
            assert converted.await(30, TimeUnit.SECONDS)
            assert lockFree() == 0
            def second = CompletableFuture.runAsync(enable)
            retryInSecs(10) {
                assert conversions.get() > 1 || threads.getChainTaskInfo(config.identity).pendingTask.size() == 1
            }
            release.countDown()
            CompletableFuture.allOf(first, second).get(30, TimeUnit.SECONDS)
            assert conversions.get() == 1
            retryInSecs(10) { assert lockFree() == 1 }

            // Another node has committed the mode, but its update event has not arrived yet.
            def savedMode = config.value()
            try {
                config.@value = "None"
                def action = new UpdateGlobalConfigAction(category: config.category, name: config.name,
                        value: "LocalEncryption", sessionId: adminSession())
                assert action.call().throwExceptionIfError().value.inventory.value == "LocalEncryption"
                assert conversions.get() == 1

                action.value = "None"
                assert action.call().error?.globalErrorCode == "ORG_ZSTACK_CORE_CONFIG_10001"
                assert config.reload().value == "LocalEncryption"
            } finally {
                config.@value = savedMode
            }
        } finally {
            release.countDown()
            config.localBeforeUpdateExtensions.remove(pause)
        }
    }

    void checkFailedKeyRotation(String hostUuid) {
        def sql = new Sql(bean(DatabaseFacade).dataSource)
        def cfg = EncryptGlobalConfig.ENCRYPT_ALGORITHM
        def readPassword = { sql.firstRow("select password from KVMHostVO where uuid=?", [hostUuid])[0] }
        def readKey = { sql.firstRow("select value from GlobalConfigVO where category=? and name=?", [cfg.category, cfg.name])[0] }
        try {
            String original = readPassword()
            String oldKey = readKey()
            assertThrows(GlobalConfigException) { cfg.updateValue("AQIDBA==") }
            assert oldKey == readKey() && cfg.value() == oldKey : "failed rotation must preserve both stored and active keys"
            assert original == readPassword() : "failed rotation must preserve the host ciphertext even without VM tags"
            assert bean(EncryptFacade).decrypt(readPassword()) == "password" : "the original password must remain readable"
        } finally {
            sql.close()
        }
    }

    void testHostPasswordEncrypt() {
        EncryptFacade encryptFacade = bean(EncryptFacade)
        def host = env.inventoryByName("kvm1") as HostInventory

        def password = Q.New(KVMHostVO.class).select(KVMHostVO_.password).eq(KVMHostVO_.uuid, host.uuid).findValue()

        assert password == "password"

        BeanUtils.reflections.getFieldsAnnotatedWith(Convert.class).forEach({ ec ->
            if (ec.getDeclaringClass().getAnnotation(Entity.class) == null || ec.getDeclaringClass().getAnnotation(Table.class) == null) {
                return;
            }
            if (!ec.getAnnotation(Convert.class).converter().equals(PasswordConverter.class)) {
                return;
            }

            String entityName = ec.getDeclaringClass().getSimpleName();
            String columnName = ec.getName();
            assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, entityName).eq(EncryptEntityMetadataVO_.columnName, columnName).findValue() == EncryptEntityState.NewAdded
        })

        expect(AssertionError.class) {
            updateGlobalConfig {
                category = EncryptGlobalConfig.CATEGORY
                name = EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.name
                value = "invalid"
            }
        }
        enableEncryptionConcurrently()
        checkFailedKeyRotation(host.uuid)

        retryInSecs {
            password = Q.New(KVMHostVO.class).select(KVMHostVO_.password).eq(KVMHostVO_.uuid, host.uuid).findValue()

            assert password == "password"
        }

        BeanUtils.reflections.getFieldsAnnotatedWith(Convert.class).forEach({ ec ->
            if (ec.getDeclaringClass().getAnnotation(Entity.class) == null || ec.getDeclaringClass().getAnnotation(Table.class) == null) {
                return;
            }
            if (!ec.getAnnotation(Convert.class).converter().equals(PasswordConverter.class)) {
                return;
            }

            String entityName = ec.getDeclaringClass().getSimpleName();
            String columnName = ec.getName();
            retryInSecs {
                assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, entityName).eq(EncryptEntityMetadataVO_.columnName, columnName).findValue() == EncryptEntityState.Encrypted
            }
        })

        assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, KVMHostVO.class.getSimpleName()).findValue() == EncryptEntityState.Encrypted

        //  test for unencrypted strings Decryption failures
        SQL.New(EncryptEntityMetadataVO.class)
                .eq(EncryptEntityMetadataVO_.entityName, KVMHostVO.class.getSimpleName())
                .set(EncryptEntityMetadataVO_.state, EncryptEntityState.NewAdded)
                .update()

        ((EncryptFacadeImpl) encryptFacade).handleNewAddedEncryptEntity()

        assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, KVMHostVO.class.getSimpleName()).findValue() == EncryptEntityState.Encrypted

        retryInSecs {
            password = Q.New(KVMHostVO.class).select(KVMHostVO_.password).eq(KVMHostVO_.uuid, host.uuid).findValue()

            // the value of findValue query will be processed by convertToEntityAttribute
            assert password == "password"
        }

        //  test handleNewAddedEncryptEntity again, result unchanged
        SQL.New(EncryptEntityMetadataVO.class)
                .eq(EncryptEntityMetadataVO_.entityName, KVMHostVO.class.getSimpleName())
                .set(EncryptEntityMetadataVO_.state, EncryptEntityState.NewAdded)
                .update()

        ((EncryptFacadeImpl) encryptFacade).handleNewAddedEncryptEntity()

        assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, KVMHostVO.class.getSimpleName()).findValue() == EncryptEntityState.Encrypted

        retryInSecs {
            password = Q.New(KVMHostVO.class).select(KVMHostVO_.password).eq(KVMHostVO_.uuid, host.uuid).findValue()

            // the value of findValue query will be processed by convertToEntityAttribute
            assert password == "password"
        }

        List<Tuple> needToChangeHosts = Q.New(KVMHostVO.class).select(KVMHostVO_.password, KVMHostVO_.uuid).listTuple()
        needToChangeHosts.forEach({ changeHost ->
            SQL.New(KVMHostVO.class)
                    .eq(KVMHostVO_.uuid, changeHost.get(1, String.class))
                    .set(KVMHostVO_.password, encryptFacade.decrypt(changeHost.get(0, String.class)))
                    .update()
        })

        retryInSecs {
            password = Q.New(KVMHostVO.class).select(KVMHostVO_.password).eq(KVMHostVO_.uuid, host.uuid).findValue()

            assert password == "password"
        }

        updateGlobalConfig {
            category = EncryptGlobalConfig.CATEGORY
            name = EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.name
            value = "None"
        }

        retryInSecs {
            password = Q.New(KVMHostVO.class).select(KVMHostVO_.password).eq(KVMHostVO_.uuid, host.uuid).findValue()

            assert password == "password"
        }

        BeanUtils.reflections.getFieldsAnnotatedWith(Convert.class).forEach({ ec ->
            if (ec.getDeclaringClass().getAnnotation(Entity.class) == null || ec.getDeclaringClass().getAnnotation(Table.class) == null) {
                return;
            }
            if (!ec.getAnnotation(Convert.class).converter().equals(PasswordConverter.class)) {
                return;
            }

            String entityName = ec.getDeclaringClass().getSimpleName();
            String columnName = ec.getName();
            assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, entityName).eq(EncryptEntityMetadataVO_.columnName, columnName).findValue() == EncryptEntityState.NewAdded

        })

        assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, KVMHostVO.class.getSimpleName()).findValue() == EncryptEntityState.NewAdded

        ((EncryptFacadeImpl) encryptFacade).handleNewAddedEncryptEntity()

        assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, KVMHostVO.class.getSimpleName()).findValue() == EncryptEntityState.NewAdded
        assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, CephBackupStorageMonVO.class.getSimpleName()).findValue() == EncryptEntityState.NewAdded
        assert Q.New(EncryptEntityMetadataVO.class).select(EncryptEntityMetadataVO_.state).eq(EncryptEntityMetadataVO_.entityName, CephPrimaryStorageMonVO.class.getSimpleName()).findValue() == EncryptEntityState.NewAdded

        retryInSecs {
            password = Q.New(KVMHostVO.class).select(KVMHostVO_.password).eq(KVMHostVO_.uuid, host.uuid).findValue()

            assert password == "password"
        }
    }


    @Override
    void test() {
        env.create {
            testHostPasswordEncrypt()
        }
    }
}
