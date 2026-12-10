package org.zstack.test.longjob;

import org.junit.Test;
import org.zstack.header.longjob.LongJobInventory;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.zql.ZQL;
import org.zstack.zql.ast.ZQLMetadata;
import org.zstack.zql.ast.visitors.result.QueryResult;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class TestLongJobSumSecurity {
    private static final String RAW = "{\"session\":{\"uuid\":\"fixture-sum-session\"},\"name\":\"download\"}";

    private ZQL query(Class<?> inventoryClass, String... fields) throws Exception {
        QueryResult result = new QueryResult();
        result.targetFieldNames = Arrays.asList(fields);
        result.inventoryMetadata = new ZQLMetadata.InventoryMetadata();
        result.inventoryMetadata.selfInventoryClass = inventoryClass;
        ZQL zql = new ZQL();
        Field astResult = ZQL.class.getDeclaredField("astResult");
        astResult.setAccessible(true);
        astResult.set(zql, result);
        return zql;
    }

    private List<?> sum(Class<?> inventoryClass, String groupByField, Object[] row) throws Exception {
        ZQL zql = query(inventoryClass, "executeTime");
        Method mapping = ZQL.class.getDeclaredMethod("toPublicSumRow", Object.class, String.class);
        mapping.setAccessible(true);
        return (List<?>) mapping.invoke(zql, row, groupByField);
    }

    @Test
    public void sumByJobDataFiltersCredentialsWithoutChangingTotalsOrInternalRows() throws Exception {
        Object[] row = {RAW, 4L, 7L};
        List<?> mapped = sum(LongJobInventory.class, "jobData", row);
        assertEquals(3, mapped.size());
        assertFalse(mapped.get(0).toString().contains("fixture-sum-session"));
        assertTrue(mapped.get(0).toString().contains("download"));
        assertEquals(4L, mapped.get(1));
        assertEquals(7L, mapped.get(2));
        assertEquals("public mapping must preserve the source row", RAW, row[0]);
    }

    @Test
    public void unrelatedInventoriesAndOrdinaryGroupingKeepTheLegacyArrayContract() throws Exception {
        Object[] row = {RAW, 4L};
        assertEquals(Arrays.asList(row), sum(VmInstanceInventory.class, "jobData", row));
        assertEquals(Arrays.asList(row), sum(LongJobInventory.class, "name", row));
        assertEquals(Arrays.asList(null, 0L), sum(LongJobInventory.class, "jobData", new Object[] {null, 0L}));
    }

    @Test
    public void zqlScalarAndCountGroupProjectionUseTheInventorySetter() throws Exception {
        ZQL zql = query(LongJobInventory.class, "jobData");
        Method mapping = ZQL.class.getDeclaredMethod("entityVOtoInventory", Object.class);
        mapping.setAccessible(true);
        for (Object row : new Object[] {RAW, new Object[] {RAW, 4L}}) {
            LongJobInventory inv = (LongJobInventory) mapping.invoke(zql, row);
            assertFalse(inv.getJobData().contains("fixture-sum-session"));
            assertTrue(inv.getJobData().contains("download"));
        }
    }
}
