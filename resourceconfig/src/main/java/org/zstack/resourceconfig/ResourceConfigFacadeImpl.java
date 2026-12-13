package org.zstack.resourceconfig;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.MessageSafe;
import org.zstack.core.config.APIUpdateGlobalConfigMsg;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.config.GlobalConfigVO;
import org.zstack.core.config.PluginSecretConfigVO;
import org.zstack.core.config.PluginSecretConfigVO_;
import org.zstack.core.db.*;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.AbstractService;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import javax.persistence.LockModeType;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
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
        if (rc == null) {
            // a setting with no loaded definition the interceptor let through (deletesWithoutDefinition)
            deleteWithoutDefinition(msg.getCategory(), msg.getName(), msg.getResourceUuid());
        } else {
            rc.deleteValue(msg.getResourceUuid());
        }
        bus.publish(new APIDeleteResourceConfigEvent(msg.getId()));
    }

    private void handle(APIUpdateResourceConfigMsg msg) {
        ResourceConfig rc = getResourceConfig(msg.getIdentity());
        APIUpdateResourceConfigEvent evt = new APIUpdateResourceConfigEvent(msg.getId());

        try {
            rc.updateValue(msg.getResourceUuid(), msg.getValue());
            // no row after an empty secret value, which deletes the resource's value
            ResourceConfigVO vo = rc.loadConfig(msg.getResourceUuid());
            evt.setInventory(vo == null ? null : ResourceConfigInventory.valueOf(vo));
        } catch (GlobalConfigException e) {
            evt.setError(operr(ORG_ZSTACK_RESOURCECONFIG_10003, e.getMessage()));
        }

        bus.publish(evt);
    }

    private void handle(APIUpdateResourceConfigsMsg msg) {
        List<String> identities = updateEach(msg);

        APIUpdateResourceConfigsEvent evt = new APIUpdateResourceConfigsEvent(msg.getId());
        evt.setInventories(batchUpdateInventories(identities, msg.getResourceUuid()));

        bus.publish(evt);
    }

    // updates each item of a batch, an item that fails being logged and skipped; answers the identities of the items
    List<String> updateEach(APIUpdateResourceConfigsMsg msg) {
        List<String> identities = new ArrayList<>();
        for (APIUpdateResourceConfigsMsg.ResourceConfigAO resourceConfigAO : msg.getResourceConfigs()) {
            String identity = GlobalConfig.produceIdentity(resourceConfigAO.getCategory(), resourceConfigAO.getName());
            identities.add(identity);
            ResourceConfig rc = getResourceConfig(identity);
            try {
                rc.updateValue(msg.getResourceUuid(), resourceConfigAO.getValue());
            } catch (Exception e) {
                // a secret item's value is printed as the mark: a refused value is often a mistyped real secret
                logger.debug(String.format("updated resource config[resourceUuid:%s, category:%s, name:%s] to %s failed",
                        msg.getResourceUuid(),  resourceConfigAO.getCategory(), resourceConfigAO.getName(),
                        isSecretSetting(resourceConfigAO.getCategory(), resourceConfigAO.getName())
                                ? GlobalConfig.SECRET_MARK : resourceConfigAO.getValue()));
            } finally {
                continue;
            }
        }
        return identities;
    }

    /**
     * Deletes a resource's value of a setting with no loaded definition: its ResourceConfigVO row and its store row,
     * in one transaction. It removes only, so it shows no value.
     */
    void deleteWithoutDefinition(String category, String name, String resourceUuid) {
        new SQLBatch() {
            @Override
            protected void scripts() {
                // the setting's GlobalConfigVO row (it is known from that row) locked first, as every write of a
                // secret setting locks it: a node still holding the definition, while the plugin loads or unloads
                // node by node, cannot add a store row after this delete
                databaseFacade.getEntityManager().createQuery("select c from GlobalConfigVO c where" +
                        " c.category = :category and c.name = :name", GlobalConfigVO.class)
                        .setParameter("category", category).setParameter("name", name)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
                sql(ResourceConfigVO.class).eq(ResourceConfigVO_.category, category).eq(ResourceConfigVO_.name, name)
                        .eq(ResourceConfigVO_.resourceUuid, resourceUuid).delete();
                sql(PluginSecretConfigVO.class).eq(PluginSecretConfigVO_.category, category)
                        .eq(PluginSecretConfigVO_.name, name).eq(PluginSecretConfigVO_.resourceKey, resourceUuid).delete();
            }
        }.execute();
        logger.debug(String.format("deleted the value of resource config[resourceUuid:%s, category:%s, name:%s], which no" +
                " loaded definition declares", resourceUuid, category, name));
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
        registerSecretLogMaskers(this::isSecretSetting);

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

    // whether a value of the setting of this category and name is masked: it is declared secret (a per-resource
    // setting is a global setting bound with @BindResourceConfig, so the flag covers both forms), or no loaded
    // definition says whether it is (its plugin not loaded, uninstalled, or the setting dropped), or it does not
    // exist; a value refused for such a setting may be the secret meant for it. A defined ordinary setting: false
    boolean isSecretSetting(String category, String name) {
        GlobalConfig c = gcf.getAllConfig().get(GlobalConfig.produceIdentity(category, name));
        return c == null || c.isSecret() || ((GlobalConfigFacadeImpl) gcf).hasNoDefinition(c);
    }

    /**
     * Registers on Task 2's LogSafeGson message-masker list and REST request-log masker list the maskers that print a
     * secret setting's value as the mark in the logs of the three update APIs: the single global and resource updates
     * (L1 takes category and name from the path), and the batch update, whose items are each masked by their own
     * category and name. The test is "this body's or item's (category,name) is a secret setting": an ordinary update
     * body is logged byte-for-byte as before, with no copy made (the three-argument overload's test runs before any
     * copy of a message; the request-log body is guarded inside the masker, where no message object is at hand).
     */
    public static void registerSecretLogMaskers(BiPredicate<String, String> isSecret) {
        LogSafeGson.addMessageMasker(APIUpdateGlobalConfigMsg.class,
                m -> isSecret.test(m.getCategory(), m.getName()),
                json -> maskSecretValue(json, isSecret));
        LogSafeGson.addMessageMasker(APIUpdateResourceConfigMsg.class,
                m -> isSecret.test(m.getCategory(), m.getName()),
                json -> maskSecretValue(json, isSecret));
        LogSafeGson.addMessageMasker(APIUpdateResourceConfigsMsg.class,
                m -> m.getResourceConfigs() != null && m.getResourceConfigs().stream()
                        .anyMatch(ao -> isSecret.test(ao.getCategory(), ao.getName())),
                json -> maskSecretValues(json, isSecret));
    }

    // the single update body or message: its value is printed as the mark when its category and name are a secret
    // setting, left as given otherwise
    private static void maskSecretValue(JsonObject json, BiPredicate<String, String> isSecret) {
        String category = stringMember(json, "category");
        String name = stringMember(json, "name");
        if (category != null && name != null && json.has("value") && isSecret.test(category, name)) {
            json.addProperty("value", GlobalConfig.SECRET_MARK);
        }
    }

    // the batch update body or message: each item whose category and name are a secret setting has its value masked,
    // the other items left as given
    private static void maskSecretValues(JsonObject json, BiPredicate<String, String> isSecret) {
        JsonElement items = json.get("resourceConfigs");
        if (items == null || !items.isJsonArray()) {
            return;
        }
        items.getAsJsonArray().forEach(e -> {
            if (e.isJsonObject()) {
                maskSecretValue(e.getAsJsonObject(), isSecret);
            }
        });
    }

    private static String stringMember(JsonObject json, String name) {
        JsonElement e = json.get(name);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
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
