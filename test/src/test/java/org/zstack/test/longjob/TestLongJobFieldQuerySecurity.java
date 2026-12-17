package org.zstack.test.longjob;

import org.junit.Test;
import org.zstack.header.longjob.APIQueryLongJobMsg;
import org.zstack.header.longjob.LongJobInventory;
import org.zstack.header.longjob.LongJobVO;
import org.zstack.query.MysqlQueryBuilderImpl3;

import javax.persistence.Tuple;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TestLongJobFieldQuerySecurity {
    private static final String RAW = "{\"session\":{\"uuid\":\"fixture-field-session\"},\"name\":\"download\"}";

    private Object field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private void set(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private LongJobInventory project(String... values) throws Exception {
        MysqlQueryBuilderImpl3 builder = new MysqlQueryBuilderImpl3();
        ((Map) field(builder, "metaModelClasses")).put(LongJobVO.class,
                Class.forName("org.zstack.header.longjob.LongJobVO_"));
        Class<?> infoClass = Class.forName(MysqlQueryBuilderImpl3.class.getName() + "$EntityInfo");
        Constructor<?> infoConstructor = infoClass.getDeclaredConstructor(MysqlQueryBuilderImpl3.class, Class.class);
        infoConstructor.setAccessible(true);
        Object info = infoConstructor.newInstance(builder, LongJobInventory.class);
        ((Map) field(builder, "entityInfos")).put(LongJobInventory.class, info);

        Class<?> contextClass = Class.forName(MysqlQueryBuilderImpl3.class.getName() + "$QueryContext");
        Constructor<?> contextConstructor = contextClass.getDeclaredConstructor(MysqlQueryBuilderImpl3.class);
        contextConstructor.setAccessible(true);
        Object context = contextConstructor.newInstance(builder);
        APIQueryLongJobMsg msg = new APIQueryLongJobMsg();
        msg.setFields(Arrays.asList("jobData", "name"));
        set(context, "msg", msg);
        set(context, "inventoryClass", LongJobInventory.class);
        Tuple tuple = (Tuple) Proxy.newProxyInstance(Tuple.class.getClassLoader(), new Class<?>[] {Tuple.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("get") && args[0] instanceof Integer) {
                        return values[(Integer) args[0]];
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        Method convert = contextClass.getDeclaredMethod("convertFieldsTOPartialInventories", List.class);
        convert.setAccessible(true);
        return (LongJobInventory) ((List<?>) convert.invoke(context, Collections.singletonList(tuple))).get(0);
    }

    @Test
    public void fieldQueryDoesNotBypassThePublicCredentialBoundary() throws Exception {
        LongJobInventory inv = project(RAW, "download");
        assertFalse(inv.getJobData().contains("fixture-field-session"));
        assertTrue(inv.getJobData().contains("download"));
        assertEquals("download", inv.getName());
    }

    @Test
    public void fieldQueryPreservesNullAndUnrelatedBusinessText() throws Exception {
        LongJobInventory inv = project(null, RAW);
        assertNull(inv.getJobData());
        assertEquals(RAW, inv.getName());
    }
}
