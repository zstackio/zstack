package org.zstack.core.db;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.header.core.encrypt.EncryptColumn;
import org.zstack.header.vo.ResourceVO;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;
import java.util.Arrays;
import java.util.Collection;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Which saved entity EncryptColumnAspect hands to the extensions of a resource's encrypted column after a persist
 * and a merge: a resource with an encrypted column only.
 */
public class TestEncryptedResourceEntities {
    @Entity
    @Table
    public static class SecretResourceVO extends ResourceVO {
        @Column
        @EncryptColumn
        private String password;
    }

    // as a feature plugin's entity: its own table, not a resource
    @Entity
    @Table
    public static class PluginCredentialVO {
        @Id
        @Column
        private String uuid;

        @Column
        @EncryptColumn
        private String password;
    }

    @Entity
    @Table
    public static class PlainPluginVO {
        @Id
        @Column
        private String uuid;

        @Column
        private String name;
    }

    private final Collection<Class<?>> entities = Arrays.asList(SecretResourceVO.class, PluginCredentialVO.class,
            PlainPluginVO.class);

    @Before
    public void register() {
        EntityMetadata.addEntities(entities);
    }

    @After
    public void unregister() {
        EntityMetadata.removeEntities(entities);
    }

    @Test
    public void aResourceWithAnEncryptedColumnIsHandledAsAResource() {
        assertTrue(EntityMetadata.isResourceWithEncryptField(SecretResourceVO.class));
    }

    @Test
    public void anEntityThatIsNoResourceIsNotThoughItHasAnEncryptedColumn() {
        assertTrue(EntityMetadata.hasEncryptField(PluginCredentialVO.class));
        assertFalse(EntityMetadata.isResourceWithEncryptField(PluginCredentialVO.class));
    }

    @Test
    public void anEntityWithoutAnEncryptedColumnIsNot() {
        assertFalse(EntityMetadata.isResourceWithEncryptField(PlainPluginVO.class));
    }
}
