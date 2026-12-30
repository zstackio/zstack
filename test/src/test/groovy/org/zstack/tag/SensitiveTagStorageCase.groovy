package org.zstack.tag

import org.junit.After
import org.junit.Before
import org.junit.Test
import org.zstack.core.Platform
import org.zstack.core.aspect.EncryptColumnAspect
import org.zstack.core.componentloader.PluginRegistry
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.EntityMetadata
import org.zstack.core.encrypt.DefaultEncryptDriver
import org.zstack.core.encrypt.EncryptFacade
import org.zstack.core.encrypt.EncryptGlobalConfig
import org.zstack.header.apimediator.ApiMessageInterceptionException
import org.zstack.header.errorcode.OperationFailureException
import org.zstack.header.tag.SystemTagVO

import javax.persistence.EntityManager
import javax.persistence.TypedQuery
import java.util.function.BiFunction

import static org.junit.Assert.assertThrows
import static org.mockito.Mockito.*

class SensitiveTagStorageCase {
    @SensitiveTag(tokens = ["value"], supportsStorageEncryption = true)
    static PatternedSystemTag declaration
    PatternedSystemTag tag = new PatternedSystemTag("config::{value}", Object)
    @SensitiveTag(tokens = ["userdata"], customizeOutput = org.zstack.compute.vm.VmSystemTags.UserdataTagOutputHandler)
    static PatternedSystemTag userdataDeclaration
    def savedKey = EncryptGlobalConfig.ENCRYPT_ALGORITHM
    def savedDriver = EncryptGlobalConfig.ENCRYPT_DRIVER
    SensitiveTagCipher cipher
    EncryptFacade facade
    def errors

    @Before
    void setup() {
        def driver = new DefaultEncryptDriver()
        EncryptGlobalConfig.ENCRYPT_DRIVER = mock(org.zstack.core.config.GlobalConfig)
        EncryptGlobalConfig.ENCRYPT_ALGORITHM = mock(org.zstack.core.config.GlobalConfig)
        when(EncryptGlobalConfig.ENCRYPT_DRIVER.value()).thenReturn("default")
        when(EncryptGlobalConfig.ENCRYPT_ALGORITHM.value()).thenReturn("0123456789abcdef".bytes.encodeBase64().toString())
        facade = mock(EncryptFacade)
        when(facade.encryptorForDriver("default")).thenReturn({ data, key -> driver.encrypt(data, key) } as BiFunction)
        when(facade.decryptorForDriver("default")).thenReturn({ data, key -> driver.decrypt(data, key) } as BiFunction)
        tag.tagMgr = new TagManagerImpl()
        tag.tagMgr.encryptFacade = facade
        tag.annotation = getClass().getDeclaredField("declaration").getAnnotation(SensitiveTag)
        cipher = SensitiveTagCipher.current(facade)
        errors = mockStatic(Platform)
    }

    @After
    void reset() {
        errors?.close()
        EncryptGlobalConfig.ENCRYPT_DRIVER = savedDriver
        EncryptGlobalConfig.ENCRYPT_ALGORITHM = savedKey
    }

    @Test
    void roundTripAndIdempotence() {
        def stored = tag.encodeForStorage("config::some::value", cipher)
        assert stored.startsWith("config::ENC:")
        assert tag.encodeForStorage(stored, cipher) == stored
        assert tag.getTokenByTag(stored, "value") == "some::value"
        assert tag.encodeForStorage(stored, null) == "config::some::value"
    }

    @Test
    void storageEncryptionRequiresBothResourceTypeAndExplicitOptIn() {
        def manager = tag.tagMgr
        def masked = new PatternedSystemTag("userdata::{userdata}", Object)
        masked.annotation = getClass().getDeclaredField("userdataDeclaration").getAnnotation(SensitiveTag)
        manager.@sensitiveTags.addAll([tag, masked])

        assert manager.findEncryptableTag("Object", "config::value") == tag : "declared tag must be matched"
        assert manager.findEncryptableTag("Other", "config::value") == null : "same format on another resource must stay untouched"
        assert manager.findEncryptableTag("Object", "userdata::data") == null : "masking alone must not enable storage encryption"
    }

    @Test
    void undeclaredTagPreservesReservedPrefix() {
        def plain = new PatternedSystemTag("config::{value}", Object)
        assert plain.getTokenByTag("config::ENC:literal", "value") == "ENC:literal"
    }

    @Test
    void unreadableCiphertextIsRejectedInEveryMode() {
        [cipher, null].each { target ->
            assertThrows(OperationFailureException) { tag.encodeForStorage("config::ENC:invalid", target) }
        }
    }

    @Test
    void readUsesTheConfiguredDriverForBothParameterAndCipher() {
        tag.getTokenByTag(tag.encodeForStorage("config::value", cipher), "value")
        verify(facade, never()).decrypt(anyString(), anyString())
        verify(facade, atLeastOnce()).decryptorForDriver("default")
    }

    @Test
    void apiRejectsReservedPrefixOnlyForEncryptableTokens() {
        def manager = tag.tagMgr
        manager.@sensitiveTags.add(tag)
        assertThrows(ApiMessageInterceptionException) { manager.validateSensitiveTagInput("config::ENC:literal") }
        manager.validateSensitiveTagInput("config::literal")
        manager.validateSensitiveTagInput("other::ENC:literal")
    }

    @Test
    void invalidCiphertextFailsBusinessReadButLoggingMasksIt() {
        assertThrows(OperationFailureException) { tag.getTokenByTag("config::ENC:invalid", "value") }
        assert tag.hideSensitiveInfo("config::ENC:invalid") == "config::*****"
    }

    @Test
    void loggingMaskedOrMalformedUserdataDoesNotBreakTheResponse() {
        def pattern = new PatternedSystemTag("userdata::{userdata}", Object)
        pattern.annotation = getClass().getDeclaredField("userdataDeclaration").getAnnotation(SensitiveTag)
        assert pattern.hideSensitiveInfo("userdata::*****") == "userdata::*****"
        assert pattern.hideSensitiveInfo("userdata::*invalid*") == "userdata::*****"
    }

    @Test
    void refusesExpandedCiphertext() {
        assertThrows(OperationFailureException) { tag.encodeForStorage("config::" + "x" * 50000, cipher) }
    }

    @Test
    void copyUsesOneGlobalSettingAndLeavesOrdinaryTagsAlone() {
        def manager = spy(tag.tagMgr)
        doReturn(cipher).when(manager).storageCipherIfEnabled()
        def dbf = mock(DatabaseFacade)
        def em = mock(EntityManager)
        def query = mock(TypedQuery)
        manager.@dbf = dbf
        manager.@sensitiveTags.add(tag)
        when(dbf.getEntityManager()).thenReturn(em)
        when(em.createQuery(anyString(), eq(SystemTagVO.class))).thenReturn(query)
        def source = ["config::first", "enabled::true", "config::second"].collect {
            new SystemTagVO(resourceUuid: "source", resourceType: "Object", tag: it)
        }
        when(query.getResultList()).thenReturn(source)
        def copied = []
        doAnswer { invocation -> copied.add(invocation.getArgument(0).tag); null }.when(em).persist(any())
        def aspect = EncryptColumnAspect.aspectOf()
        def registryField = aspect.class.getDeclaredField("pluginRegistry")
        registryField.accessible = true
        def previousRegistry = registryField.get(aspect)
        registryField.set(aspect, mock(PluginRegistry))
        def metadata = mockStatic(EntityMetadata)
        try {
            manager.copySystemTag("source", "Object", "target", "Object")
        } finally {
            metadata.close()
            registryField.set(aspect, previousRegistry)
        }

        assert copied[1] == "enabled::true"
        def encrypted = copied.findAll { it.startsWith("config::ENC:") }
        assert encrypted.collect { tag.getTokenByTag(it, "value") } == ["first", "second"]
        verify(manager, times(1)).storageCipherIfEnabled()
    }
}
