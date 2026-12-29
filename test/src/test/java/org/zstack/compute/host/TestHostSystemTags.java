package org.zstack.compute.host;

import featureplugin.KeptStatics;
import org.junit.Rule;
import org.junit.Test;
import org.zstack.tag.TagManagerImpl;
import org.zstack.utils.FieldUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * The host system tags, registered field by field as the management node's start registers every @TagDefinition
 * class: TagManagerImpl puts the registered tag back into the field, so a field it cannot set stops the start.
 */
public class TestHostSystemTags {
    @Rule
    public final KeptStatics platformTags = new KeptStatics(HostSystemTags.class);

    @Test
    public void everyHostTagIsRegisteredAsTheStartDoes() throws Exception {
        TagManagerImpl mgr = new TagManagerImpl();
        Method register = TagManagerImpl.class.getDeclaredMethod("registerTagField", Field.class);
        register.setAccessible(true);
        int registered = 0;
        for (Field f : FieldUtils.getAllFields(HostSystemTags.class)) {
            Object tag = register.invoke(mgr, f);
            if (tag != null) {
                assertSame(f.getName(), tag, f.get(null));
                registered++;
            }
        }
        assertTrue(registered > 0);
    }
}
