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
import javax.persistence.MappedSuperclass;
import javax.persistence.Table;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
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

    // the conversions name an entity by its simple name, as JPQL entity and as table
    @Entity
    @Table(name = "PluginSecretTable")
    public static class PluginSecretWithTableNameVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    @Entity(name = "PluginSecretEntity")
    @Table
    public static class PluginSecretWithEntityNameVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    @MappedSuperclass
    public static class PluginSecretBase {
        @Column
        @Convert(converter = PasswordConverter.class)
        protected String inherited;
    }

    @Entity
    @Table
    public static class PluginSecretSubVO extends PluginSecretBase {
        @Id
        @Column
        private String uuid;
    }


    private Set<Field> before;
    private Set<Field> beforePlugins;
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
        beforePlugins = EncryptFacadeImpl.pluginEncryptedFields;
        platformPassword = field(PlatformSecretVO.class, "password");
        // the platform's fields, as the start-time class scan collects them
        EncryptFacadeImpl.encryptedFields = new HashSet<>(Collections.singleton(platformPassword));
        EncryptFacadeImpl.pluginEncryptedFields = new HashSet<>();
    }

    @After
    public void tearDown() {
        EncryptFacadeImpl.encryptedFields = before;
        EncryptFacadeImpl.pluginEncryptedFields = beforePlugins;
    }

    @Test
    public void aPluginColumnIsConvertedWhileItsEntitiesAreRegistered() throws Exception {
        List<Class<?>> entities = Arrays.asList(PluginSecretVO.class, PluginPlainVO.class);
        dbf.addPluginEntities(entities);

        assertEquals(new HashSet<>(Arrays.asList(field(PluginSecretVO.class, "password"),
                field(PluginSecretVO.class, "token"))), EncryptFacadeImpl.pluginEncryptedFields);
        assertEquals(Collections.singleton(platformPassword), EncryptFacadeImpl.encryptedFields);
        // the entity and the column the conversion reads and writes by uuid
        assertEquals(new HashSet<>(Arrays.asList("PlatformSecretVO.password", "PluginSecretVO.password",
                "PluginSecretVO.token")), bundles());

        dbf.removePluginEntities(entities);
        assertTrue(EncryptFacadeImpl.pluginEncryptedFields.isEmpty());
        assertEquals(Collections.singleton(platformPassword), EncryptFacadeImpl.encryptedFields);
        assertEquals(Collections.singleton("PlatformSecretVO.password"), bundles());
    }

    @Test
    public void aColumnTheConversionsCannotNameIsNotConverted() throws Exception {
        // no uuid, another table name, another entity name, a column of a mapped super class
        List<Class<?>> entities = Arrays.asList(PluginSecretWithoutUuidVO.class, PluginSecretWithTableNameVO.class,
                PluginSecretWithEntityNameVO.class, PluginSecretSubVO.class);
        dbf.addPluginEntities(entities);
        assertTrue(EncryptFacadeImpl.pluginEncryptedFields.isEmpty());
        assertEquals(Collections.singleton(platformPassword), EncryptFacadeImpl.encryptedFields);

        dbf.removePluginEntities(entities);
        assertTrue(EncryptFacadeImpl.pluginEncryptedFields.isEmpty());
    }

    @Test
    public void withoutPluginColumnsAConversionIsThePlatformPassAlone() {
        List<Collection<Field>> passes = new ArrayList<>();
        new EncryptFacadeImpl().convert(passes::add);
        assertEquals(1, passes.size());
        assertSame(EncryptFacadeImpl.encryptedFields, passes.get(0));
    }

    @Test
    public void aPluginColumnThatFailsLeavesThePlatformPassStanding() throws Exception {
        dbf.addPluginEntities(Collections.singletonList(PluginSecretVO.class));
        Field failing = field(PluginSecretVO.class, "password");
        List<Collection<Field>> passes = new ArrayList<>();

        new EncryptFacadeImpl().convert(fields -> {
            passes.add(fields);
            if (fields.contains(failing)) {
                throw new IllegalStateException("made-up failure of a plugin table");
            }
        });

        // the platform's pass first and alone, then each plugin column in a pass of its own
        assertSame(EncryptFacadeImpl.encryptedFields, passes.get(0));
        assertEquals(new HashSet<>(Arrays.asList(Collections.singleton(failing),
                Collections.singleton(field(PluginSecretVO.class, "token")))),
                new HashSet<>(passes.subList(1, passes.size())));
        assertEquals(3, passes.size());
        dbf.removePluginEntities(Collections.singletonList(PluginSecretVO.class));
    }

    @Test
    public void aWalkOverTheColumnsGoesOnWhileAPluginLoadsAndUnloads() throws Exception {
        List<Class<?>> entities = Collections.singletonList(PluginSecretVO.class);
        dbf.addPluginEntities(entities);

        Set<Field> walked = new HashSet<>();
        Iterator<Field> it = EncryptFacadeImpl.pluginEncryptedFields.iterator();
        walked.add(it.next());
        dbf.removePluginEntities(entities);
        dbf.addPluginEntities(Collections.singletonList(PluginPlainVO.class));
        dbf.addPluginEntities(entities);
        it.forEachRemaining(walked::add);

        assertEquals(new HashSet<>(Arrays.asList(field(PluginSecretVO.class, "password"),
                field(PluginSecretVO.class, "token"))), walked);
        assertFalse(walked.contains(field(PluginPlainVO.class, "password")));
        assertTrue(EncryptFacadeImpl.pluginEncryptedFields.contains(field(PluginSecretVO.class, "token")));
        dbf.removePluginEntities(entities);
    }
}
