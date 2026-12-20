package org.zstack.identity;

import org.zstack.core.db.Q;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.identity.APIChangeResourceOwnerMsg;
import org.zstack.header.identity.AccountResourceRefVO;
import org.zstack.header.identity.AccountResourceRefVO_;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.identity.quota.QuotaDefinition;
import org.zstack.header.identity.quota.QuotaMessageHandler;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.plugin.contract.ResourceQuota;
import org.zstack.header.vo.ResourceVO;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Publish definitions and message handlers together. The original platform maps stay untouched. */
final class PluginResourceQuotas {
    static final class Count implements QuotaDefinition {
        private final String name;
        private final String resource;
        private final String concrete;
        private final long limit;

        Count(String name, ResourceQuota quota) {
            this.name = name;
            resource = quota.resource.getSimpleName();
            concrete = quota.resource.getName();
            limit = quota.defaultValue;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public Long getDefaultValue() {
            return limit;
        }

        private Q references() {
            return Q.New(AccountResourceRefVO.class)
                    .eq(AccountResourceRefVO_.resourceType, resource)
                    .eq(AccountResourceRefVO_.concreteResourceType, concrete);
        }

        @Override
        public Long getQuotaUsage(String accountUuid) {
            return references().eq(AccountResourceRefVO_.accountUuid, accountUuid).count();
        }
    }

    final Map<String, QuotaDefinition> definitions;
    final Map<Class, List<QuotaMessageHandler<? extends Message>>> handlers;

    PluginResourceQuotas(Map<String, QuotaDefinition> platform, Map<Class, List<QuotaMessageHandler<? extends Message>>> base,
                         Map<LoadedFeaturePlugin, Map<String, ResourceQuota>> plugins) {
        definitions = new HashMap<>(platform);
        handlers = new HashMap<>();
        base.forEach((type, list) -> handlers.put(type, new ArrayList<>(list)));
        plugins.forEach((plugin, quotas) -> quotas.forEach((name, quota) -> add(plugin, name, quota)));
    }

    private void add(LoadedFeaturePlugin plugin, String name, ResourceQuota quota) {
        Class<?> entity = quota.resource;
        String prefix = plugin.getId().replace('-', '_') + ".";
        if (!name.startsWith(prefix) || name.length() > 255 || !name.substring(prefix.length()).matches("[a-z][a-z0-9_.]*")
                || quota.defaultValue < 0 || quota.createApis.isEmpty() || !plugin.getEntities().contains(entity)
                || entity.getClassLoader() != plugin.getClassLoader() || !ResourceVO.class.isAssignableFrom(entity)
                || !OwnedByAccount.class.isAssignableFrom(entity) || Modifier.isAbstract(entity.getModifiers())) {
            throw new IllegalArgumentException("invalid plugin resource quota: " + name);
        }
        Count count = new Count(name, quota);
        if (definitions.putIfAbsent(name, count) != null) {
            throw new IllegalArgumentException("duplicate quota: " + name);
        }
        Set<Class<?>> seen = new HashSet<>();
        for (Class<? extends APIMessage> api : quota.createApis) {
            if (!plugin.getClasses().contains(api) || api.getClassLoader() != plugin.getClassLoader()
                    || !APIMessage.class.isAssignableFrom(api) || Modifier.isAbstract(api.getModifiers()) || !seen.add(api)) {
                throw new IllegalArgumentException("invalid create API for " + name);
            }
            handlers.computeIfAbsent(api, k -> new ArrayList<>()).add(new QuotaMessageHandler<>(api).addCounterQuota(name));
        }
        handlers.computeIfAbsent(APIChangeResourceOwnerMsg.class, k -> new ArrayList<>()).add(
                new QuotaMessageHandler<>(APIChangeResourceOwnerMsg.class)
                        .addCheckCondition(msg -> count.references().eq(AccountResourceRefVO_.resourceUuid,
                                msg.getResourceUuid()).isExists()).addCounterQuota(name));
    }
}
