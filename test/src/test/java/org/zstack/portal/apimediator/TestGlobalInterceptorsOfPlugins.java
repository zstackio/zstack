package org.zstack.portal.apimediator;

import featureplugin.KeptStatics;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.ApiMessageInterceptor;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.message.APIMessage;
import org.zstack.header.zone.APIQueryZoneMsg;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class TestGlobalInterceptorsOfPlugins {
    @ClassRule
    public static final KeptStatics STATICS = new KeptStatics(FeaturePluginHookCalls.class, FeaturePlugins.class);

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

    private static void setPlugins(Map<String, ClassLoader> loaded) throws Exception {
        Method m = FeaturePlugins.class.getDeclaredMethod("setClassLoaders", Map.class);
        m.setAccessible(true);
        m.invoke(null, loaded);
    }

    @Test(timeout = 60000)
    public void aCheckOfAPluginThatHangsHoldsAnApiNotLongerThanItsBound() throws Exception {
        CountDownLatch hangs = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        CountDownLatch alarmed = new CountDownLatch(1);
        ApiMessageInterceptionException refusal = new ApiMessageInterceptionException(new ErrorCode("c", "refused", "refused"));
        ApiMessageInterceptor check = msg -> {
            String asked = msg.getSystemTags().get(0);
            msg.getSystemTags().add("changed");
            if (asked.equals("refuse")) {
                throw refusal;
            }
            if (asked.equals("hang")) {
                try {
                    hangs.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                msg.getSystemTags().add("changed late");
                ended.countDown();
            }
            return msg;
        };
        goOn.countDown();
        List<GlobalApiMessageInterceptor> none = Collections.emptyList();
        ApiMessageProcessorImpl p = processor(none);
        ApiMessageInterceptor next = msg -> {
            checked.add(msg.getId());
            return msg;
        };
        p.getApiMessageDescriptor(new APIQueryZoneMsg()).setInterceptors(Arrays.asList(check, next));
        ExecutorService calls = Executors.newCachedThreadPool();
        set(p, "thdf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> calls.submit((Callable<?>) args[0])));
        p.pluginBoundMillis = 300;
        p.pluginCalls = new FeaturePluginHookCalls("GlobalApiMessageInterceptor") {
            @Override
            protected void fire(String pluginId) {
                assertEquals("interceptor-probe", pluginId);
                alarmed.countDown();
            }
        };
        setPlugins(Collections.singletonMap("interceptor-probe", getClass().getClassLoader()));
        try {
            APIMessage changed = asked("change");
            assertSame(changed, p.process(changed));
            assertEquals(Arrays.asList("change", "changed"), changed.getSystemTags());

            try {
                p.process(asked("refuse"));
                throw new AssertionError("not refused");
            } catch (ApiMessageInterceptionException e) {
                assertSame(refusal, e);
            }

            APIMessage hanging = asked("hang");
            APIMessage goesOn = p.process(hanging);
            assertEquals(hanging.getId(), goesOn.getId());
            assertEquals("the next check is asked", hanging.getId(), checked.get(checked.size() - 1));
            assertTrue(alarmed.await(10, TimeUnit.SECONDS));
            hangs.countDown();
            ended.await();
            assertEquals(Arrays.asList("hang", "changed", "changed late"), hanging.getSystemTags());
            assertEquals(Collections.singletonList("hang"), goesOn.getSystemTags());
        } finally {
            hangs.countDown();
            setPlugins(Collections.emptyMap());
            calls.shutdownNow();
        }
    }

    private static APIMessage asked(String tag) {
        APIMessage msg = new APIQueryZoneMsg();
        msg.setSystemTags(new ArrayList<>(Collections.singletonList(tag)));
        return msg;
    }
}
