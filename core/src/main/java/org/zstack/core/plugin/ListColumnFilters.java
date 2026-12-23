package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.plugin.contract.ListColumnFilter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10004;

/** Resolve only a loaded plugin's own filter. Ordinary ZQL does not enter this path. */
public class ListColumnFilters implements FeaturePluginRuntimeExtensionPoint {
    private static final Pattern UUID = Pattern.compile("[a-f0-9]{32}");
    private static final Pattern LIST = Pattern.compile("[A-Z][A-Za-z0-9]*(\\.[A-Z][A-Za-z0-9]*)?");
    // every match becomes a literal of the list's query, which the platform keeps compiled for a while
    static final int MAX_MATCHES = 10000;
    private final Map<String, Hook> hooks = new ConcurrentHashMap<>();
    private final AtomicLong loads = new AtomicLong();
    @Autowired
    ThreadFacade thdf;
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("ListColumnFilter", FeaturePluginHookCalls.CONCURRENT_CALLS);

    private static final class Hook {
        final LoadedFeaturePlugin owner;
        final ListColumnFilter bean;
        final String key;

        Hook(LoadedFeaturePlugin owner, ListColumnFilter bean, long load) {
            this.owner = owner;
            this.bean = bean;
            this.key = owner.getId() + "-" + load;
        }
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        Map<String, ListColumnFilter> beans = plugin.getApplicationContext().getBeansOfType(ListColumnFilter.class);
        if (beans.isEmpty()) {
            return;
        }
        if (beans.size() != 1 || hooks.putIfAbsent(plugin.getId(),
                new Hook(plugin, beans.values().iterator().next(), loads.incrementAndGet())) != null) {
            throw new IllegalArgumentException("ambiguous list filter for " + plugin.getId());
        }
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        hooks.computeIfPresent(plugin.getId(), (id, hook) -> hook.owner == plugin ? null : hook);
    }

    public List<String> match(SessionInventory session, String output, Map<String, Object> params) {
        if (session == null || !AccountConstant.isAdmin(session) || !"uuids".equals(output) || params.size() != 4) {
            throw new IllegalArgumentException("unavailable list filter");
        }
        String id = argument(params, "pluginId");
        String resource = argument(params, "resource");
        String column = argument(params, "column");
        String option = argument(params, "optionUuid");
        Hook hook = hooks.get(id);
        if (hook == null || !UUID.matcher(option).matches() || !column.matches("[a-z][A-Za-z0-9]*")
                || !LIST.matcher(resource).matches()) {
            throw new IllegalArgumentException("invalid list filter");
        }
        BooleanSupplier current = () -> hooks.get(id) == hook;
        List<String> result = calls.call(thdf, id, hook.key, column, current, 10000, () -> {
            // the same matches make the same query text, whatever their order
            Set<String> ids = new TreeSet<>();
            for (String uuid : hook.bean.match(resource, column, option)) {
                if (uuid == null || !UUID.matcher(uuid).matches() || !ids.add(uuid)) {
                    throw new IllegalArgumentException("invalid list filter result");
                }
                if (ids.size() > MAX_MATCHES) {
                    break;
                }
            }
            return new ArrayList<>(ids);
        });
        if (!current.getAsBoolean() || result == null) {
            throw new IllegalStateException("list filter changed during query");
        }
        if (result.size() > MAX_MATCHES) {
            throw new OperationFailureException(calls.codedError(ORG_ZSTACK_PLUGIN_SDK_10004,
                    "the filter of feature plugin %s matches more than %s rows, choose a narrower one", id, MAX_MATCHES));
        }
        return result;
    }

    private static String argument(Map<String, Object> params, String name) {
        Object value = params.get(name);
        if (!(value instanceof String)) {
            throw new IllegalArgumentException("invalid list filter argument");
        }
        return (String) value;
    }
}
