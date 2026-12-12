package org.zstack.resourceconfig;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.MessageSafe;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.db.*;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.AbstractService;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class ResourceConfigFacadeImpl extends AbstractService implements ResourceConfigFacade,
        FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(ResourceConfigFacadeImpl.class);

    @Autowired
    private CloudBus bus;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private EventFacade evtf;
    @Autowired
    private GlobalConfigFacade gcf;

    protected Map<String, ResourceConfig> resourceConfigs = new ConcurrentHashMap<>();
    // identities of the resource configs feature plugins loaded at runtime bound, with the class loader of the class
    // declaring each field
    final Map<String, ClassLoader> pluginLoaders = new ConcurrentHashMap<>();

    @Override
    @MessageSafe
    public void handleMessage(Message msg) {
        if (msg instanceof APIMessage) {
            handleApiMessage((APIMessage) msg);
        } else {
            handleLocalMessage(msg);
        }
    }

    private void handleLocalMessage(Message msg) {
        bus.dealWithUnknownMessage(msg);
    }

    private void handleApiMessage(APIMessage msg) {
        if (msg instanceof APIUpdateResourceConfigMsg) {
            handle((APIUpdateResourceConfigMsg) msg);
        } else if (msg instanceof APIUpdateResourceConfigsMsg) {
            handle((APIUpdateResourceConfigsMsg) msg);
        }else if (msg instanceof APIDeleteResourceConfigMsg) {
            handle((APIDeleteResourceConfigMsg) msg);
        } else if (msg instanceof APIGetResourceBindableConfigMsg) {
            handle((APIGetResourceBindableConfigMsg) msg);
        } else if (msg instanceof APIGetResourceConfigMsg) {
            handle((APIGetResourceConfigMsg) msg);
        } else if (msg instanceof APIGetResourceConfigsMsg) {
            handle((APIGetResourceConfigsMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handle(APIDeleteResourceConfigMsg msg) {
        ResourceConfig rc = getResourceConfig(msg.getIdentity());
        rc.deleteValue(msg.getResourceUuid());
        bus.publish(new APIDeleteResourceConfigEvent(msg.getId()));
    }

    private void handle(APIUpdateResourceConfigMsg msg) {
        ResourceConfig rc = getResourceConfig(msg.getIdentity());
        APIUpdateResourceConfigEvent evt = new APIUpdateResourceConfigEvent(msg.getId());

        try {
            rc.updateValue(msg.getResourceUuid(), msg.getValue());
            evt.setInventory(ResourceConfigInventory.valueOf(rc.loadConfig(msg.getResourceUuid())));
        } catch (GlobalConfigException e) {
            evt.setError(operr(ORG_ZSTACK_RESOURCECONFIG_10003, e.getMessage()));
        }

        bus.publish(evt);
    }

    private void handle(APIUpdateResourceConfigsMsg msg) {
        List<String> identities = new ArrayList<>();
        for (APIUpdateResourceConfigsMsg.ResourceConfigAO resourceConfigAO : msg.getResourceConfigs()) {
            String identity = GlobalConfig.produceIdentity(resourceConfigAO.getCategory(), resourceConfigAO.getName());
            identities.add(identity);
            ResourceConfig rc = getResourceConfig(identity);
            try {
                rc.updateValue(msg.getResourceUuid(), resourceConfigAO.getValue());
            } catch (Exception e) {
                logger.debug(String.format("updated resource config[resourceUuid:%s, category:%s, name:%s] to %s failed",
                        msg.getResourceUuid(),  resourceConfigAO.getCategory(), resourceConfigAO.getName(), resourceConfigAO.getValue()));
            } finally {
                continue;
            }
        }

        APIUpdateResourceConfigsEvent evt = new APIUpdateResourceConfigsEvent(msg.getId());
        evt.setInventories(batchUpdateInventories(identities, msg.getResourceUuid()));

        bus.publish(evt);
    }

    /**
     * The inventories the batch update event answers, one per config updated. Each answers the effective configs and
     * the value — the mark for a secret setting (read from the row), and, when a resource has no effective config of
     * its own, the masking fallback ({@link #fallbackValue}: the mark or the empty string for a secret setting, never
     * the clear global value). An ordinary setting answers its real value, as before.
     */
    List<ResourceConfigStruct> batchUpdateInventories(List<String> identities, String resourceUuid) {
        List<ResourceConfigStruct> inventories = new ArrayList<>();
        for (String identity : identities) {
            ResourceConfig rc = getResourceConfig(identity);
            List<ResourceConfigInventory> configs = rc.getEffectiveResourceConfigs(resourceUuid);
            ResourceConfigStruct struct = new ResourceConfigStruct();
            struct.setEffectiveConfigs(configs);
            struct.setName(rc.globalConfig.getName());
            struct.setValue(configs.isEmpty() ? fallbackValue(rc) : configs.get(0).getValue());

            inventories.add(struct);
        }
        return inventories;
    }

    private void handle(APIGetResourceBindableConfigMsg msg) {
        APIGetResourceBindableConfigReply reply = new APIGetResourceBindableConfigReply();
        List<APIGetResourceBindableConfigReply.ResourceBindableConfigStruct> results = new ArrayList<>();
        if (msg.getCategory() == null) {
            results.addAll(APIGetResourceBindableConfigReply.ResourceBindableConfigStruct.valueOf(resourceConfigs.values()));
        } else {
            List<String> ids = resourceConfigs.keySet().stream().filter(it -> it.startsWith(msg.getCategory() + ".")).collect(Collectors.toList());
            ids.forEach(id -> results.add(APIGetResourceBindableConfigReply.ResourceBindableConfigStruct.valueOf(resourceConfigs.get(id))));
        }

        reply.setBindableConfigs(results);
        bus.reply(msg, reply);
    }

    private void handle(APIGetResourceConfigsMsg msg) {
        APIGetResourceConfigsReply reply = new APIGetResourceConfigsReply();
        List<String> identities = new ArrayList<>(msg.getNames().stream().map(msg::getIdentity).collect(Collectors.toList()));

        reply.setConfigs(new ArrayList<>());
        for (String identity : identities) {
            ResourceConfig rc = getResourceConfig(identity);
            List<ResourceConfigInventory> configs = rc.getEffectiveResourceConfigs(msg.getResourceUuid());
            ResourceConfigStruct struct = new ResourceConfigStruct();
            struct.setEffectiveConfigs(configs);
            struct.setName(rc.globalConfig.getName());
            struct.setValue(configs.isEmpty() ? fallbackValue(rc) : configs.get(0).getValue());

            reply.getConfigs().add(struct);
        }

        bus.reply(msg, reply);

    }

    private void handle(APIGetResourceConfigMsg msg) {
        ResourceConfig rc = getResourceConfig(msg.getIdentity());
        APIGetResourceConfigReply reply = new APIGetResourceConfigReply();
        List<ResourceConfigInventory> configs = rc.getEffectiveResourceConfigs(msg.getResourceUuid());
        reply.setEffectiveConfigs(configs);
        reply.setValue(configs.isEmpty() ? fallbackValue(rc) : configs.get(0).getValue());
        bus.reply(msg, reply);
    }

    /**
     * The get answer's value when a resource has none of its own and falls back to the global value. For an ordinary
     * setting this is the clear global value, as before. For a secret setting it is the mark when a global value is
     * set, and the empty string when not — never the clear global value, which would otherwise leak here (the effective
     * configs already answer the mark, read from the row).
     */
    static String fallbackValue(ResourceConfig rc) {
        if (rc.globalConfig.isSecret()) {
            String global = rc.globalConfig.value();
            return global == null || global.isEmpty() ? "" : GlobalConfig.SECRET_MARK;
        }
        return rc.defaultValue(String.class);
    }

    @Override
    public String getId() {
        return bus.makeLocalServiceId(SERVICE_ID);
    }

    @Override
    public boolean start() {
        BeanUtils.reflections.getFieldsAnnotatedWith(BindResourceConfig.class).forEach(field -> {
            try {
                buildResourceConfig(field);
            } catch (Exception e) {
                throw new CloudRuntimeException(e);
            }
        });

        initResourceConfig();
        return true;
    }

    @Override
    public boolean stop() {
        return true;
    }

    @Override
    public ResourceConfig getResourceConfig(String identity) {
        return resourceConfigs.get(identity);
    }

    @Override
    public <T> T getResourceConfigValue(GlobalConfig gc, String resourceUuid, Class<T> clz) {
        ResourceConfig rc = resourceConfigs.get(gc.getIdentity());
        if (rc == null) {
            logger.debug(String.format("resource[uuid:%s] is not bound to global config[category:%s, name:%s], use global config instead", resourceUuid, gc.getCategory(), gc.getName()));
            return gc.value(clz);
        }

        return rc.getResourceConfigValue(resourceUuid, clz);
    }

    @Override
    public <T> Map<String, T> getResourceConfigValues(GlobalConfig gc, List<String> resourceUuids, Class<T> clz) {
        ResourceConfig rc = resourceConfigs.get(gc.getIdentity());
        if (rc == null) {
            logger.debug(String.format("resource is not bound to global config[category:%s, name:%s], " +
                    "use global config instead", gc.getCategory(), gc.getName()));

            Map<String, T> result = new HashMap<>();
            resourceUuids.forEach(resourceUuid -> result.put(resourceUuid, gc.value(clz)));
            return result;
        }

        return rc.getResourceConfigValues(resourceUuids, clz);
    }

    public <T> Map<String, T> getResourceConfigValueByResourceUuids(GlobalConfig gc, List<String> resourceUuids, Class<T> clz) {
        Map<String, T> resourceConfigMap = new HashMap<>();

        resourceUuids.forEach(uuid -> {
            ResourceConfig rc = resourceConfigs.get(gc.getIdentity());
            if (rc == null) {
                logger.debug(String.format("resource[uuid:%s] is not bound to global config[category:%s, name:%s], " +
                        "use global config instead", uuid, gc.getCategory(), gc.getName()));
                resourceConfigMap.put(uuid, gc.value(clz));
                return;
            }
            resourceConfigMap.put(uuid, rc.getResourceConfigValue(uuid, clz));
        });

        return resourceConfigMap;
    }

    protected void buildResourceConfig(Field field) throws Exception {
        ResourceConfig rc = newResourceConfig(field);
        resourceConfigs.putIfAbsent(rc.globalConfig.getIdentity(), rc);
    }

    ResourceConfig newResourceConfig(Field field) throws Exception {
        BindResourceConfig at = field.getAnnotation(BindResourceConfig.class);
        GlobalConfig gc = (GlobalConfig) field.get(null);
        return ResourceConfig.valueOf(gc, at);
    }

    /**
     * Binds the resource configs the static fields of a feature plugin loaded at runtime declare. Their global
     * configs were added before (GlobalConfigFacadeImpl, a runtime extension of a higher order). Binds none of them
     * when one of them is not a global config, its identity is bound already (by the platform or another plugin) or
     * it is not one of the plugin's own configs (those GlobalConfigFacadeImpl added for it).
     */
    synchronized void bind(String pluginId, List<Field> fields) {
        List<String> identities = new ArrayList<>();
        Set<String> declared = fields.isEmpty() ? Collections.emptySet()
                : ((GlobalConfigFacadeImpl) gcf).getPluginConfigs(pluginId);
        for (Field field : fields) {
            GlobalConfig gc;
            try {
                field.setAccessible(true);
                gc = (GlobalConfig) field.get(null);
            } catch (Throwable t) {
                throw new CloudRuntimeException(String.format("feature plugin %s declares the resource config %s.%s,"
                        + " which is not a static global config: %s", pluginId, field.getDeclaringClass().getName(),
                        field.getName(), t), t);
            }
            if (gc == null) {
                throw new CloudRuntimeException(String.format("feature plugin %s declares the resource config %s.%s,"
                        + " which is null", pluginId, field.getDeclaringClass().getName(), field.getName()));
            }
            if (resourceConfigs.containsKey(gc.getIdentity()) || identities.contains(gc.getIdentity())) {
                throw new CloudRuntimeException(String.format("resource config %s of feature plugin %s is bound already",
                        gc.getIdentity(), pluginId));
            }
            // the uninstall removes the per-resource values of the plugin's own configs only
            if (!declared.contains(gc.getIdentity())) {
                throw new CloudRuntimeException(String.format("feature plugin %s binds the global config[category:%s,"
                        + " name:%s] as a resource config, but does not declare it", pluginId, gc.getCategory(),
                        gc.getName()));
            }
            identities.add(gc.getIdentity());
        }

        // a config shows in the map only once it is wired and initialized; one whose init fails takes back its
        // callbacks at once, and what is bound before it is unbound when the loader undoes the load
        for (int i = 0; i < fields.size(); i++) {
            String identity = identities.get(i);
            ResourceConfig config = null;
            try {
                config = newResourceConfig(fields.get(i));
                config.wire(dbf, evtf);
                config.init();
            } catch (Throwable t) {
                if (config != null) {
                    config.uninstall();
                }
                throw new CloudRuntimeException(String.format("cannot bind resource config %s of feature plugin %s: %s",
                        identity, pluginId, t), t);
            }
            pluginLoaders.put(identity, fields.get(i).getDeclaringClass().getClassLoader());
            resourceConfigs.put(identity, config);
        }
    }

    /**
     * Unbinds the resource configs bound by fields of classes the loader defined: the APIs then refuse their
     * identities, and the callbacks they installed are taken back.
     */
    synchronized void unbind(ClassLoader loader) {
        pluginLoaders.entrySet().removeIf(e -> {
            if (e.getValue() != loader) {
                return false;
            }
            ResourceConfig config = resourceConfigs.remove(e.getKey());
            if (config != null) {
                config.uninstall();
            }
            return true;
        });
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> c : plugin.getClasses()) {
            try {
                Arrays.stream(c.getDeclaredFields()).filter(f -> f.isAnnotationPresent(BindResourceConfig.class))
                        .forEach(fields::add);
            } catch (Throwable t) {
                throw new CloudRuntimeException(String.format("cannot read the fields of %s of feature plugin %s: %s",
                        c.getName(), plugin.getId(), t), t);
            }
        }
        bind(plugin.getId(), fields);
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        unbind(plugin.getClassLoader());
    }

    private void initResourceConfig() {
        resourceConfigs.values().forEach(config -> {
            config.wire(dbf, evtf);
            config.init();
        });
    }
}
