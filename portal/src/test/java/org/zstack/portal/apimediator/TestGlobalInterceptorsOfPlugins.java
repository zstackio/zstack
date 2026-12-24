package org.zstack.portal.apimediator;

import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.header.apimediator.ApiMessageInterceptor;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.header.message.APIMessage;
import org.zstack.header.zone.APIQueryZoneMsg;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.assertEquals;

public class TestGlobalInterceptorsOfPlugins {
    private final CountDownLatch rebuilding = new CountDownLatch(1);
    private final CountDownLatch goOn = new CountDownLatch(1);
    private final List<String> checked = new CopyOnWriteArrayList<>();

    private static void set(Object processor, String name, Object value) throws Exception {
        Field f = ApiMessageProcessorImpl.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(processor, value);
    }

    /** A processor of one API, whose descriptors are being rebuilt until goOn. */
    private ApiMessageProcessorImpl processor(List<GlobalApiMessageInterceptor> registered) throws Exception {
        Field unsafe = Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        // the constructor needs the running platform
        ApiMessageProcessorImpl p = (ApiMessageProcessorImpl) ((Unsafe) unsafe.get(null)).allocateInstance(ApiMessageProcessorImpl.class);
        Map<Class, ApiMessageDescriptor> descriptors = new ConcurrentHashMap<Class, ApiMessageDescriptor>() {
            @Override
            public Collection<ApiMessageDescriptor> values() {
                rebuilding.countDown();
                try {
                    goOn.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return super.values();
            }
        };
        ApiMessageDescriptor desc = new ApiMessageDescriptor();
        desc.setClazz(APIQueryZoneMsg.class);
        desc.setInterceptors(new ArrayList<>());
        descriptors.put(APIQueryZoneMsg.class, desc);
        set(p, "descriptors", descriptors);
        set(p, "registeredGlobalInterceptors", registered);
        set(p, "installedGlobalInterceptors", Collections.emptyList());
        set(p, "namedInterceptors", new ConcurrentHashMap<>(Collections.singletonMap(APIQueryZoneMsg.class, new ArrayList<>())));
        set(p, "msgInterceptorComparator", (Comparator<ApiMessageInterceptor>) (a, b) -> 0);
        return p;
    }

    @BeforeClass
    public static void scanThePlatform() {
        // the first message scans every class of the platform, which alone can take a minute on a busy machine
        new APIQueryZoneMsg();
    }

    @Test(timeout = 60000)
    public void anApiMeetsTheChecksOfAPluginAlsoWhileTheyAreBeingInstalled() throws Exception {
        List<GlobalApiMessageInterceptor> registered = new CopyOnWriteArrayList<>();
        ApiMessageProcessorImpl p = processor(registered);
        registered.add(new GlobalApiMessageInterceptor() {
            @Override
            public List<Class> getMessageClassToIntercept() {
                return null;
            }

            @Override
            public InterceptorPosition getPosition() {
                return InterceptorPosition.FRONT;
            }

            @Override
            public APIMessage intercept(APIMessage msg) {
                checked.add(msg.getId());
                return msg;
            }
        });

        ExecutorService calls = Executors.newFixedThreadPool(2);
        try {
            Future<APIMessage> first = calls.submit(() -> p.process(new APIQueryZoneMsg()));
            rebuilding.await();
            Future<APIMessage> second = calls.submit(() -> p.process(new APIQueryZoneMsg()));
            try {
                second.get(1, TimeUnit.SECONDS);
            } catch (TimeoutException waits) {
                // for the first one
            }
            goOn.countDown();
            assertEquals(new HashSet<>(Arrays.asList(first.get().getId(), second.get().getId())), new HashSet<>(checked));
        } finally {
            goOn.countDown();
            calls.shutdownNow();
        }
    }
}
