package org.zstack.core.config;

import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The conversion by which a setting's validator checks a new value against the setting's type.
 */
public class TestGlobalConfigValueType {
    private final List<String> warnings = new ArrayList<>();

    @Test
    public void aStringSettingNeedsNoConversionAndWarnsNothing() {
        assertNull(GlobalConfigFacadeImpl.valueOfMethod("probe-vm-hooks", "switch", String.class, warnings::add));
        assertEquals(Collections.emptyList(), warnings);
    }

    @Test
    public void anIntegerSettingStillConvertsAndRefusesText() throws Exception {
        Method valueOf = GlobalConfigFacadeImpl.valueOfMethod("vm", "count", Integer.class, warnings::add);
        assertNotNull(valueOf);
        assertEquals(12, valueOf.invoke(Integer.class, "12"));
        try {
            valueOf.invoke(Integer.class, "twelve");
            fail("text converted to an integer");
        } catch (InvocationTargetException e) {
            assertTrue(e.getCause() instanceof NumberFormatException);
        }
        assertEquals(Collections.emptyList(), warnings);
    }

    @Test
    public void aTypeWithoutValueOfStillWarns() {
        assertNull(GlobalConfigFacadeImpl.valueOfMethod("vm", "list", List.class, warnings::add));
        assertEquals(Collections.singletonList("GlobalConfig[category:vm, name:list] specifies type[java.util.List]"
                + " which doesn't have a static valueOf() method, ignore this type"), warnings);
    }
}
