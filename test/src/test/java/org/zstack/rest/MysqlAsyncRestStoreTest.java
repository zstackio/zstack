package org.zstack.rest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.header.message.APIEvent;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Results of the asynchronous APIs of feature plugins, which can be unloaded while the store lives on. */
public class MysqlAsyncRestStoreTest {
    private MysqlAsyncRestStore store;
    private final AsyncRestVO job = new AsyncRestVO();
    private final boolean unitTestOn = CoreGlobalProperty.UNIT_TEST_ON;
    private final int maxCached = RestGlobalProperty.MAX_CACHED_API_RESULTS;

    public static class Event extends APIEvent {
        public Event() {
            super("job");
        }
    }

    @Before
    public void setUp() throws Exception {
        CoreGlobalProperty.UNIT_TEST_ON = false; // nothing is cached otherwise
        RestGlobalProperty.MAX_CACHED_API_RESULTS = 2; // 0 until a test has started the platform
        store = new MysqlAsyncRestStore();
        ResourceDestinationMaker ring = mock(ResourceDestinationMaker.class);
        when(ring.isManagedByUs("job")).thenReturn(true);
        DatabaseFacade dbf = mock(DatabaseFacade.class);
        when(dbf.findByUuid("job", AsyncRestVO.class)).thenReturn(job);
        field("destinationMaker").set(store, ring);
        field("dbf").set(store, dbf);
        job.setRequestData(new RequestData().toJson());
    }

    @After
    public void tearDown() {
        CoreGlobalProperty.UNIT_TEST_ON = unitTestOn;
        RestGlobalProperty.MAX_CACHED_API_RESULTS = maxCached;
    }

    private static Field field(String name) throws Exception {
        Field field = MysqlAsyncRestStore.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private int cached() throws Exception {
        return ((Map<?, ?>) field("results").get(store)).size();
    }

    @Test
    public void onlyResultsOfThePlatformAreCached() throws Exception {
        URL classes = Event.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader plugin = new URLClassLoader(new URL[]{classes}, Event.class.getClassLoader()) {
            @Override
            public Class<?> loadClass(String name) throws ClassNotFoundException {
                return name.equals(Event.class.getName()) ? findClass(name) : super.loadClass(name);
            }
        }) {
            APIEvent event = (APIEvent) plugin.loadClass(Event.class.getName()).newInstance();
            assertNotSame(Event.class, event.getClass());
            store.complete(event);
        }
        assertEquals("it would keep the class loader of the plugin", 0, cached());
        assertNotNull("it is in the database", job.getResult());

        store.complete(new Event());
        assertEquals(1, cached());
    }

    @Test
    public void aResultWhosePluginIsGoneIsExpired() {
        job.setState(AsyncRestState.done);
        job.setResult(ApiEventResult.toJson(new Event()).replace(Event.class.getName(), "org.gone.Event"));
        assertEquals(AsyncRestState.expired, store.query("job").getState());
    }
}
