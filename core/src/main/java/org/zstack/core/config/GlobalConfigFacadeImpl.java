package org.zstack.core.config;

import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.timeout.ApiTimeoutManagerImpl;
import org.zstack.header.core.external.plugin.FeaturePluginVO;
import org.zstack.header.core.external.plugin.FeaturePluginVO_;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.MessageSafe;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.GLock;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.core.encrypt.EncryptGlobalConfig;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.header.AbstractService;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.managementnode.ManagementNodeVO;
import org.zstack.header.managementnode.ManagementNodeVO_;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.DebugUtils;
import org.zstack.utils.TypeUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.data.Pair;
import org.zstack.utils.data.StringTemplate;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;

import javax.xml.bind.JAXBContext;
import javax.xml.bind.JAXBException;
import javax.xml.bind.Unmarshaller;
import java.io.File;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.persistence.Tuple;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.zstack.core.Platform.argerr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class GlobalConfigFacadeImpl extends AbstractService implements GlobalConfigFacade, FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(GlobalConfigFacadeImpl.class);

    @Autowired
    private CloudBus bus;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private EventFacade evtf;
    @Autowired
    private ErrorFacade errf;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;

    private JAXBContext context;
    private Map<String, GlobalConfig> allConfig = new ConcurrentHashMap<>();

    private static final String CONFIG_FOLDER = "globalConfig";
    private static final String OTHER_CATEGORY = "Others";

    @Override
    @MessageSafe
    public void handleMessage(Message msg) {
        if (msg instanceof APIUpdateGlobalConfigMsg) {
            handle((APIUpdateGlobalConfigMsg) msg);
        } else if (msg instanceof APIGetGlobalConfigOptionsMsg) {
            handle((APIGetGlobalConfigOptionsMsg) msg);
        } else if (msg instanceof APIResetGlobalConfigMsg) {
            handle((APIResetGlobalConfigMsg) msg);
        } else if (msg instanceof APIGetGuestOsMetadataMsg) {
            handle((APIGetGuestOsMetadataMsg) msg);
        } else if (msg instanceof APIRefreshGuestOsMetadataMsg) {
            handle((APIRefreshGuestOsMetadataMsg) msg);
        } else if (msg instanceof RefreshGuestOsMetadataMsg) {
            handle((RefreshGuestOsMetadataMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handle(APIGetGuestOsMetadataMsg msg) {
        APIGetGuestOsMetadataReply reply = new APIGetGuestOsMetadataReply();
        reply.setInventories(GuestOsCharacterInventory
                .valueOf(GuestOsHelper
                        .getInstance()
                        .getAllGuestOsCharacter()));
        bus.reply(msg, reply);
    }

    private void handle(RefreshGuestOsMetadataMsg msg) {
        GuestOsHelper.getInstance().initGuestOsRelatedDb();
        bus.reply(msg, new RefreshGuestOsMetadataReply());
    }

    private void handle(APIRefreshGuestOsMetadataMsg msg) {
        APIRefreshGuestOsMetadataEvent evt = new APIRefreshGuestOsMetadataEvent(msg.getId());
        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName("refresh-guest-os-metadata");
        chain.then(new NoRollbackFlow() {
            @Override
            public void run(FlowTrigger trigger, Map data) {
                List<String> managementNodeUuids = Q.New(ManagementNodeVO.class)
                        .select(ManagementNodeVO_.uuid)
                        .listValues();
                new While<>(managementNodeUuids).each((uuid, wcomp) -> {
                    RefreshGuestOsMetadataMsg rmsg = new RefreshGuestOsMetadataMsg();
                    bus.makeServiceIdByManagementNodeId(rmsg, GlobalConfigConstant.SERVICE_ID, uuid);
                    bus.send(rmsg, new CloudBusCallBack(wcomp) {
                        @Override
                        public void run(MessageReply reply) {
                            if (!reply.isSuccess()) {
                                wcomp.addError(reply.getError());
                            }
                            wcomp.done();
                        }
                    });
                }).run(new WhileDoneCompletion(trigger) {
                    @Override
                    public void done(ErrorCodeList errorCodeList) {
                        if (!errorCodeList.getCauses().isEmpty()) {
                            trigger.fail(errorCodeList);
                            return;
                        }

                        trigger.next();
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            @Override
            public void run(FlowTrigger trigger, Map data) {
                GuestOsHelper.getInstance().initGuestOsRelatedDb();
                trigger.next();
            }
        }).done(new FlowDoneHandler(msg) {
            @Override
            public void handle(Map data) {
                bus.publish(evt);
            }
        }).error(new FlowErrorHandler(msg) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                evt.setError(errCode);
                bus.publish(evt);
            }
        }).start();
    }

    private void handle(APIResetGlobalConfigMsg msg) {
        APIResetGlobalConfigEvent evt = new APIResetGlobalConfigEvent(msg.getId());
        resetAll(msg.getSession());
        bus.publish(evt);
    }

    // resets every global config, except those of installed feature plugins that are not loaded (notLoadedPluginOf)
    void resetAll(SessionInventory session) {
        List<String> skipped = new ArrayList<>();
        // the plugin table and the store are each read once, and only when a config without a definition is met
        Set<String>[] installed = new Set[1];
        Supplier<Set<String>> installedOnce = () -> installed[0] == null ? installed[0] = installedPluginIds()
                : installed[0];
        Set<String>[] stored = new Set[1];
        for(GlobalConfig globalConfig: allConfig.values()) {
            if (droppedWithoutRow(globalConfig)) {
                continue;
            }
            boolean storedWithoutDefinition = globalConfig.isUndefined() && !globalConfig.isSecret()
                    && (stored[0] == null ? stored[0] = storedSecretIdentities() : stored[0])
                    .contains(globalConfig.getIdentity());
            // a setting with stored secrets and no loaded definition is left entirely alone: neither its global nor
            // its per-resource values go by a reset
            if (notLoadedPluginOf(globalConfig, installedOnce) != null || storedWithoutDefinition) {
                skipped.add(globalConfig.getIdentity());
                continue;
            }

            try {
                for (GlobalConfigBeforeResetExtensionPoint ext : globalConfig.getBeforeResetExtensions()) {
                    ext.beforeResetExtensionPoint(session);
                }
            } catch (SkipResetGlobalConfigException ignored) {
                continue;
            }

            globalConfig.resetValue();
        }

        if (!skipped.isEmpty()) {
            logger.info(String.format("Did not reset the global configurations %s: their feature plugins are" +
                    " installed but not loaded, or no loaded plugin declares secret the values they hold", skipped));
        }
        logger.info("Reset all the system global configurations.");
    }

    private void handle(APIUpdateGlobalConfigMsg msg) {
        String identity = msg.getIdentity();
        if (!EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.getIdentity().equals(identity)) {
            updateGlobalConfig(msg);
            return;
        }

        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return identity;
            }

            @Override
            public void run(SyncTaskChain chain) {
                try {
                    updatePasswordEncryption(msg);
                } finally {
                    chain.next();
                }
            }

            @Override
            public String getName() {
                return getSyncSignature();
            }
        });
    }

    @Deferred
    private void updatePasswordEncryption(APIUpdateGlobalConfigMsg msg) {
        GLock lock = new GLock(msg.getIdentity(), TimeUnit.MINUTES.toSeconds(30));
        lock.lock();
        // An unlock failure must not trigger a second API reply through AsyncBackupAspect.
        Defer.defer(lock::unlock);
        updateGlobalConfig(msg);
    }

    private void updateGlobalConfig(APIUpdateGlobalConfigMsg msg) {
        APIUpdateGlobalConfigEvent evt = new APIUpdateGlobalConfigEvent(msg.getId());
        GlobalConfig globalConfig = knownConfig(msg.getIdentity());
        if (globalConfig == null) {
            ErrorCode err = argerr(ORG_ZSTACK_CORE_CONFIG_10000, "Unable to find GlobalConfig[category: %s, name: %s]", msg.getCategory(), msg.getName());
            evt.setError(err);
            bus.publish(evt);
            return;
        }

        String notLoaded = notLoadedRefusal(globalConfig, msg.getValue());
        if (notLoaded != null) {
            evt.setError(argerr(ORG_ZSTACK_CORE_CONFIG_10005, "the global config[category:%s, name:%s] belongs to the" +
                    " feature plugin %s, which is not loaded; it cannot be changed before the plugin is loaded",
                    msg.getCategory(), msg.getName(), notLoaded));
            bus.publish(evt);
            return;
        }

        ErrorCode hidden = hiddenRefusal(globalConfig, msg.getValue());
        if (hidden != null) {
            evt.setError(hidden);
            bus.publish(evt);
            return;
        }

        try {
            if (globalConfig != EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT || needsEncryptionUpdate(globalConfig, msg.getValue())) {
                globalConfig.updateValueFromApi(msg.getValue());
            }

            GlobalConfigInventory inv = GlobalConfigInventory.valueOf(globalConfig.reload());
            pluginRgty.getExtensionList(AfterUpdateClobalConfigExtensionPoint.class).forEach(point -> point.saveSaveEncryptAfterUpdateClobalConfig(inv));
            evt.setInventory(inv);
        } catch (GlobalConfigException e) {
            evt.setError(argerr(ORG_ZSTACK_CORE_CONFIG_10001, e.getMessage()));
            logger.warn(e.getMessage(), e);
        }
        
        bus.publish(evt);
    }

    private boolean needsEncryptionUpdate(GlobalConfig config, String target) {
        String current = config.reload().getValue();
        if (Objects.equals(current, target)) {
            return false;
        }
        if (!Objects.equals(current, config.value())) {
            throw new GlobalConfigException("Password encryption mode is not synchronized yet. Please retry.");
        }
        return true;
    }

    private void handle(APIGetGlobalConfigOptionsMsg msg) {
        APIGetGlobalConfigOptionsReply reply = new APIGetGlobalConfigOptionsReply();
        GlobalConfig globalConfig = knownConfig(msg.getIdentity());
        if (globalConfig == null) {
            ErrorCode err = argerr(ORG_ZSTACK_CORE_CONFIG_10002, "Unable to find GlobalConfig[category: %s, name: %s]", msg.getCategory(), msg.getName());
            reply.setError(err);
            bus.reply(msg, reply);
            return;
        }

        try {
            GlobalConfigOptions options = globalConfig.getOptions();
            // a plugin says itself which of its settings hold a secret
            if (globalConfig.isNamedSecret() && !isPluginConfig(msg.getIdentity())) {
                options = options == null ? new GlobalConfigOptions() : options;
                options.setSecret(true);
            }
            reply.setOptions(options);
        } catch (GlobalConfigException e) {
            reply.setError(argerr(ORG_ZSTACK_CORE_CONFIG_10003, e.getMessage()));
            logger.warn(e.getMessage(), e);
        }

        bus.reply(msg, reply);
    }

    @Override
    public String getId() {
        return bus.makeLocalServiceId(GlobalConfigConstant.SERVICE_ID);
    }

    /**
     * Loads the global configs of the platform when the management node starts, or those of one feature plugin loaded
     * at runtime: its XML files, its definition classes and the configs generated for it. A plugin's configs never
     * touch the platform's, and the database rows of other configs are left alone.
     */
    private class GlobalConfigInitializer {
        final String pluginId;
        final List<File> pluginXmlFiles;
        final Collection<Class<?>> pluginDefinitions;
        final List<GlobalConfig> pluginGenerated;
        // categories of installed feature plugins; their database rows stay when the plugin is not loaded yet
        final Set<String> keptCategories = new HashSet<>();

        GlobalConfigInitializer() {
            this.pluginId = null;
            this.pluginXmlFiles = null;
            this.pluginDefinitions = null;
            this.pluginGenerated = null;
        }

        GlobalConfigInitializer(String pluginId, List<File> xmlFiles, Collection<Class<?>> definitions, List<GlobalConfig> generated) {
            this.pluginId = pluginId;
            this.pluginXmlFiles = xmlFiles;
            this.pluginDefinitions = definitions;
            this.pluginGenerated = generated;
        }

        Map<String, GlobalConfig> configsFromXml = new HashMap<String, GlobalConfig>();
        Map<String, GlobalConfig> configsFromDatabase = new HashMap<String, GlobalConfig>();
        List<Field> globalConfigFields = new ArrayList<Field>();
        Map<String, String> propertiesMap = new HashMap<>();

        void init() {
            GLock lock = new GLock(GlobalConfigConstant.LOCK, GlobalConfigConstant.LOCK_TIMEOUT_SECONDS, dbf);
            lock.lock();
            try {
                loadSystemProperties();
                parseGlobalConfigFields();
                loadConfigFromXml();
                loadConfigFromJava();
                loadConfigFromAutoGeneration();
                checkPluginConfigs();
                refuseSettingsNoLongerSecret();
                refuseSettingsTurnedSecret();
                loadConfigFromDatabase();
                createValidatorForBothXmlAndDatabase();
                validateConfigFromXml();
                validateConfigFromDatabase();
                persistConfigInXmlButNotInDatabase();
                mergeXmlDatabase();
                loadSecretValues();
                link();
                initAllConfig(); // don't run before link()
                putLoaded(configsFromXml);
                if (pluginId != null) {
                    pluginConfigs.computeIfAbsent(pluginId, k -> ConcurrentHashMap.newKeySet()).addAll(configsFromXml.keySet());
                    undefinedAtStart.removeAll(configsFromXml.keySet());
                }
                // re-validate after merging xml's with db's
                validateAll();
            } catch (IllegalArgumentException ie) {
                throw ie;
            } catch (Exception e) {
                throw new CloudRuntimeException(e);
            } finally {
                lock.unlock();
            }
        }

        private void loadSystemProperties() {
            boolean noTrim = System.getProperty("DoNotTrimPropertyFile") != null;
            for (final String name: System.getProperties().stringPropertyNames()) {
                String value = System.getProperty(name);
                if (!noTrim) {
                    value = value.trim();
                }
                propertiesMap.put(name, value);
            }
        }

        private void checkPluginConfigs() {
            if (pluginId == null) {
                keptCategories.addAll(Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.id).listValues());
                return;
            }

            Set<String> own = pluginConfigs.getOrDefault(pluginId, Collections.emptySet());
            for (GlobalConfig c : configsFromXml.values()) {
                if (allConfig.containsKey(c.getIdentity()) && !own.contains(c.getIdentity())
                        && !undefinedAtStart.contains(c.getIdentity())) {
                    throw new IllegalArgumentException(String.format("feature plugin %s defines GlobalConfig[category: %s, name: %s]" +
                            " that is already defined", pluginId, c.getCategory(), c.getName()));
                }
                if (!pluginGenerated.contains(c) && !pluginId.equals(c.getCategory())) {
                    throw new IllegalArgumentException(String.format("feature plugin %s defines GlobalConfig[category: %s, name: %s]," +
                            " the category of its global configs must be the plugin id", pluginId, c.getCategory(), c.getName()));
                }
            }
        }

        private void parseGlobalConfigFields() {
            Set<Class<?>> definitionClasses = pluginId == null ? BeanUtils.reflections.getTypesAnnotatedWith(GlobalConfigDefinition.class)
                    : new HashSet<>(pluginDefinitions);
            for (Class def : definitionClasses) {
                for (Field field : def.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) && GlobalConfig.class.isAssignableFrom(field.getType())) {
                        field.setAccessible(true);

                        try {
                            GlobalConfig config = (GlobalConfig) field.get(null);
                            if (config == null) {
                                throw new CloudRuntimeException(String.format("GlobalConfigDefinition[%s] defines a null GlobalConfig[%s]." +
                                                "You must assign a value to it using new GlobalConfig(category, name)",
                                        def.getName(), field.getName()));
                            }

                            globalConfigFields.add(field);
                        } catch (IllegalAccessException e) {
                            throw new CloudRuntimeException(e);
                        }
                    }
                }
            }
        }

        private void loadConfigFromJava() {
            for (Field field : globalConfigFields) {
                try {
                    GlobalConfig config = (GlobalConfig) field.get(null);
                    if (config == null) {
                        throw new CloudRuntimeException(String.format("GlobalConfigDefinition[%s] defines a null GlobalConfig[%s]." +
                                        "You must assign a value to it using new GlobalConfig(category, name)",
                                field.getDeclaringClass().getName(), field.getName()));
                    }

                    GlobalConfigDef d = field.getAnnotation(GlobalConfigDef.class);
                    if (d == null) {
                        continue;
                    }
                    // substitute system properties in defaultValue
                    String defaultValue = StringTemplate.substitute(d.defaultValue(), propertiesMap);

                    GlobalConfig c = new GlobalConfig();
                    c.setCategory(config.getCategory());
                    c.setName(config.getName());
                    c.setDescription(d.description());
                    c.setDefaultValue(defaultValue);
                    c.setValue(defaultValue);
                    c.setType(d.type().getName());
                    if (!"".equals(d.validatorRegularExpression())) {
                        c.setValidatorRegularExpression(d.validatorRegularExpression());
                    }

                    if (configsFromXml.containsKey(c.getIdentity())) {
                        throw new CloudRuntimeException(String.format("duplicate global configuration. %s defines a" +
                                " global config[category: %s, name: %s] that has been defined by a XML configure or" +
                                " another java class", field.getDeclaringClass().getName(), c.getCategory(), c.getName()));
                    }

                    configsFromXml.put(c.getIdentity(), c);
                } catch (IllegalAccessException e) {
                    throw new CloudRuntimeException(e);
                }
            }
        }

        private void initAllConfig() {
            for (GlobalConfig config : configsFromXml.values()) {
                config.wire(dbf, evtf);
                config.init();
                if (config.isSecret()) {
                    // read again once the listener exists: a peer's commit after loadSecretValues() and before
                    // init() sent its event to no listener. A failed read keeps the first one and the load goes on
                    // (the listeners already registered would be left behind by a failed load)
                    try {
                        config.takeStoredValue();
                    } catch (RuntimeException e) {
                        logger.warn(String.format("the stored value of global config[category:%s, name:%s] could not"
                                + " be read again at its load, it keeps the value read before",
                                config.getCategory(), config.getName()), e);
                    }
                }
            }
        }

        /**
         * Reads the clear value of each secret setting from PluginSecretConfigVO into its in-memory value, so the
         * declaring plugin reads it in clear; the platform's own GlobalConfigVO row holds only the mark. Runs at the
         * node's start and at a plugin's load, after the xml and database rows are merged.
         */
        private void loadSecretValues() {
            for (GlobalConfig c : configsFromXml.values()) {
                c.loadValueFromStore();
            }
        }

        /**
         * A plugin upgrade may not declare ordinary a setting that holds secret values (they would become clear): the
         * load is refused, naming the setting, before anything is written.
         */
        private void refuseSettingsNoLongerSecret() {
            if (pluginId == null) {
                return;
            }
            String err = noLongerSecretError(configsFromXml.values(), pluginId, secretStoreNames(pluginId));
            if (err != null) {
                throw new IllegalArgumentException(err);
            }
        }

        /**
         * A plugin version may not declare secret a setting that holds an ordinary value (it would stay in clear in
         * the rows): the load is refused, naming the setting, before anything is written.
         */
        private void refuseSettingsTurnedSecret() {
            if (pluginId == null) {
                return;
            }
            String err = turnedSecretError(configsFromXml.values(), pluginId);
            if (err != null) {
                throw new IllegalArgumentException(err);
            }
        }

        private void mergeXmlDatabase() {
            for (GlobalConfig g : configsFromDatabase.values()) {
                GlobalConfig x = configsFromXml.get(g.getIdentity());
                if (x == null) {
                    configsFromXml.put(g.getIdentity(), g);
                    if (pluginId == null) {
                        undefinedAtStart.add(g.getIdentity());
                        g.setUndefined(true);
                    }
                } else {
                    x.setValue(g.value());
                    x.setDefaultValue(g.getDefaultValue());
                }
            }
        }

        private void validateAll() {
            for (GlobalConfig g : pluginId == null ? allConfig.values() : configsFromXml.values()) {
                g.normalize();

                try {
                    g.validate();
                } catch (Exception e) {
                    throw new IllegalArgumentException(String.format("exception happened when validating global config:\n%s", g.toString()), e);
                }
            }
        }

        private void validateConfigFromDatabase() {
            logger.debug("validating global config loaded from database");
            for (GlobalConfig g : configsFromDatabase.values()) {
                GlobalConfig xml = configsFromXml.get(g.getIdentity());
                if (xml != null && xml.isSecret()) {
                    // the database row of a secret setting holds the mark, not a real value; validating the mark
                    // against a value regex would wrongly refuse the load. The clear value is validated in
                    // validateAll(), after loadSecretValues() reads it from the store.
                    continue;
                }
                g.validate();
            }
        }

        private void validateConfigFromXml() {
            logger.debug("validating global config loaded from XML files");
            for (GlobalConfig g : configsFromXml.values()) {
                g.validate();
            }
        }

        private void persistConfigInXmlButNotInDatabase() {
            List<GlobalConfigVO> toSave = new ArrayList<GlobalConfigVO>();  // new config options
            List<GlobalConfig> toRemove = new ArrayList<>(); // obsolete config options
            List<GlobalConfig> toUpdate = new ArrayList<>(); // update both defaultValue and value
            List<GlobalConfig> toUpdate2 = new ArrayList<>(); // only update defaultValue
            List<GlobalConfig> toUpdate3 = new ArrayList<>(); // configs' value is not match type (normally the values were from an old zstack version)

            for (GlobalConfig config : configsFromXml.values()) {
                GlobalConfig dbcfg = configsFromDatabase.get(config.getIdentity());
                if (dbcfg != null) {
                    if (!dbcfg.getDefaultValue().equals(config.getDefaultValue())) {
                        logger.debug(String.format("Will update a global config to database: %s", config.toString()));

                        if (dbcfg.getDefaultValue().equals(dbcfg.value())) {
                            toUpdate.add(config);
                        } else {
                            toUpdate2.add(config);
                        }
                    }

                    continue;
                }

                logger.debug(String.format("Add a new global config to database: %s", config.toString()));
                toSave.add(config.toVO());
            }

            Set<String> definedCategories = configsFromXml.values().stream().map(GlobalConfig::getCategory).collect(Collectors.toSet());
            for (GlobalConfig config : configsFromDatabase.values()) {
                if (!configsFromXml.containsKey(config.getIdentity())) {
                    if (removedAtStart(config, definedCategories, keptCategories)) {
                        toRemove.add(config);
                    }
                } else {
                    config.setType(configsFromXml.get(config.getIdentity()).getType());
                    String oldValue = config.value();
                    config.normalize();
                    if (!oldValue.equals(config.value())) {
                        logger.warn(String.format("[%s] found value: [%s] not matched the type: [%s], update to: [%s]",
                                config.getIdentity(), oldValue, config.getType(), config.value()));
                        toUpdate3.add(config);
                    }
                }
            }

            if (!toSave.isEmpty()) {
                dbf.persistCollection(toSave);
            }

            for (GlobalConfig config : toRemove) {
                logger.debug(String.format("Will remove an old global config from database: %s", config.toString()));
                SQL.New(GlobalConfigVO.class)
                        .eq(GlobalConfigVO_.category, config.getCategory())
                        .eq(GlobalConfigVO_.name, config.getName())
                        .delete();
            }

            for (GlobalConfig config : toUpdate) {
                SQL.New(GlobalConfigVO.class)
                        .eq(GlobalConfigVO_.category, config.getCategory())
                        .eq(GlobalConfigVO_.name, config.getName())
                        .set(GlobalConfigVO_.defaultValue, config.getDefaultValue())
                        .set(GlobalConfigVO_.value, config.value())
                        .update();
                configsFromDatabase.get(config.getIdentity()).setValue(config.value());
            }

            for (GlobalConfig config : toUpdate2) {
                SQL.New(GlobalConfigVO.class)
                        .eq(GlobalConfigVO_.category, config.getCategory())
                        .eq(GlobalConfigVO_.name, config.getName())
                        .set(GlobalConfigVO_.defaultValue, config.getDefaultValue())
                        .update();
            }

            for (GlobalConfig config : toUpdate3) {
                SQL.New(GlobalConfigVO.class)
                        .eq(GlobalConfigVO_.category, config.getCategory())
                        .eq(GlobalConfigVO_.name, config.getName())
                        .set(GlobalConfigVO_.value, config.value())
                        .update();
            }
        }

        private void loadConfigFromAutoGeneration() {
            if (pluginId != null) {
                pluginGenerated.forEach(it -> configsFromXml.put(it.getIdentity(), it));
                return;
            }
            for (GlobalConfigInitExtensionPoint ext : pluginRgty.getExtensionList(GlobalConfigInitExtensionPoint.class)) {
                List<GlobalConfig> tmp = ext.getGenerationGlobalConfig();
                Optional.ofNullable(tmp).ifPresent(configs -> configs.forEach(it ->
                        configsFromXml.put(it.getIdentity(), it)
                ));
            }
        }

        private void loadConfigFromDatabase() {
            List<GlobalConfigVO> vos = dbf.listAll(GlobalConfigVO.class);
            for (GlobalConfigVO vo : vos) {
                GlobalConfig c = GlobalConfig.valueOf(vo);
                if (pluginId != null && !configsFromXml.containsKey(c.getIdentity())) {
                    continue;
                }
                configsFromDatabase.put(c.getIdentity(), c);
            }
        }

        private void loadConfigFromXml() throws JAXBException {
            context = JAXBContext.newInstance("org.zstack.core.config.schema");
            List<String> filePaths = pluginId == null ? PathUtil.scanFolderOnClassPath(CONFIG_FOLDER)
                    : pluginXmlFiles.stream().map(File::getAbsolutePath).collect(Collectors.toList());
            for (String path : filePaths) {
                File f = new File(path);
                parseConfig(f);
            }
        }

        private void createValidator(final GlobalConfig g) throws ClassNotFoundException {
            g.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
                Class<?> typeClass;
                Method typeClassValueOfMethod;
                String regularExpression;

                {
                    if (g.getType() != null) {
                        typeClass = Class.forName(g.getType());
                        typeClassValueOfMethod = valueOfMethod(g.getCategory(), g.getName(), typeClass, logger::warn);
                    }

                    regularExpression = g.getValidatorRegularExpression();
                }

                @Override
                public void validateGlobalConfig(String category, String name, String oldValue, String newValue) throws GlobalConfigException {
                    if (g.isSecret() && GlobalConfig.SECRET_MARK.equals(newValue)) {
                        // the mark is what a secret setting answers, a page's echo, not a value
                        throw new GlobalConfigException(String.format("the value submitted for the secret config %s" +
                                " is the mark the setting answers, not a value", g.getIdentity()));
                    }

                    if (typeClassValueOfMethod != null) {
                        try {
                            typeClassValueOfMethod.invoke(typeClass, newValue);
                        } catch (Exception e) {
                            String err = String.format("GlobalConfig[category:%s, name:%s] is of type %s, the value[%s] cannot be converted to that type, %s",
                                    g.getCategory(), g.getName(), typeClass.getName(), newValue, e.getMessage());
                            throw new GlobalConfigException(err, e);
                        }

                        try {
                            typeClassValueOfMethod.invoke(typeClass, g.getDefaultValue());
                        } catch (Exception e) {
                            String err = String.format("GlobalConfig[category:%s, name:%s] is of type %s, the default value[%s] cannot be converted to that type, %s",
                                    g.getCategory(), g.getName(), typeClass.getName(), g.getDefaultValue(), e.getMessage());
                            throw new GlobalConfigException(err, e);
                        }
                    }

                    if (typeClass != null && (Boolean.class).isAssignableFrom(typeClass)) {
                        if (newValue == null ||
                                (!newValue.equalsIgnoreCase("true") &&
                                        !newValue.equalsIgnoreCase("false"))
                                ) {
                            String err = String.format("GlobalConfig[category:%s, name:%s]'s value[%s] is not a valid boolean string[true, false].",
                                    g.getCategory(), g.getName(), newValue);
                            throw new GlobalConfigException(err);
                        }

                        if (g.getDefaultValue() == null ||
                                (!g.getDefaultValue().equalsIgnoreCase("true") &&
                                        !g.getDefaultValue().equalsIgnoreCase("false"))
                                ) {
                            String err = String.format("GlobalConfig[category:%s, name:%s]'s default value[%s] is not a valid boolean string[true, false].",
                                    g.getCategory(), g.getName(), g.getDefaultValue());
                            throw new GlobalConfigException(err);

                        }
                    }

                    if (regularExpression != null) {
                        Pattern p = Pattern.compile(regularExpression);
                        if (g.isSecret()) {
                            // a secret setting is checked only against a real value an administrator submits, never
                            // against the row's mark or the empty unset placeholder (which are not its value), and its
                            // error names the config, not the value
                            if (newValue != null && !newValue.isEmpty() && !GlobalConfig.SECRET_MARK.equals(newValue)
                                    && !p.matcher(newValue).matches()) {
                                throw new GlobalConfigException(secretRegexMismatchError(g.getCategory(), g.getName(), regularExpression));
                            }
                            // a secret setting gives no default value, so there is no default to check
                            return;
                        }
                        if (newValue != null) {
                            Matcher mt = p.matcher(newValue);
                            if (!mt.matches()) {
                                String err = String.format("GlobalConfig[category:%s, name:%s]'s value[%s] doesn't match validatorRegularExpression[%s]",
                                        g.getCategory(), g.getName(), newValue, regularExpression);
                                throw new GlobalConfigException(err);
                            }
                        }
                        if (g.getDefaultValue() != null) {
                            Matcher mt = p.matcher(g.getDefaultValue());
                            if (!mt.matches()) {
                                String err = String.format("GlobalConfig[category:%s, name:%s]'s default value[%s] doesn't match validatorRegularExpression[%s]",
                                        g.getCategory(), g.getName(), g.getDefaultValue(), regularExpression);
                                throw new GlobalConfigException(err);
                            }
                        }
                    }
                }
            });
        }

        private void createValidatorForBothXmlAndDatabase() throws ClassNotFoundException {
            for (GlobalConfig g : configsFromXml.values()) {
                createValidator(g);
            }
            for (GlobalConfig g : configsFromDatabase.values()) {
                createValidator(g);
            }
        }

        private void parseConfig(File file) throws JAXBException {
            if (!file.getName().endsWith("xml")) {
                logger.warn(String.format("file[%s] in global config folder is not end with .xml, skip it", file.getAbsolutePath()));
                return;
            }

            Unmarshaller unmarshaller = context.createUnmarshaller();
            org.zstack.core.config.schema.GlobalConfig gb = (org.zstack.core.config.schema.GlobalConfig) unmarshaller.unmarshal(file);
            for (org.zstack.core.config.schema.GlobalConfig.Config c : gb.getConfig()) {
                String category = c.getCategory();
                category = category == null ? OTHER_CATEGORY : category;
                c.setCategory(category);
                if (c.isSecret()) {
                    // a config declared secret: a hot-loaded plugin's only, of type java.lang.String, and the package
                    // holds no default or value for it (its value lives only in PluginSecretConfigVO, set by the admin)
                    String err = secretConfigLoadError(GlobalConfig.produceIdentity(c.getCategory(), c.getName()),
                            c.getType(), c.getDefaultValue(), c.getValue(), pluginId != null);
                    if (err != null) {
                        throw new IllegalArgumentException(err);
                    }
                    // a secret value is never passed through system-property substitution
                    c.setDefaultValue("");
                    c.setValue("");
                } else if (c.getDefaultValue() == null) {
                    // substitute system properties in value and defaultValue
                    throw new IllegalArgumentException(String.format("GlobalConfig[category:%s, name:%s] must have a default value", c.getCategory(), c.getName()));
                } else {
                    c.setDefaultValue(StringTemplate.substitute(c.getDefaultValue(), propertiesMap));
                    if (c.getValue() == null) {
                        c.setValue(c.getDefaultValue());
                    } else {
                        c.setValue(StringTemplate.substitute(c.getValue(), propertiesMap));
                    }
                }
                GlobalConfig config = GlobalConfig.valueOf(c);
                if (pluginId != null && c.getValidatorRegularExpression() != null
                        && !"".equals(c.getValidatorRegularExpression())) {
                    // a feature plugin's value pattern is applied as a platform field's @GlobalConfigDef one is; a
                    // platform XML's is not (as upstream: one there does not match its own default)
                    config.setValidatorRegularExpression(c.getValidatorRegularExpression());
                }
                if (configsFromXml.containsKey(config.getIdentity())) {
                    throw new IllegalArgumentException(String.format("duplicate GlobalConfig[category: %s, name: %s]", config.getCategory(), config.getName()));
                }
                configsFromXml.put(config.getIdentity(), config);
            }
        }

        private void link() {
            for (Field field : globalConfigFields) {
                field.setAccessible(true);
                try {
                    GlobalConfig config = (GlobalConfig) field.get(null);
                    if (config == null) {
                        throw new CloudRuntimeException(String.format("GlobalConfigDefinition[%s] defines a null GlobalConfig[%s]." +
                                "You must assign a value to it using new GlobalConfig(category, name)",
                                field.getDeclaringClass().getName(), field.getName()));
                    }

                    link(field, config);
                } catch (IllegalAccessException e) {
                    throw new CloudRuntimeException(e);
                }
            }

            for (GlobalConfig c : configsFromXml.values()) {
                if (!c.isLinked()) {
                    logger.warn(String.format("GlobalConfig[category: %s, name: %s] is not linked to any definition", c.getCategory(), c.getName()));
                }
            }
        }

        private void link(Field field, final GlobalConfig old) throws IllegalAccessException {
            GlobalConfig xmlConfig = configsFromXml.get(old.getIdentity());
            DebugUtils.Assert(xmlConfig != null, String.format("unable to find GlobalConfig[category:%s, name:%s] for linking to %s.%s",
                    old.getCategory(), old.getName(), field.getDeclaringClass().getName(), field.getName()));
            final GlobalConfig config = old.copy(xmlConfig);
            field.set(null, config);
            // all global config base on Field allConfig which is origin from configsFromXml, so update its value
            configsFromXml.put(old.getIdentity(), config);

            final GlobalConfigValidation at = field.getAnnotation(GlobalConfigValidation.class);
            if (at != null) {
                config.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
                    @Override
                    public void validateGlobalConfig(String category, String name, String oldValue, String value) throws GlobalConfigException {
                        if (at.notNull() && value == null) {
                            throw new GlobalConfigException(String.format("%s cannot be null", config.getCanonicalName()));
                        }
                    }
                });

                config.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
                    @Override
                    public void validateGlobalConfig(String category, String name, String oldValue, String newValue) throws GlobalConfigException {
                        if (at.notEmpty() && newValue.trim().equals("")) {
                            throw new GlobalConfigException(String.format("%s cannot be empty string", config.getCanonicalName()));
                        }
                    }
                });

                if (at.inNumberRange().length > 0 || at.numberGreaterThan() != Long.MIN_VALUE || at.numberLessThan() != Long.MAX_VALUE) {
                    if (config.getType() != null && TypeUtils.isTypeOf(config.getType(), Long.class, Integer.class)) {
                        throw new CloudRuntimeException(String.format("%s has @GlobalConfigValidation defined on field[%s.%s] which indicates its numeric type, but its type is neither Long nor Integer, it's %s",
                                config.getCanonicalName(), field.getDeclaringClass(), field.getName(), config.getType()));
                    }
                    if (config.getType() == null) {
                        logger.warn(String.format("%s has @GlobalConfigValidation defined on field[%s.%s] which indicates it's numeric type, but its is null, assume it's Long type",
                                config.getCanonicalName(), field.getDeclaringClass(), field.getName()));
                        config.setType(Long.class.getName());
                    }
                }

                if (at.numberLessThan() != Long.MAX_VALUE) {
                    config.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
                        @Override
                        public void validateGlobalConfig(String category, String name, String oldValue, String value) throws GlobalConfigException {
                            try {
                                long num = Long.parseLong(value);
                                if (num > at.numberLessThan()) {
                                    throw new GlobalConfigException(String.format("%s should not greater than %s, but got %s",
                                            config.getCanonicalName(), at.numberLessThan(), shown(config, String.valueOf(num))));
                                }
                            } catch (NumberFormatException e) {
                                throw new GlobalConfigException(String.format("%s is not a number or out of range of a Long type", shown(config, value)), e);
                            }
                        }
                    });
                }

                if (at.numberGreaterThan() != Long.MIN_VALUE) {
                    config.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
                        @Override
                        public void validateGlobalConfig(String category, String name, String oldValue, String value) throws GlobalConfigException {
                            try {
                                long num = Long.parseLong(value);
                                if (num < at.numberGreaterThan()) {
                                    throw new GlobalConfigException(String.format("%s should not less than %s, but got %s",
                                            config.getCanonicalName(), at.numberGreaterThan(), shown(config, String.valueOf(num))));
                                }
                            } catch (NumberFormatException e) {
                                throw new GlobalConfigException(String.format("%s is not a number or out of range of a Long type", shown(config, value)), e);
                            }
                        }
                    });
                }

                if (at.inNumberRange().length > 0) {
                    DebugUtils.Assert(at.inNumberRange().length == 2, String.format("@GlobalConfigValidation.inNumberRange defined on field[%s.%s] must have two elements, where the first one is lower bound and the second one is upper bound",
                            field.getDeclaringClass(), field.getName()));

                    config.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
                        @Override
                        public void validateGlobalConfig(String category, String name, String oldValue, String value) throws GlobalConfigException {
                            try {
                                long num = Long.parseLong(value);
                                long lowBound = at.inNumberRange()[0];
                                long upBound = at.inNumberRange()[1];
                                if (!(num >= lowBound && num <= upBound)) {
                                    throw new GlobalConfigException(String.format("%s must in range of [%s, %s]",
                                            config.getCanonicalName(), lowBound, upBound));
                                }
                            } catch (NumberFormatException e) {
                                throw new GlobalConfigException(String.format("%s is not a number or out of range of a Long type", shown(config, value)), e);
                            }
                        }
                    });
                }

                if (at.validValues().length > 0) {
                    final List<String> validValues = new ArrayList<String>();
                    Collections.addAll(validValues, at.validValues());
                    config.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
                        @Override
                        public void validateGlobalConfig(String category, String name, String oldValue, String newValue) throws GlobalConfigException {
                            if (!validValues.contains(newValue)) {
                                throw new GlobalConfigException(String.format("%s is not a valid value. Valid values are %s", shown(config, newValue), validValues));
                            }
                        }
                    });
                }

                // the options describe the validation, so a field without it has none, as a setting no field links
                boolean isInteger = Integer.class.getName().equals(config.getType());
                config.installQueryExtension(new GlobalConfigQueryExtensionPoint() {
                    @Override
                    public GlobalConfigOptions getConfigOptions() {
                        GlobalConfigOptions options = new GlobalConfigOptions();

                        if (at.validValues().length > 0) {
                            options.setValidValue(Arrays.asList(at.validValues()));
                        } else if (at.inNumberRange().length == 2){
                            options.setNumberLessThanOrEqual(at.inNumberRange()[1]);
                            options.setNumberGreaterThanOrEqual(at.inNumberRange()[0]);
                        } else if (at.numberLessThan() != Long.MAX_VALUE || at.numberGreaterThan() != Long.MIN_VALUE) {
                            if (isInteger) {
                                options.setNumberLessThanOrEqual((long) Integer.MAX_VALUE);
                                options.setNumberGreaterThanOrEqual((long) Integer.MIN_VALUE);
                            } else {
                                options.setNumberLessThanOrEqual(Long.MAX_VALUE);
                                options.setNumberGreaterThanOrEqual(Long.MIN_VALUE);
                            }
                        }

                        if (at.numberLessThan() != Long.MAX_VALUE) {
                            options.setNumberLessThanOrEqual(at.numberLessThan());
                        }

                        if (at.numberGreaterThan() != Long.MIN_VALUE) {
                            options.setNumberGreaterThanOrEqual(at.numberGreaterThan());
                        }

                        return options;
                    }
                });
            }

            config.setConfigDef(field.getAnnotation(GlobalConfigDef.class));
            config.setLinked(true);
            if (logger.isTraceEnabled()) {
                logger.trace(String.format("linked GlobalConfig[category:%s, name:%s, value:%s] to %s.%s",
                        config.getCategory(), config.getName(), config.getDefaultValue(), field.getDeclaringClass().getName(), field.getName()));
            }
        }
    }

    /**
     * Whether a node that starts removes a database row no definition has. A category no definition uses is a
     * feature plugin's (its id), whose values stay while it is not installed; the categories of installed plugins
     * (installedPlugins) stay. While a feature plugin is installed, the timeout of a message no definition has may be
     * one of its messages, unknown until the plugin loads: it is removed only when it holds its default, which the
     * load generates again; a value an admin changed stays and the load takes it over.
     */
    static boolean removedAtStart(GlobalConfig row, Set<String> definedCategories, Set<String> installedPlugins) {
        if (installedPlugins.contains(row.getCategory()) || !definedCategories.contains(row.getCategory())) {
            return false;
        }
        boolean timeout = ApiTimeoutManagerImpl.APITIMEOUT_GLOBAL_CONFIG_TYPE.equals(row.getCategory())
                || ApiTimeoutManagerImpl.CONFIGURABLE_TIMEOUT_GLOBAL_CONFIG_TYPE.equals(row.getCategory());
        return !timeout || installedPlugins.isEmpty() || Objects.equals(row.value(), row.getDefaultValue());
    }

    /**
     * Why a plugin's load is refused because a setting it declares ordinary was secret and holds secret values (the
     * names of its store rows, storedNames): those values would become clear. Null when no such setting.
     */
    static String noLongerSecretError(Collection<GlobalConfig> configs, String pluginId, Set<String> storedNames) {
        for (GlobalConfig c : configs) {
            if (pluginId.equals(c.getCategory()) && !c.isSecret() && storedNames.contains(c.getName())) {
                return String.format("the config %s was declared secret and holds secret values, which a version" +
                        " declaring it ordinary would make clear; empty its global value and delete each of its" +
                        " per-resource values (with the version that declares it secret loaded, or with none loaded)," +
                        " then load this version", c.getIdentity());
            }
        }
        return null;
    }

    /**
     * Why a plugin's load is refused because a setting it declares secret holds an ordinary value
     * (GlobalConfig.holdsOrdinaryValue), with the two ways on; null when none does. Reads only.
     */
    static String turnedSecretError(Collection<GlobalConfig> configs, String pluginId) {
        for (GlobalConfig c : configs) {
            if (pluginId.equals(c.getCategory()) && c.isSecret() && c.holdsOrdinaryValue()) {
                return String.format("the config %s is declared secret but holds an ordinary value, which would stay in" +
                        " clear; empty its global value and each per-resource value (an empty value or a delete) with" +
                        " the former version loaded, load this version and set them again, or declare a new secret" +
                        " setting and move the value in the plugin's own start code through the settings interface",
                        c.getIdentity());
            }
        }
        return null;
    }

    // the names of the settings of this category with a row in the secret store
    protected Set<String> secretStoreNames(String category) {
        return new HashSet<>(Q.New(PluginSecretConfigVO.class).select(PluginSecretConfigVO_.name)
                .eq(PluginSecretConfigVO_.category, category).listValues());
    }

    /**
     * The installed feature plugin a global config belongs to when that plugin's definitions are not loaded, null
     * otherwise: a config the node took from its database row alone at start whose category is the id of an installed
     * plugin (a plugin's config category is its id) not loaded yet, or whose load failed. Such a config is not written
     * (update, reset, per-resource update or delete): the node does not know whether it is secret. A config with a
     * definition is never one, and asks nothing of the database.
     */
    public String notLoadedPluginOf(GlobalConfig config) {
        return notLoadedPluginOf(config, this::installedPluginIds);
    }

    private String notLoadedPluginOf(GlobalConfig config, Supplier<Set<String>> installed) {
        if (!undefinedAtStart.contains(config.getIdentity()) || pluginConfigs.containsKey(config.getCategory())) {
            return null;
        }
        return installed.get().contains(config.getCategory()) ? config.getCategory() : null;
    }

    /**
     * Whether a config takes no value (GlobalConfig.refusesValue): no loaded definition declares it secret while the
     * store holds its values. For a config with a definition it answers false and asks nothing.
     */
    public boolean takesNoValue(GlobalConfig config) {
        return config.isUndefined() && !config.isSecret() && config.hasStoredSecret();
    }

    /**
     * The config of this identity the node knows, null when none: a config without a definition whose row is gone (the
     * plugin's data removed after its unload kept it known, keepAsUndefined) is dropped from memory and is none.
     */
    GlobalConfig knownConfig(String identity) {
        GlobalConfig c = allConfig.get(identity);
        return c == null || droppedWithoutRow(c) ? null : c;
    }

    // whether this is a config without a definition whose row is gone; such a one is dropped, its listener removed
    boolean droppedWithoutRow(GlobalConfig c) {
        if (!c.isUndefined() || rowExists(c)) {
            return false;
        }
        if (allConfig.remove(c.getIdentity(), c)) {
            undefinedAtStart.remove(c.getIdentity());
            c.dispose();
        }
        return true;
    }

    protected boolean rowExists(GlobalConfig c) {
        return c.reload() != null;
    }

    /**
     * Puts the configs a start or a plugin's load made into memory; a config without a definition one of them replaces
     * is disposed (its update listener removed), as an unload disposes a plugin's.
     */
    void putLoaded(Map<String, GlobalConfig> configs) {
        configs.forEach((identity, c) -> {
            GlobalConfig old = allConfig.put(identity, c);
            if (old != null && old != c && old.isUndefined()) {
                old.dispose();
            }
        });
    }

    /**
     * Whether the node knows this config from its database row alone: no loaded definition says whether it is secret.
     */
    public boolean hasNoDefinition(GlobalConfig config) {
        return undefinedAtStart.contains(config.getIdentity());
    }

    /**
     * Whether a per-resource value of a config with no loaded definition may still be deleted: the store holds its
     * values. Removing shows no value and is the way out.
     */
    public boolean removableWithoutDefinition(GlobalConfig config) {
        return config.isUndefined() && !config.isSecret() && config.hasStoredSecret();
    }

    /**
     * The installed plugin not loaded whose setting this write may not change, null when it may: every write, but an
     * empty value for a setting whose store holds values, which only removes them (the way out).
     */
    String notLoadedRefusal(GlobalConfig config, String value) {
        String plugin = notLoadedPluginOf(config);
        if (plugin == null || (value == null || value.isEmpty()) && takesNoValue(config)) {
            return null;
        }
        return plugin;
    }

    /**
     * The group of a feature plugin that hides an update to this value, null when the update can go on: the value is the
     * platform's default, which is stored already, while the plugin gives the setting another one.
     */
    DeclaredValues hiddenBy(GlobalConfig config, String value) {
        DeclaredValues declared = config.getDeclared();
        if (declared == null || !declared.isInEffect()) {
            return null;
        }
        // a value the setting does not take is refused as any other time
        DeclaredValues.checkUpdate(config, value);
        return config.isDefault(value) && !config.value().equals(config.normalized(value)) ? declared : null;
    }

    private ErrorCode hiddenRefusal(GlobalConfig config, String value) {
        DeclaredValues declared;
        try {
            declared = hiddenBy(config, value);
        } catch (GlobalConfigException e) {
            // the update refuses the value with its own error
            return null;
        }
        return declared == null ? null : argerr(ORG_ZSTACK_CORE_CONFIG_10006, "the global config[category:%s, name:%s]" +
                " already has the platform's default; the feature plugin %s gives it the value %s as long as the plugin" +
                " runs. Set another value or uninstall the plugin", config.getCategory(), config.getName(),
                declared.getPluginId(), config.value());
    }

    // the identities (category.name) of the settings with a row in the secret store
    protected Set<String> storedSecretIdentities() {
        Set<String> ids = new HashSet<>();
        for (Tuple t : SQL.New("select distinct s.category, s.name from PluginSecretConfigVO s", Tuple.class)
                .<Tuple>list()) {
            ids.add(GlobalConfig.produceIdentity(t.get(0, String.class), t.get(1, String.class)));
        }
        return ids;
    }


    protected Set<String> installedPluginIds() {
        return new HashSet<>(Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.id).listValues());
    }

    /**
     * The static valueOf(String) of a setting's type, by which a new value is checked to convert to that type, or null
     * when the type has none, which is warned of. A text needs no conversion: none for String, without a warning
     * (String has no valueOf(String)).
     */
    static Method valueOfMethod(String category, String name, Class<?> type, Consumer<String> warn) {
        if (type == String.class) {
            return null;
        }

        try {
            return type.getMethod("valueOf", String.class);
        } catch (Exception e) {
            warn.accept(String.format("GlobalConfig[category:%s, name:%s] specifies type[%s] which doesn't have a static valueOf() method, ignore this type",
                    category, name, type.getName()));
            return null;
        }
    }

    /**
     * Why a config declared secret may not be loaded, null when it may. The same rules the packer's config-secret
     * check applies, with the same texts: a secret config is a hot-loaded plugin's only (a platform XML or a
     * restart-taking plugin's XML, both loaded at start, is refused), of type java.lang.String, and gives no default
     * or value (the package would hold them in clear).
     */
    static String secretConfigLoadError(String identity, String type, String defaultValue, String value, boolean hotLoaded) {
        if (!hotLoaded) {
            return String.format("the config %s is declared secret; only a hot-loaded plugin's config may be", identity);
        }
        if (!String.class.getName().equals(type)) {
            return String.format("the config %s is declared secret and must be of type java.lang.String", identity);
        }
        if (notBlank(defaultValue) || notBlank(value)) {
            return String.format("the config %s is declared secret and may not give a default or a value:" +
                    " the package holds them in clear", identity);
        }
        return null;
    }

    /**
     * A submitted value as an error text shows it: the value itself, or the mark for a secret setting, whose value never
     * goes into an error (the API's answer, logged at WARN).
     */
    static String shown(GlobalConfig config, String value) {
        return config.isSecret() ? GlobalConfig.SECRET_MARK : value;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /**
     * The error a secret setting's value regex raises when the submitted value does not match. It names the config and
     * the pattern, never the refused value, so neither the error (the API's answer) nor the WARN that logs it holds the
     * secret.
     */
    static String secretRegexMismatchError(String category, String name, String regularExpression) {
        return String.format("the value of the secret config %s.%s doesn't match its validatorRegularExpression[%s]",
                category, name, regularExpression);
    }

    @Override
    public boolean start() {
        GlobalConfigInitializer initializer = new GlobalConfigInitializer();
        initializer.init();

        GuestOsHelper.getInstance().initGuestOsRelatedDb();

        return true;
    }

    @Override
    public boolean stop() {
        return true;
    }

    // identities of the global configs each feature plugin loaded at runtime brought
    private final Map<String, Set<String>> pluginConfigs = new ConcurrentHashMap<>();
    // identities the node took from database rows alone when it started: configs of feature plugins, which load later
    // and take them over, and rows no definition has any more
    private final Set<String> undefinedAtStart = ConcurrentHashMap.newKeySet();

    /**
     * Global configs of a feature plugin loaded at runtime. Values in the database stay when the plugin is unloaded
     * and are used when it is loaded again.
     */
    public synchronized void addPluginConfigs(String pluginId, List<File> xmlFiles, Collection<Class<?>> definitions,
                                              List<GlobalConfig> generated) {
        new GlobalConfigInitializer(pluginId, xmlFiles, definitions, generated).init();
    }

    /**
     * Identities of the global configs the load of a feature plugin added (featurePluginLoaded): the configs it
     * declares.
     */
    public Set<String> getPluginConfigs(String pluginId) {
        return Collections.unmodifiableSet(pluginConfigs.getOrDefault(pluginId, Collections.emptySet()));
    }

    /**
     * Whether a feature plugin loaded at runtime declares the global config of this identity.
     */
    public boolean isPluginConfig(String identity) {
        return pluginConfigs.values().stream().anyMatch(identities -> identities.contains(identity));
    }

    public synchronized void removePluginConfigs(String pluginId) {
        Set<String> identities = pluginConfigs.remove(pluginId);
        if (identities != null) {
            List<GlobalConfig> removed = identities.stream().map(allConfig::remove).filter(Objects::nonNull)
                    .collect(Collectors.toList());
            removed.forEach(GlobalConfig::dispose);
            keepAsUndefined(identities, removed.stream().map(GlobalConfig::getCategory).collect(Collectors.toSet()));
        }
    }

    /**
     * The database rows of the configs an unloaded plugin brought stay known to the node as configs without a
     * definition, as after a start: the refusals answer as designed and the removing writes work at once, also when
     * the plugin's next load is refused.
     */
    void keepAsUndefined(Set<String> identities, Set<String> categories) {
        for (GlobalConfig c : rowConfigs(categories)) {
            if (!identities.contains(c.getIdentity()) || allConfig.containsKey(c.getIdentity())) {
                continue;
            }
            c.setUndefined(true);
            startUndefined(c);
            allConfig.put(c.getIdentity(), c);
            undefinedAtStart.add(c.getIdentity());
        }
    }

    // the configs of the GlobalConfigVO rows of these categories, as the start reads them
    protected List<GlobalConfig> rowConfigs(Set<String> categories) {
        if (categories.isEmpty()) {
            return Collections.emptyList();
        }
        return Q.New(GlobalConfigVO.class).in(GlobalConfigVO_.category, categories).<GlobalConfigVO>list().stream()
                .map(GlobalConfig::valueOf).collect(Collectors.toList());
    }

    // as the start does with each config: wired, and listening to the updates other nodes make
    protected void startUndefined(GlobalConfig c) {
        c.wire(dbf, evtf);
        c.init();
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        addPluginConfigs(plugin.getId(), plugin.filesUnder(CONFIG_FOLDER + "/"),
                plugin.classesAnnotatedWith(GlobalConfigDefinition.class), Collections.emptyList());
        GuestOsHelper.getInstance().addPluginSystems(plugin);
    }

    @Override
    public void featurePluginActivated(LoadedFeaturePlugin plugin) {
        // several management nodes may load the plugin at the same time
        GLock lock = new GLock(GlobalConfigConstant.LOCK, GlobalConfigConstant.LOCK_TIMEOUT_SECONDS, dbf);
        lock.lock();
        try {
            GuestOsHelper.getInstance().syncPluginSystems();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        removePluginConfigs(plugin.getId());
        GuestOsHelper.getInstance().removePluginSystems(plugin.getId());
    }

    @Override
    public Map<String, GlobalConfig> getAllConfig() {
        return allConfig;
    }

    @Override
    public <T> T getConfigValue(String category, String name, Class<T> clz) {
        GlobalConfig c = allConfig.get(GlobalConfig.produceIdentity(category, name));
        DebugUtils.Assert(c!=null, String.format("cannot find GlobalConfig[category:%s, name:%s]", category, name));
        return c.value(clz);
    }

    /**
     * do not use it until support multi management node
     *
     * @param vo
     * @return
     */
    @Override
    @Deprecated
    public GlobalConfig createGlobalConfig(GlobalConfigVO vo) {
        vo = dbf.persistAndRefresh(vo);
        GlobalConfig c = GlobalConfig.valueOf(vo);
        allConfig.put(GlobalConfig.produceIdentity(vo.getCategory(), vo.getName()), c);
        return c;
    }

    /**
     * do not use it until support multi management node
     *
     * @param category
     * @param name
     * @param value
     * @return
     */
    @Override
    @Deprecated
    public String updateConfig(String category, String name, String value) {
        GlobalConfig c = allConfig.get(GlobalConfig.produceIdentity(category,name));
        DebugUtils.Assert(c != null, String.format("cannot find GlobalConfig[category:%s, name:%s]", category, name));
        c.updateValue(value);
        return c.value();
    }
}
