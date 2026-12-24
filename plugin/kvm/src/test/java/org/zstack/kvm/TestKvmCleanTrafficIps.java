package org.zstack.kvm;

import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.vm.VmNicInventory;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;

public class TestKvmCleanTrafficIps {
    private static void set(Class<?> type, Object target, String field, Object value) throws Exception {
        Field f = type.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    @BeforeClass
    public static void scanThePlatform() {
        // the first entity scans every class of the platform, which alone can take a minute on a busy machine
        new KVMHostVO();
    }

    @Test(timeout = 60000)
    public void anExtensionThatHangsHoldsNoVmUp() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        List<VmNicCleanTrafficIpExtensionPoint> extensions = Arrays.asList(nic -> {
            try {
                release.await();
            } catch (InterruptedException ignored) {
                // the pool is shut down at the end of the test
            }
            return Collections.singletonList("192.0.2.8");
        }, nic -> Collections.singletonList("192.0.2.9"));
        try {
            KVMHostContext context = new KVMHostContext();
            context.setBaseUrl("http://127.0.0.1:7070");
            KVMHost host = new KVMHost(new KVMHostVO(), context);
            host.factory = new KVMHostFactory();
            host.factory.cleanTrafficIpCalls = TestKvmAgentCommandPayloadAdapter.calls("VmNicCleanTrafficIpExtensionPoint");
            set(KVMHost.class, host, "thdf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                    (proxy, method, args) -> method.getName().equals("syncSubmit") ? pool.submit((Callable<?>) args[0]) : null));
            set(KVMHost.class.getSuperclass(), host, "pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{PluginRegistry.class}, (proxy, method, args) -> extensions));

            VmNicInventory nic = new VmNicInventory();
            nic.setUuid("nic1");
            List<String> ips = new ArrayList<>(Collections.singletonList("192.0.2.7"));
            host.addExtraCleanTrafficIps(nic, ips);
            assertEquals(Arrays.asList("192.0.2.7", "192.0.2.9"), ips);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
