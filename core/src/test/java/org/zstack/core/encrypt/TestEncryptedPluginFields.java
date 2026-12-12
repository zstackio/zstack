package org.zstack.core.encrypt;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.convert.PasswordConverter;
import org.zstack.core.convert.SpecialDataConverter;
import org.zstack.core.db.DatabaseFacadeImpl;

import javax.persistence.Column;
import javax.persistence.Convert;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestEncryptedPluginFields {
    @Entity
    @Table
    public static class PlatformSecretVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    @Entity
    @Table
    public static class PluginSecretVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
        @Column
        @Convert(converter = SpecialDataConverter.class)
        private String token;
        @Column
        private String name;
    }

    @Entity
    @Table
    public static class PluginPlainVO {
        @Id
        @Column
        private String uuid;
        @Column
        private String password;
    }

    // the conversions find a column's rows by uuid
    @Entity
    @Table
    public static class PluginSecretWithoutUuidVO {
        @Id
        @Column
        private long id;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    private Set<Field> before;
    private Field platformPassword;
    private final DatabaseFacadeImpl dbf = new DatabaseFacadeImpl();

    private static Field field(Class<?> clz, String name) throws NoSuchFieldException {
        return clz.getDeclaredField(name);
    }

    private static Set<String> bundles() {
        return new EncryptFacadeImpl().getConfidentialityEncryptionBundle().stream()
                .map(b -> b.getEncryptedClass() + "." + b.getEncryptedColumn())
                .collect(Collectors.toSet());
    }

    @Before
    public void setUp() throws Exception {
        before = EncryptFacadeImpl.encryptedFields;
        platformPassword = field(PlatformSecretVO.class, "password");
        // the platform's fields, as the start-time class scan collects them
        EncryptFacadeImpl.encryptedFields = new HashSet<>(Collections.singleton(platformPassword));
    }

    @After
    public void tearDown() {
        EncryptFacadeImpl.encryptedFields = before;
    }

    @Test
    public void aPluginColumnIsConvertedWhileItsEntitiesAreRegistered() throws Exception {
        List<Class<?>> entities = Arrays.asList(PluginSecretVO.class, PluginPlainVO.class);
        dbf.addPluginEntities(entities);

        Set<Field> expected = new HashSet<>(Arrays.asList(platformPassword,
                field(PluginSecretVO.class, "password"), field(PluginSecretVO.class, "token")));
        assertEquals(expected, EncryptFacadeImpl.encryptedFields);
        // what the conversion walks: the entity and the column it reads and writes by uuid
        assertEquals(new HashSet<>(Arrays.asList("PlatformSecretVO.password", "PluginSecretVO.password",
                "PluginSecretVO.token")), bundles());

        dbf.removePluginEntities(entities);
        assertEquals(Collections.singleton(platformPassword), EncryptFacadeImpl.encryptedFields);
        assertEquals(Collections.singleton("PlatformSecretVO.password"), bundles());
    }

    @Test
    public void aColumnOfAnEntityWithoutUuidIsNotConverted() throws Exception {
        List<Class<?>> entities = Collections.singletonList(PluginSecretWithoutUuidVO.class);
        dbf.addPluginEntities(entities);
        assertEquals(Collections.singleton(platformPassword), EncryptFacadeImpl.encryptedFields);

        dbf.removePluginEntities(entities);
        assertEquals(Collections.singleton(platformPassword), EncryptFacadeImpl.encryptedFields);
    }

    @Test
    public void aWalkOverTheColumnsGoesOnWhileAPluginLoadsAndUnloads() throws Exception {
        List<Class<?>> entities = Collections.singletonList(PluginSecretVO.class);
        dbf.addPluginEntities(entities);

        Set<Field> walked = new HashSet<>();
        Iterator<Field> it = EncryptFacadeImpl.encryptedFields.iterator();
        walked.add(it.next());
        dbf.removePluginEntities(entities);
        dbf.addPluginEntities(Collections.singletonList(PluginPlainVO.class));
        dbf.addPluginEntities(entities);
        it.forEachRemaining(walked::add);

        assertEquals(new HashSet<>(Arrays.asList(platformPassword, field(PluginSecretVO.class, "password"),
                field(PluginSecretVO.class, "token"))), walked);
        assertFalse(walked.contains(field(PluginPlainVO.class, "password")));
        assertTrue(EncryptFacadeImpl.encryptedFields.contains(field(PluginSecretVO.class, "token")));
    }
}
