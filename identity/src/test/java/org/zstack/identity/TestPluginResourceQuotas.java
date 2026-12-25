package org.zstack.identity;

import org.apache.commons.io.IOUtils;
import org.junit.After;
import org.junit.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.APIChangeResourceOwnerMsg;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.identity.quota.FunctionalSizeRequiredRequest;
import org.zstack.header.identity.quota.QuotaDefinition;
import org.zstack.header.identity.quota.QuotaMessageHandler;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.header.identity.rbac.RBACDescription;
import org.zstack.header.identity.rbac.RBACEntity;
import org.zstack.header.message.APIMessage;
import org.zstack.header.plugin.contract.ResourceQuota;
import org.zstack.header.vo.ResourceVO;
import org.zstack.identity.rbac.OperationTargetAPIRequestChecker;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.ToLongFunction;

import static org.junit.Assert.*;

public class TestPluginResourceQuotas {
    static class Item extends ResourceVO implements OwnedByAccount {
        private String accountUuid;
        public String getAccountUuid() { return accountUuid; }
        public void setAccountUuid(String uuid) { accountUuid = uuid; }
    }

    static class CreateItem extends APIMessage {
        long size;
    }

    public static class ItemRbac implements RBACDescription {
        @Override
        public void permissions() {
            permissionBuilder().name("item-test").adminOnlyAPIs(CreateItem.class).build();
        }

        @Override
        public void contributeToRoles() {
        }

        @Override
        public void roles() {
        }

        @Override
        public void globalReadableResources() {
        }
    }

    private final ExecutorService pool = Executors.newCachedThreadPool();

    @After
    public void tearDown() {
        pool.shutdownNow();
    }

    // a plugin's functions run on threads of the platform; errors are made without the platform's error facade
    private AccountManagerImpl manager() throws Exception {
        AccountManagerImpl manager = new AccountManagerImpl();
        Field thdf = AccountManagerImpl.class.getDeclaredField("thdf");
        thdf.setAccessible(true);
        thdf.set(manager, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> method.getName().equals("syncSubmit") ? pool.submit((Callable<?>) args[0]) : null));
        manager.quotaCalls = new FeaturePluginHookCalls("ResourceQuota") {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                return new ErrorCode("SYS.1006", "operation error", String.format(fmt, args));
            }
        };
        return manager;
    }

    private LoadedFeaturePlugin plugin(GenericApplicationContext context) {
        context.refresh();
        return new LoadedFeaturePlugin("item-test", getClass().getClassLoader(),
                Arrays.asList(Item.class, CreateItem.class), Collections.emptyMap(),
                Collections.singletonList(Item.class), context);
    }

    private static CreateItem create(long size) {
        CreateItem msg = new CreateItem();
        msg.size = size;
        return msg;
    }

    // what the platform's check asks for this call, null when it does not check the quota for it
    private static Long requested(AccountManagerImpl manager, String quota, APIMessage msg) {
        return manager.getQuotaMessageHandlerMap().getOrDefault(msg.getClass(), Collections.emptyList()).stream()
                .filter(h -> h.getFunctionalSizeRequiredRequests().stream().anyMatch(r -> r.getQuotaName().equals(quota)))
                .map(h -> asked(h, msg)).findFirst().orElse(null);
    }

    @SuppressWarnings("unchecked")
    private static Long asked(QuotaMessageHandler<?> handler, APIMessage msg) {
        return ((FunctionalSizeRequiredRequest<APIMessage>) handler.getFunctionalSizeRequiredRequests().get(0)).getFunction().call(msg);
    }

    private static int ownerChecks(AccountManagerImpl manager) {
        return manager.getQuotaMessageHandlerMap().getOrDefault(APIChangeResourceOwnerMsg.class, Collections.emptyList()).size();
    }

    @Test
    public void onlyOwnCountersArePublishedAndRemovedAfterDrain() throws Exception {
        AccountManagerImpl manager = manager();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("item_test.num",
                    new ResourceQuota(Item.class, 3, Collections.singletonList(CreateItem.class)));
            LoadedFeaturePlugin plugin = plugin(context);
            int owners = ownerChecks(manager);
            assertFalse(manager.getQuotasDefinitions().containsKey("item_test.num"));
            manager.featurePluginLoaded(plugin);
            try {
                assertEquals(Long.valueOf(3), manager.getQuotasDefinitions().get("item_test.num").getDefaultValue());
                assertEquals("item_test.num", manager.getQuotaMessageHandlerMap().get(CreateItem.class)
                        .get(0).getFixedSizeRequiredRequests().get(0).getQuotaName());
                assertEquals(owners + 1, ownerChecks(manager));
                manager.featurePluginUnloading(plugin);
                assertTrue(manager.getQuotasDefinitions().containsKey("item_test.num"));
            } finally {
                manager.featurePluginDrained(plugin);
            }
            assertFalse(manager.getQuotasDefinitions().containsKey("item_test.num"));
            assertFalse(manager.getQuotaMessageHandlerMap().containsKey(CreateItem.class));
            assertEquals(owners, ownerChecks(manager));
        }
    }

    // whether the check of the resources an API names finds the permission of CreateItem
    private static boolean permissionKnown() {
        return new OperationTargetAPIRequestChecker() {
            boolean known() {
                rbacEntity = new RBACEntity(create(1));
                try {
                    return getRBACInfo() != null;
                } catch (CloudRuntimeException none) {
                    return false;
                }
            }
        }.known();
    }

    @Test
    public void theCheckOfNamedResourcesKeepsNoApiOfAnUnloadedPlugin() throws Exception {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            LoadedFeaturePlugin plugin = plugin(context);
            assertFalse(permissionKnown());
            RBAC.PluginRbac rbac = RBAC.addContractDescriptions(plugin.getId(), Arrays.asList(ItemRbac.class, CreateItem.class),
                    plugin.getClassLoader());
            try {
                assertTrue(permissionKnown());
            } finally {
                manager().featurePluginDrained(plugin);
                RBAC.remove(rbac);
            }
            assertFalse(permissionKnown());
        }
    }

    @Test
    public void invalidApiCannotPartiallyPublishAQuota() throws Exception {
        AccountManagerImpl manager = manager();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("item_test.num",
                    new ResourceQuota(Item.class, 1, Arrays.asList(CreateItem.class, APIChangeResourceOwnerMsg.class)));
            LoadedFeaturePlugin plugin = plugin(context);
            try {
                manager.featurePluginLoaded(plugin);
                fail("foreign API");
            } catch (IllegalArgumentException expected) {
                assertFalse(manager.getQuotasDefinitions().containsKey("item_test.num"));
                assertFalse(manager.getQuotaMessageHandlerMap().containsKey(CreateItem.class));
                assertFalse(manager.getQuotaMessageHandlerMap().containsKey(APIChangeResourceOwnerMsg.class));
            } finally {
                manager.featurePluginDrained(plugin);
            }
        }
    }

    // loads a plugin with a quota by amount of its own API and hands over what the platform has then
    private void withAmount(ToLongFunction<String> used, ToLongFunction<APIMessage> requested, Checks checks) throws Exception {
        withAmount(new ResourceQuota(100, used, Collections.singletonMap(CreateItem.class, requested)), checks);
    }

    private void withAmount(ResourceQuota quota, Checks checks) throws Exception {
        AccountManagerImpl manager = manager();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("item_test.size", quota);
            LoadedFeaturePlugin plugin = plugin(context);
            try {
                manager.featurePluginLoaded(plugin);
                checks.run(manager, manager.getQuotasDefinitions().get("item_test.size"));
            } finally {
                manager.featurePluginDrained(plugin);
            }
            assertFalse(manager.getQuotasDefinitions().containsKey("item_test.size"));
            assertNull(requested(manager, "item_test.size", create(1)));
        }
    }

    private interface Checks {
        void run(AccountManagerImpl manager, QuotaDefinition size);
    }

    @Test
    public void aQuotaByAmountTakesBothNumbersFromThePlugin() throws Exception {
        withAmount(account -> account.equals("busy") ? 70 : 0, msg -> ((CreateItem) msg).size, (manager, size) -> {
            assertEquals(Long.valueOf(100), size.getDefaultValue());
            assertEquals(Long.valueOf(70), size.getQuotaUsage("busy"));
            assertEquals(Long.valueOf(0), size.getQuotaUsage("other"));
            assertEquals(Long.valueOf(40), requested(manager, "item_test.size", create(40)));
            // accounts that are older than the plugin have the default, as with a counter
            assertTrue(size instanceof PluginResourceQuotas.Count);
            // nobody knows the amount of a resource that gets another owner
            assertEquals(0, ownerChecks(manager));
        });
    }

    @Test
    public void noNumberBringsACallUnderTheLimit() throws Exception {
        withAmount(account -> account.equals("full") ? Long.MAX_VALUE : -50, msg -> ((CreateItem) msg).size, (manager, size) -> {
            assertEquals(Long.valueOf(0), size.getQuotaUsage("negative"));
            assertEquals(Long.valueOf(0), requested(manager, "item_test.size", create(-30)));
            long sum = size.getQuotaUsage("full") + requested(manager, "item_test.size", create(Long.MAX_VALUE));
            assertTrue(String.valueOf(sum), sum > size.getDefaultValue());
        });
    }

    @Test
    public void aFunctionThatFailsRefusesTheCallAndLeavesTheQuotaOutOfTheList() throws Exception {
        ToLongFunction<Object> failing = o -> {
            throw new IllegalStateException("no table");
        };
        withAmount(failing::applyAsLong, failing::applyAsLong, (manager, size) -> {
            String expected = "feature plugin[item-test] failed in ResourceQuota: java.lang.IllegalStateException: no table";
            for (Callable<?> check : Arrays.<Callable<?>>asList(() -> size.getQuotaUsage("a"),
                    () -> requested(manager, "item_test.size", create(1)))) {
                try {
                    fail("passed with " + check.call());
                } catch (OperationFailureException e) {
                    assertEquals(expected, e.getErrorCode().getDetails());
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
            assertNull(PluginResourceQuotas.usedForList(size, "a"));
        });
        // a quota of the platform still fails the list
        try {
            PluginResourceQuotas.usedForList(new QuotaDefinition() {
                @Override
                public String getName() {
                    return "vm.num";
                }

                @Override
                public Long getDefaultValue() {
                    return 1L;
                }

                @Override
                public Long getQuotaUsage(String accountUuid) {
                    throw new OperationFailureException(new ErrorCode("SYS.1006", "operation error"));
                }
            }, "a");
            fail("the failure of a platform quota is hidden");
        } catch (OperationFailureException expected) {
            assertEquals("SYS.1006", expected.getErrorCode().getCode());
        }
    }

    @Test
    public void anUnloadedPluginLimitsNothing() throws Exception {
        QuotaDefinition[] before = new QuotaDefinition[1];
        QuotaMessageHandler<?>[] handler = new QuotaMessageHandler<?>[1];
        withAmount(account -> 70, msg -> 40, (manager, size) -> {
            before[0] = size;
            handler[0] = manager.getQuotaMessageHandlerMap().get(CreateItem.class).get(0);
        });
        // a check that began before the unload holds the former definitions
        assertNull(before[0].getQuotaUsage("a"));
        assertNull(asked(handler[0], create(1)));
    }

    @Test
    public void anAmountCanLimitAnApiOfThePlatform() throws Exception {
        withAmount(new ResourceQuota(100, account -> 0, Collections.singletonMap(APIChangeResourceOwnerMsg.class, msg -> 5)),
                (manager, size) -> {
            assertEquals(1, ownerChecks(manager));
            assertEquals(Long.valueOf(5), requested(manager, "item_test.size", new APIChangeResourceOwnerMsg()));
        });
    }

    @Test
    public void anAmountCannotLimitWhatIsNoSingleApiOfThePluginOrThePlatform() throws Exception {
        String other = CreateItem.class.getName();
        Class<?> foreign = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() throws Exception {
                byte[] code = IOUtils.toByteArray(getResourceAsStream(other.replace('.', '/') + ".class"));
                return defineClass(other, code, 0, code.length);
            }
        }.define();
        for (Class<?> api : Arrays.asList(APIMessage.class, foreign)) {
            try {
                withAmount(new ResourceQuota(100, account -> 0,
                        Collections.singletonMap(api.asSubclass(APIMessage.class), msg -> 5)), (manager, size) -> { });
                fail("a quota for " + api);
            } catch (IllegalArgumentException e) {
                assertEquals("invalid create API for item_test.size", e.getMessage());
            }
        }
    }
}
