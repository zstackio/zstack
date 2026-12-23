package org.zstack.identity;

import org.zstack.core.db.Q;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.OperationFailureException;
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
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Publish definitions and message handlers together. The original platform maps stay untouched. */
final class PluginResourceQuotas {
    // for each number of a quota by amount: the caller of an API waits for it
    private static final long HOOK_BOUND_MILLIS = TimeUnit.SECONDS.toMillis(10);

    /** What a plugin counts per account: its resources, or an amount. */
    static final class Count implements QuotaDefinition {
        private final String name;
        private final long limit;
        private final Function<String, Long> used;

        Count(String name, long limit, Function<String, Long> used) {
            this.name = name;
            this.limit = limit;
            this.used = used;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public Long getDefaultValue() {
            return limit;
        }

        /** @return null once the plugin of a quota by amount is unloaded */
        @Override
        public Long getQuotaUsage(String accountUuid) {
            return used.apply(accountUuid);
        }
    }

    final Map<String, QuotaDefinition> definitions;
    final Map<Class, List<QuotaMessageHandler<? extends Message>>> handlers;
    private final Predicate<LoadedFeaturePlugin> loaded;
    private final ThreadFacade thdf;
    private final FeaturePluginHookCalls calls;

    PluginResourceQuotas(Map<String, QuotaDefinition> platform, Map<Class, List<QuotaMessageHandler<? extends Message>>> base,
                         Map<LoadedFeaturePlugin, Map<String, ResourceQuota>> plugins, Predicate<LoadedFeaturePlugin> loaded,
                         ThreadFacade thdf, FeaturePluginHookCalls calls) {
        this.loaded = loaded;
        this.thdf = thdf;
        this.calls = calls;
        definitions = new HashMap<>(platform);
        handlers = new HashMap<>();
        base.forEach((type, list) -> handlers.put(type, new ArrayList<>(list)));
        plugins.forEach((plugin, quotas) -> quotas.forEach((name, quota) -> add(plugin, name, quota)));
    }

    private void add(LoadedFeaturePlugin plugin, String name, ResourceQuota quota) {
        boolean byAmount = quota.usedByAccount != null;
        if (byAmount) {
            plugin.requireContractMinor(8, ResourceQuota.class);
        }
        String prefix = plugin.getId().replace('-', '_') + ".";
        if (!name.startsWith(prefix) || name.length() > 255 || !name.substring(prefix.length()).matches("[a-z][a-z0-9_.]*")
                || quota.defaultValue < 0 || quota.createApis.isEmpty() || !byAmount && !isOwnResource(plugin, quota.resource)) {
            throw new IllegalArgumentException("invalid plugin resource quota: " + name);
        }
        // the plugin's context has one object per quota, so this names the quota of one load of the plugin
        String key = name + "-" + System.identityHashCode(quota);
        Function<String, Long> used = byAmount
                ? account -> ask(plugin, key, "for the use of account[uuid:" + account + "]", () -> quota.usedByAccount.applyAsLong(account))
                : account -> references(quota.resource).eq(AccountResourceRefVO_.accountUuid, account).count();
        if (definitions.putIfAbsent(name, new Count(name, quota.defaultValue, used)) != null) {
            throw new IllegalArgumentException("duplicate quota: " + name);
        }
        Set<Class<?>> seen = new HashSet<>();
        for (Class<? extends APIMessage> api : quota.createApis) {
            // an amount can also limit what the platform's APIs take, never those of another plugin
            boolean known = plugin.getClasses().contains(api) && api.getClassLoader() == plugin.getClassLoader()
                    || byAmount && api.getClassLoader() == APIMessage.class.getClassLoader();
            if (!known || !APIMessage.class.isAssignableFrom(api) || Modifier.isAbstract(api.getModifiers()) || !seen.add(api)) {
                throw new IllegalArgumentException("invalid create API for " + name);
            }
            QuotaMessageHandler<? extends APIMessage> handler = !byAmount ? new QuotaMessageHandler<>(api).addCounterQuota(name)
                    : new QuotaMessageHandler<>(api).addMessageRequiredQuotaHandler(name, msg -> ask(plugin, key,
                            "for " + api.getSimpleName(), () -> quota.requested.get(api).applyAsLong(msg)));
            handlers.computeIfAbsent(api, k -> new ArrayList<>()).add(handler);
        }
        if (!byAmount) {
            handlers.computeIfAbsent(APIChangeResourceOwnerMsg.class, k -> new ArrayList<>()).add(
                    new QuotaMessageHandler<>(APIChangeResourceOwnerMsg.class)
                            .addCheckCondition(msg -> references(quota.resource).eq(AccountResourceRefVO_.resourceUuid,
                                    msg.getResourceUuid()).isExists()).addCounterQuota(name));
        }
    }

    private static boolean isOwnResource(LoadedFeaturePlugin plugin, Class<?> entity) {
        return plugin.getEntities().contains(entity) && entity.getClassLoader() == plugin.getClassLoader()
                && ResourceVO.class.isAssignableFrom(entity) && OwnedByAccount.class.isAssignableFrom(entity)
                && !Modifier.isAbstract(entity.getModifiers());
    }

    private static Q references(Class<?> entity) {
        return Q.New(AccountResourceRefVO.class)
                .eq(AccountResourceRefVO_.resourceType, entity.getSimpleName())
                .eq(AccountResourceRefVO_.concreteResourceType, entity.getName());
    }

    // null once the plugin is unloaded. A number below zero is none, and two of them add up without an overflow, which
    // would bring a call that asks for the greatest number under the limit.
    private Long ask(LoadedFeaturePlugin plugin, String key, String forWhat, LongSupplier number) {
        return calls.call(thdf, plugin.getId(), key, forWhat, () -> loaded.test(plugin), HOOK_BOUND_MILLIS,
                () -> Math.max(0, Math.min(number.getAsLong(), Long.MAX_VALUE / 2)));
    }

    /** What an account uses, for a list of quotas: null, which leaves the quota out, when its plugin fails to say it. */
    static Long usedForList(QuotaDefinition quota, String accountUuid) {
        try {
            return quota.getQuotaUsage(accountUuid);
        } catch (OperationFailureException e) {
            if (quota instanceof Count) {
                return null;
            }
            throw e;
        }
    }
}
