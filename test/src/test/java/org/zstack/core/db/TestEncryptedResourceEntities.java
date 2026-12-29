package org.zstack.core.db;

import featureplugin.EncryptedResourceFixtures.*;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collection;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Which saved entity EncryptColumnAspect hands to the extensions of a resource's encrypted column after a persist
 * and a merge: a resource with an encrypted column only.
 */
public class TestEncryptedResourceEntities {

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
