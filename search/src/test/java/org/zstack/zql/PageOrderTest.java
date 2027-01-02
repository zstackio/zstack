package org.zstack.zql;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.db.EntityMetadata;
import org.zstack.header.search.Inventory;
import org.zstack.header.zql.ASTNode;
import org.zstack.zql.antlr4.ZQLLexer;
import org.zstack.zql.antlr4.ZQLParser;
import org.zstack.zql.ast.ZQLMetadata;
import org.zstack.zql.ast.parser.visitors.CountVisitor;
import org.zstack.zql.ast.parser.visitors.SumVisitor;
import org.zstack.zql.ast.visitors.QueryVisitor;
import org.zstack.zql.ast.visitors.result.QueryResult;

import javax.persistence.Entity;
import javax.persistence.Id;
import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;

/**
 * The order of a ZQL query that asks for a page. Rows with equal sort keys come back in any order, so two pages of one
 * list can share a row and miss another unless the entity's key completes the order.
 */
public class PageOrderTest {
    @Entity
    public static class PagedThingVO {
        @Id
        public String uuid;
        public String name;
        public long size;
    }

    @Inventory(mappingVOClass = PagedThingVO.class)
    public static class PagedThingInventory {
        public String uuid;
        public String name;
        public long size;
    }

    @Entity
    public static class HiddenKeyVO {
        @Id
        public long id;
        public String name;
    }

    // the users of the platform do not see the key
    @Inventory(mappingVOClass = HiddenKeyVO.class)
    public static class HiddenKeyInventory {
        public String name;
    }

    @Entity
    public static class PagedRefVO {
        @Id
        public String thingUuid;
        @Id
        public String otherUuid;
        public String name;
    }

    @Inventory(mappingVOClass = PagedRefVO.class)
    public static class PagedRefInventory {
        public String thingUuid;
        public String otherUuid;
        public String name;
    }

    @Entity
    public static class AuditsVO {
        @Id
        public long id;
        public long createTime;
    }

    @Inventory(mappingVOClass = AuditsVO.class)
    public static class AuditsInventory {
        public long id;
        public long createTime;
    }

    @BeforeClass
    public static void readTheEntities() throws Exception {
        for (Class<?> c : Arrays.asList(EntityMetadata.class, ZQLMetadata.class, QueryVisitor.class)) {
            Method init = c.getDeclaredMethod("staticInit");
            init.setAccessible(true);
            init.invoke(null);
        }
    }

    // the text of the database query
    private static String sql(String zql) {
        ZQLParser p = new ZQLParser(new CommonTokenStream(new ZQLLexer(CharStreams.fromString(zql))));
        boolean count = zql.startsWith("count");
        ASTNode.Query q = count ? p.count().accept(new CountVisitor()) : zql.startsWith("sum")
                ? p.sum().accept(new SumVisitor())
                : p.query().accept(new org.zstack.zql.ast.parser.visitors.QueryVisitor());
        return ((QueryResult) q.accept(new QueryVisitor(count))).sql;
    }

    private static void assertOrder(String order, String zql) {
        String sql = sql(zql);
        assertEquals(sql, order, sql.substring(sql.indexOf("ORDER BY")));
    }

    @Test
    public void theKeyCompletesTheOrderOfAPage() {
        assertEquals("SELECT PagedThingInventory FROM PagedThingVO PagedThingInventory"
                + " ORDER BY name DESC,PagedThingInventory.uuid DESC LIMIT 100 OFFSET 100",
                sql("query pagedthing order by name desc limit 100 offset 100"));
        // the first page is asked without an offset, or with a limit only
        assertOrder("ORDER BY name DESC,PagedThingInventory.uuid DESC LIMIT 100",
                "query pagedthing order by name desc limit 100");
        assertOrder("ORDER BY name ASC,PagedThingInventory.uuid ASC OFFSET 100",
                "query pagedthing.name,size order by name asc offset 100");
        // in the direction of the last requested key
        assertOrder("ORDER BY size DESC,name ASC,PagedThingInventory.uuid ASC LIMIT 100",
                "query pagedthing order by size desc, name asc limit 100");
        assertOrder("ORDER BY name DESC,HiddenKeyInventory.id DESC LIMIT 100",
                "query hiddenkey order by name desc limit 100");
    }

    @Test
    public void anOrderWithTheKeyStaysAsItIs() {
        assertOrder("ORDER BY uuid ASC LIMIT 100", "query pagedthing order by uuid asc limit 100");
        // what a REST query brings along
        assertOrder("ORDER BY name DESC,uuid ASC LIMIT 100", "query pagedthing order by name desc, uuid asc limit 100");
        assertOrder("ORDER BY PagedThingInventory.uuid DESC,name DESC LIMIT 100",
                "query pagedthing order by pagedthing.uuid desc, name desc limit 100");
    }

    @Test
    public void everyOtherQueryStaysAsItIs() {
        assertOrder("ORDER BY name DESC", "query pagedthing order by name desc");
        assertEquals("SELECT PagedThingInventory FROM PagedThingVO PagedThingInventory LIMIT 100",
                sql("query pagedthing limit 100"));
        assertOrder("ORDER BY name DESC LIMIT 100", "query distinct(pagedthing.name) order by name desc limit 100");
        assertOrder("ORDER BY name DESC LIMIT 100",
                "query pagedthing.name group by name order by name desc limit 100");
        assertOrder("ORDER BY name DESC LIMIT 100", "count pagedthing order by name desc limit 100");
        assertOrder("ORDER BY groupCount DESC LIMIT 100",
                "count pagedthing group by name order by groupCount desc limit 100");
        assertOrder("ORDER BY name DESC LIMIT 100", "sum pagedthing.size by name order by name desc limit 100");
        // no single key
        assertOrder("ORDER BY name DESC LIMIT 100", "query pagedref order by name desc limit 100");
    }

    @Test
    public void theAuditsKeepTheOrderTheirIndexServes() {
        assertOrder("ORDER BY createTime DESC LIMIT 10", "query audits order by createTime desc limit 10");
    }
}
