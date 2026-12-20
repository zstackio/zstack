package org.zstack.identity;

import org.junit.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.identity.APIChangeResourceOwnerMsg;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.message.APIMessage;
import org.zstack.header.plugin.contract.ResourceQuota;
import org.zstack.header.vo.ResourceVO;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class TestPluginResourceQuotas {
    static class Item extends ResourceVO implements OwnedByAccount {
        private String accountUuid;
        public String getAccountUuid() { return accountUuid; }
        public void setAccountUuid(String uuid) { accountUuid = uuid; }
    }

    static class CreateItem extends APIMessage {}

    private LoadedFeaturePlugin plugin(GenericApplicationContext context) {
        context.refresh();
        return new LoadedFeaturePlugin("item-test", getClass().getClassLoader(),
                Arrays.asList(Item.class, CreateItem.class), Collections.emptyMap(),
                Collections.singletonList(Item.class), context);
    }

    @Test
    public void onlyOwnCountersArePublishedAndRemovedAfterDrain() {
        AccountManagerImpl manager = new AccountManagerImpl();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("item_test.num",
                    new ResourceQuota(Item.class, 3, Collections.singletonList(CreateItem.class)));
            LoadedFeaturePlugin plugin = plugin(context);
            int owners = manager.getQuotaMessageHandlerMap().getOrDefault(APIChangeResourceOwnerMsg.class,
                    Collections.emptyList()).size();
            assertFalse(manager.getQuotasDefinitions().containsKey("item_test.num"));
            manager.featurePluginLoaded(plugin);
            try {
                assertEquals(Long.valueOf(3), manager.getQuotasDefinitions().get("item_test.num").getDefaultValue());
                assertEquals("item_test.num", manager.getQuotaMessageHandlerMap().get(CreateItem.class)
                        .get(0).getFixedSizeRequiredRequests().get(0).getQuotaName());
                assertEquals(owners + 1, manager.getQuotaMessageHandlerMap().get(APIChangeResourceOwnerMsg.class).size());
                manager.featurePluginUnloading(plugin);
                assertTrue(manager.getQuotasDefinitions().containsKey("item_test.num"));
            } finally {
                manager.featurePluginDrained(plugin);
            }
            assertFalse(manager.getQuotasDefinitions().containsKey("item_test.num"));
            assertFalse(manager.getQuotaMessageHandlerMap().containsKey(CreateItem.class));
            assertEquals(owners, manager.getQuotaMessageHandlerMap().getOrDefault(APIChangeResourceOwnerMsg.class,
                    Collections.emptyList()).size());
        }
    }

    @Test
    public void invalidApiCannotPartiallyPublishAQuota() {
        AccountManagerImpl manager = new AccountManagerImpl();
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
}
