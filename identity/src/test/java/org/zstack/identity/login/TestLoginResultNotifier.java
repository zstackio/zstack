package org.zstack.identity.login;

import org.junit.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.core.plugin.FeaturePluginNotifier;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.identity.login.LoginContext;
import org.zstack.header.plugin.contract.LoginResultHook;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TestLoginResultNotifier {
    @Test
    public void snapshotSuccessfulIdentityAndSkipValidationAndUnloadedCallbacks() throws Exception {
        List<ChainTask> queued = new ArrayList<>();
        List<String> results = new ArrayList<>();
        LoginResultNotifier notifier = new LoginResultNotifier();
        Field field = FeaturePluginNotifier.class.getDeclaredField("thdf");
        field.setAccessible(true);
        field.set(notifier, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (p, method, args) -> {
                    if ("chainSubmit".equals(method.getName())) {
                        queued.add((ChainTask) args[0]);
                    }
                    return null;
                }));
        LoginContext context = new LoginContext();
        context.setLoginBackendType("account");
        SessionInventory session = new SessionInventory();
        session.setAccountUuid("a");
        session.setUserUuid("u");
        notifier.completed(context, true, session);
        assertTrue(queued.isEmpty());

        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("listener", (LoginResultHook) (backend, success, account, user) ->
                    results.add(backend + " " + success + " " + account + " " + user));
            ctx.refresh();
            LoadedFeaturePlugin owner = new LoadedFeaturePlugin("test", getClass().getClassLoader(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), ctx);
            notifier.featurePluginLoaded(owner);
            context.setValidateOnly(true);
            notifier.completed(context, true, session);
            notifier.completed(context, false, null);
            assertTrue(queued.isEmpty());
            context.setValidateOnly(false);
            notifier.completed(context, true, session);
            notifier.completed(context, false, session);
            session.setUserUuid("other");
            context.setLoginBackendType("other");
            assertTrue(results.isEmpty());
            assertEquals(2, queued.size());
            queued.remove(0).run(() -> {});
            queued.remove(0).run(() -> {});
            assertEquals(Arrays.asList("account true a u", "account false null null"), results);

            notifier.completed(context, true, session);
            notifier.featurePluginUnloading(owner);
            queued.remove(0).run(() -> {});
            notifier.completed(context, true, session);
            assertTrue(queued.isEmpty());
            assertEquals(2, results.size());
        }
    }
}
