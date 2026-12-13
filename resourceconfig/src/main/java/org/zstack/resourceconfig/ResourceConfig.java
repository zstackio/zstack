package org.zstack.resourceconfig;

import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.EventCallback;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.config.*;
import org.zstack.core.db.*;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.vo.ResourceVO;
import org.zstack.header.vo.ResourceVO_;
import org.zstack.utils.TypeUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import javax.persistence.LockModeType;
import javax.persistence.Tuple;
import java.util.*;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.CollectionDSL.e;
import static org.zstack.utils.CollectionDSL.map;
import static org.zstack.utils.StringDSL.s;
import static org.zstack.resourceconfig.ResourceConfigCanonicalEvents.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by MaJin on 2019/2/23.
 */

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class ResourceConfig {
    private static final CLogger logger = Utils.getLogger(ResourceConfig.class);

    @Autowired
    private DatabaseFacade dbf;

    @Autowired
    private EventFacade evtf;

    protected GlobalConfig globalConfig;
    private List<Class> resourceClasses;
    private Map<String, ResourceConfigGetter> configGetter = new HashMap<>();
    private List<ResourceConfigUpdateExtensionPoint> localUpdateExtensions = new ArrayList<>();
    private List<ResourceConfigUpdateExtensionPoint> updateExtensions = new ArrayList<>();
    private List<ResourceConfigDeleteExtensionPoint> localDeleteExtensions = new ArrayList<>();
    private List<ResourceConfigDeleteExtensionPoint> deleteExtensions = new ArrayList<>();
    private List<ResourceConfigValidatorExtensionPoint> validatorExtensions = new ArrayList<>();
    // what init() subscribed to the changes made on other management nodes
    private EventCallback updateListener;
    private EventCallback deleteListener;

    public static ResourceConfig valueOf(GlobalConfig globalConfig, BindResourceConfig bindInfo) {
        ResourceConfig result = new ResourceConfig();
        result.globalConfig = globalConfig;
        result.resourceClasses = Arrays.asList(bindInfo.value());
        return result;
    }

    void wire(DatabaseFacade dbf, EventFacade evtf) {
        this.dbf = dbf;
        this.evtf = evtf;
    }

    public void installLocalUpdateExtension(ResourceConfigUpdateExtensionPoint ext) {
        localUpdateExtensions.add(ext);
    }

    public void installUpdateExtension(ResourceConfigUpdateExtensionPoint ext) {
        updateExtensions.add(ext);
    }

    public void installLocalDeleteExtension(ResourceConfigDeleteExtensionPoint ext) {
        localDeleteExtensions.add(ext);
    }

    public void installDeleteExtension(ResourceConfigDeleteExtensionPoint ext) {
        deleteExtensions.add(ext);
    }

    public void installValidatorExtension(ResourceConfigValidatorExtensionPoint ext) {
        validatorExtensions.add(ext);
    }

    public void validateOnly(String newValue) {
        String oldValue = globalConfig.value();
        globalConfig.getValidators().forEach(it ->
                it.validateGlobalConfig(globalConfig.getCategory(), globalConfig.getName(), oldValue, newValue));
    }

    public void validateNewValue(String resourceUuid, String newValue) {
        String originValue = loadConfigValue(resourceUuid);
        String oldValue = originValue == null ? globalConfig.value() : originValue;

        globalConfig.getValidators().forEach(it ->
                it.validateGlobalConfig(globalConfig.getCategory(), globalConfig.getName(), oldValue, newValue));
        validatorExtensions.forEach(it -> it.validateResourceConfig(resourceUuid, oldValue, newValue));
    }

    public void updateValue(String resourceUuid, String newValue) {
        String resourceType = getResourceType(resourceUuid);
        updateValue(resourceUuid, resourceType, newValue, true);
    }

    public void deleteValue(String resourceUuid) {
        String resourceType = getResourceType(resourceUuid);
        deleteValue(resourceUuid, resourceType, true);
    }

    public <T> T defaultValue(Class<T> clz) {
        return globalConfig.value(clz);
    }

    public <T> T getResourceConfigValue(String resourceUuid, Class<T> clz) {
        String value = getResourceConfigValue(resourceUuid);
        return TypeUtils.stringToValue(value, clz);
    }

    public <T> Map<String, T> getResourceConfigValues(List<String> resourceUuids, Class<T> clz) {
        Map<String, T> values = new HashMap<>();
        getResourceConfigValues(resourceUuids).forEach((key, value) -> values.put(key, TypeUtils.stringToValue(value, clz)));
        return values;
    }

    void init() {
        installEventTrigger();
        initResourceConfigNodes();
    }

    /**
     * Takes back the callbacks init() installed, when a feature plugin that bound this config is unloaded.
     */
    void uninstall() {
        if (updateListener != null) {
            evtf.off(updateListener);
            updateListener = null;
        }
        if (deleteListener != null) {
            evtf.off(deleteListener);
            deleteListener = null;
        }
    }

    private void installEventTrigger() {
        updateListener = new EventCallback() {
            @Override
            public void run(Map tokens, Object data) {
                String nodeUuid = (String) tokens.get("nodeUuid");
                if (Platform.getManagementServerId().equals(nodeUuid)) {
                    return;
                }

                UpdateEvent evt = (UpdateEvent) data;
                // re-read the new value: from the store for a secret setting (the row holds only the mark), from the
                // row otherwise, as loadConfigValue does for each
                String newValue = loadConfigValue(evt.getResourceUuid());

                updateValue(evt.getResourceUuid(), evt.getResourceType(), newValue, false);
                logger.info(String.format("ResourceConfig [resourceUuid:%s, category:%s, name:%s] was updated in other" +
                                " management node[uuid:%s], in line with that change, updated ours. %s --> %s",
                        evt.getResourceUuid(), globalConfig.getCategory(), globalConfig.getName(), nodeUuid,
                        eventValue(evt.getOldValue()), eventValue(newValue)));
            }
        };
        evtf.on(s(ResourceConfigCanonicalEvents.UPDATE_EVENT_PATH).formatByMap(map(
                e("category", globalConfig.getCategory()),
                e("name", globalConfig.getName())
        )), updateListener);

        deleteListener = new EventCallback() {
            @Override
            public void run(Map tokens, Object data) {
                String nodeUuid = (String) tokens.get("nodeUuid");
                if (Platform.getManagementServerId().equals(nodeUuid)) {
                    return;
                }

                DeleteEvent evt = (DeleteEvent) data;
                deleteValue(evt.getResourceUuid(), evt.getResourceType(), false);
                logger.info(String.format("ResourceConfig[resourceUuid: %s category: %s, name: %s] was deleted from" +
                                " other management node[uuid:%s], in line with that change, deleted ours.",
                        evt.getResourceUuid(), globalConfig.getCategory(), globalConfig.getName(), nodeUuid));
            }
        };
        evtf.on(s(ResourceConfigCanonicalEvents.DELETE_EVENT_PATH).formatByMap(map(
                e("category", globalConfig.getCategory()),
                e("name", globalConfig.getName())
        )), deleteListener);
    }

    private void initResourceConfigNodes() {
        for (int i = 0; i < resourceClasses.size(); i++) {
            Class clz = resourceClasses.get(i);
            ResourceConfigGetter getter = new ResourceConfigGetter();
            getter.init(resourceClasses.subList(i, resourceClasses.size()));
            configGetter.put(clz.getSimpleName(), getter);
        }
    }

    private void updateValue(String resourceUuid, String resourceType, String newValue, boolean localUpdate) {
        String originValue = loadConfigValue(resourceUuid);
        String oldValue = originValue == null ? globalConfig.value() : originValue;

        if (localUpdate) {
            globalConfig.getValidators().forEach(it ->
                    it.validateGlobalConfig(globalConfig.getCategory(), globalConfig.getName(), oldValue, newValue));
            validatorExtensions.forEach(it -> it.validateResourceConfig(resourceUuid, oldValue, newValue));
            updateValueInDb(resourceUuid, resourceType, newValue);
            localUpdateExtensions.forEach(it -> it.updateResourceConfig(this, resourceUuid, resourceType, oldValue, newValue));
        }

        updateExtensions.forEach(it -> it.updateResourceConfig(this, resourceUuid, resourceType, oldValue, newValue));

        if (localUpdate) {
            UpdateEvent evt = new UpdateEvent();
            evt.setResourceUuid(resourceUuid);
            // the canonical update event carries the mark for a secret setting, never the clear value; the listeners
            // above still saw the clear old and new values, as for an ordinary setting
            evt.setOldValue(eventValue(oldValue));
            evtf.fire(makeUpdateEventPath(), evt);
        }

        logger.debug(String.format("updated resource config[resourceUuid:%s, resourceType:%s, category:%s, name:%s]: %s to %s",
                resourceUuid, resourceType, globalConfig.getCategory(), globalConfig.getName(),
                eventValue(oldValue), eventValue(newValue)));
    }

    private void deleteValue(String resourceUuid, String resourceType, boolean localDelete) {
        String originValue = loadConfigValue(resourceUuid);
        String oldValue = originValue == null ? globalConfig.value() : originValue;

        if (localDelete) {
            deleteInDb(resourceUuid);
            localDeleteExtensions.forEach(it -> it.deleteResourceConfig(this, resourceUuid, resourceType, originValue));
        }

        deleteExtensions.forEach(it -> it.deleteResourceConfig(this, resourceUuid, resourceType, originValue));

        if (localDelete) {
            DeleteEvent evt = new DeleteEvent();
            evt.setResourceUuid(resourceUuid);
            evt.setResourceType(resourceType);
            // the canonical delete event carries the mark for a secret setting, never the clear value
            evt.setOldValue(eventValue(oldValue));
            evtf.fire(makeDeleteEventPath(), evt);
        }

        logger.debug(String.format("deleted resource config[resourceUuid:%s, resourceType:%s, category:%s, name:%s]",
                resourceUuid, resourceType, globalConfig.getCategory(), globalConfig.getName()));
    }

    @Transactional(readOnly = true)
    protected String getResourceConfigValue(String resourceUuid) {
        String resourceType = Q.New(ResourceVO.class).select(ResourceVO_.resourceType).eq(ResourceVO_.uuid, resourceUuid).findValue();
        if (resourceType == null) {
            logger.warn(String.format("no resource[uuid:%s] found, cannot get it's resource config," +
                    " use global config instead", resourceUuid));
            return globalConfig.value();
        }

        ResourceConfigGetter getter = configGetter.get(resourceType);
        if (getter == null) {
            logger.warn(String.format("resource[uuid:%s, type:%s] is not bound to global config[category:%s, name:%s]," +
                    " use global config instead", resourceUuid, resourceType, globalConfig.getCategory(), globalConfig.getName()));
            return globalConfig.value();
        }

        return getter.getResourceConfigValue(resourceUuid);
    }

    @Transactional(readOnly = true)
    protected Map<String, String> getResourceConfigValues(List<String> resourceUuids) {
        Map<String, String> valuesByResourceUuids = new HashMap<>();

        if (resourceUuids.isEmpty()) {
            return valuesByResourceUuids;
        }

        List<Tuple> resourceTypeUuidPairs = Q.New(ResourceVO.class).select(ResourceVO_.resourceType, ResourceVO_.uuid)
                .in(ResourceVO_.uuid, resourceUuids).listTuple();

        if (resourceTypeUuidPairs.isEmpty()) {
            logger.warn("no resource found, cannot get it's resource config, use global config instead");

            resourceUuids.forEach(it -> valuesByResourceUuids.put(it, globalConfig.value()));
            return valuesByResourceUuids;
        }

        resourceUuids.removeAll(resourceTypeUuidPairs.stream().map(it -> it.get(1, String.class)).collect(Collectors.toSet()));
        resourceUuids.forEach(it -> valuesByResourceUuids.put(it, globalConfig.value()));

        Map<String, List<String>> typeByResourceUuids = groupResourceUuidsByType(resourceTypeUuidPairs);

        if (typeByResourceUuids.keySet().size() >= 2) {
            throw new OperationFailureException(
                    operr(ORG_ZSTACK_RESOURCECONFIG_10000, "resources has inconsistent resourceTypes. Details: %s", typeByResourceUuids.toString()));
        }

        typeByResourceUuids.forEach((resourceType, resUuids) -> {
            ResourceConfigGetter getter = configGetter.get(resourceType);
            if (getter == null) {
                logger.warn(String.format("resource[type:%s] is not bound to global config[category:%s, name:%s]," +
                        " use global config instead", resourceType, globalConfig.getCategory(), globalConfig.getName()));

                resUuids.forEach(uuid -> valuesByResourceUuids.put(uuid, globalConfig.value()));
                return;
            }
            valuesByResourceUuids.putAll(getter.getResourceConfigValues(resUuids));
        });

        return valuesByResourceUuids;
    }

    private Map<String, List<String>> groupResourceUuidsByType(List<Tuple> resourceTypeUuidPairs) {
        return resourceTypeUuidPairs.stream().collect(Collectors.groupingBy(pair -> pair.get(0, String.class),
                Collectors.mapping(pair -> pair.get(1, String.class), Collectors.toList())));
    }

    public List<ResourceConfigInventory> getEffectiveResourceConfigs(String resourceUuid) {
        String resourceType = Q.New(ResourceVO.class).select(ResourceVO_.resourceType).eq(ResourceVO_.uuid, resourceUuid).findValue();
        if (resourceType == null) {
            logger.warn(String.format("no resource[uuid:%s] found, cannot get it's resource config," +
                    " use global config instead", resourceUuid));
            return Collections.emptyList();
        }

        ResourceConfigGetter getter = configGetter.get(resourceType);
        if (getter == null) {
            logger.warn(String.format("resource[uuid:%s, type:%s] is not bound to global config[category:%s, name:%s]," +
                    " use global config instead", resourceUuid, resourceType, globalConfig.getCategory(), globalConfig.getName()));
            return Collections.emptyList();
        }

        return getter.getConnectedResourceConfigs(resourceUuid);
    }

    private class ResourceConfigGetter {
        String resourceType;
        List<String> parentTypeSql = new ArrayList<>();
        List<String> parentResourceUuidPairsSql = new ArrayList<>();

        private String getResourceConfigValue(String resourceUuid) {
            String v = loadConfigValue(resourceUuid);
            if (v != null) {
                return v;
            }

            for (String sql : parentTypeSql) {
                String resUuid = loadParentUuid(sql, resourceUuid);
                if (resUuid == null) {
                    continue;
                }

                v = loadConfigValue(resUuid);
                if (v != null) {
                    return v;
                }
            }

            return globalConfig.value();
        }

        private Map<String, String> getResourceConfigValues(List<String> resourceUuids) {
            Map<String, String> valuesByResourceUuids = new HashMap<>();

            loadResourceUuidsAndValues(resourceUuids).forEach(it -> valuesByResourceUuids.put(it.get(0, String.class), it.get(1, String.class)));
            resourceUuids.removeAll(valuesByResourceUuids.keySet());

            for (String sql : parentResourceUuidPairsSql) {
                List<Tuple> parentResourceUuidPairs = loadParentUuidPairs(sql, resourceUuids);
                if (parentResourceUuidPairs.isEmpty()) {
                    continue;
                }

                Map<String, List<String>> parentUuidAndResourceUuids = parentResourceUuidPairs.stream()
                        .collect(Collectors.groupingBy(tuple -> tuple.get(0, String.class),
                                Collectors.mapping(tuple -> tuple.get(1, String.class), Collectors.toList())));

                loadResourceUuidsAndValues(new ArrayList<>(parentUuidAndResourceUuids.keySet())).forEach(tuple -> {
                    if (parentUuidAndResourceUuids.containsKey(tuple.get(0, String.class))) {
                        List<String> uuids = parentUuidAndResourceUuids.get(tuple.get(0, String.class));
                        uuids.forEach(resourceUuid -> valuesByResourceUuids.put(resourceUuid, tuple.get(1, String.class)));
                        resourceUuids.removeAll(uuids);
                    }
                });
            }

            resourceUuids.forEach(it -> valuesByResourceUuids.put(it, globalConfig.value()));
            return valuesByResourceUuids;
        }

        private List<ResourceConfigInventory> getConnectedResourceConfigs(String resourceUuid) {
            List<ResourceConfigInventory> results = new ArrayList<>();
            Optional.ofNullable(loadConfig(resourceUuid)).ifPresent(it ->
                    results.add(ResourceConfigInventory.valueOf(it)));
            for (String sql : parentTypeSql) {
                String resUuid = SQL.New(String.format(sql, resourceUuid), String.class).find();
                if (resUuid == null) {
                    continue;
                }

                Optional.ofNullable(loadConfig(resUuid)).ifPresent(it ->
                        results.add(ResourceConfigInventory.valueOf(it)));
            }
            return results;
        }

        private void init(List<Class> connectedClasses) {
            ResourceConfigGetter getter = new ResourceConfigGetter();
            Class resourceClass = connectedClasses.get(0);
            for (Class parentClass : connectedClasses.subList(1, connectedClasses.size())) {
                Optional.ofNullable(DBGraph.findVerticesWithSmallestWeight(resourceClass, parentClass)).ifPresent(vertex ->
                        parentTypeSql.add(vertex.toSQL("uuid", SimpleQuery.Op.EQ, "'%s'")));
            }

            for (Class parentClass : connectedClasses.subList(1, connectedClasses.size())) {
                Optional.ofNullable(DBGraph.findVerticesWithSmallestWeight(resourceClass, parentClass)).ifPresent(vertex ->
                        parentResourceUuidPairsSql.add(vertex.toBidirectionalSQL("uuid", SimpleQuery.Op.IN, "(%s)")));
            }

            getter.resourceType = resourceClass.getSimpleName();
        }
    }

    @Transactional
    protected void updateValueInDb(String resourceUuid, String resourceType, String newValue) {
        if (globalConfig.isSecret()) {
            // mark into the ResourceConfigVO row, clear value into the store, in this one transaction
            writeSecretResourceValue(resourceUuid, resourceType, newValue);
            return;
        }

        ResourceConfigVO vo = loadConfig(resourceUuid);
        if (vo != null) {
            vo.setValue(newValue);
            dbf.getEntityManager().merge(vo);
            return;
        }

        vo = new ResourceConfigVO();
        vo.setUuid(Platform.getUuid());
        vo.setCategory(globalConfig.getCategory());
        vo.setName(globalConfig.getName());
        vo.setValue(newValue);
        vo.setDescription(globalConfig.getDescription());
        vo.setResourceUuid(resourceUuid);
        vo.setResourceType(resourceType);
        dbf.getEntityManager().persist(vo);
    }

    @Transactional
    protected void deleteInDb(String resourceUuid) {
        // the ResourceConfigVO row and, for a secret setting, the store row commit or roll back together: without one
        // transaction a half-done delete could orphan the clear secret in the store for a later clear read
        deleteRows(resourceUuid);
    }

    void deleteRows(String resourceUuid) {
        deleteResourceRow(resourceUuid);
        if (globalConfig.isSecret()) {
            deleteSecretResourceStore(resourceUuid);
        }
    }

    protected void deleteResourceRow(String resourceUuid) {
        SQL.New(ResourceConfigVO.class).eq(ResourceConfigVO_.resourceUuid, resourceUuid)
                .eq(ResourceConfigVO_.name, globalConfig.getName())
                .eq(ResourceConfigVO_.category, globalConfig.getCategory())
                .delete();
    }

    private String getResourceType(String resourceUuid) {
        String resourceType = Q.New(ResourceVO.class).eq(ResourceVO_.uuid, resourceUuid).select(ResourceVO_.resourceType).findValue();
        if (resourceType == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_RESOURCECONFIG_10001, "cannot find resource[uuid: %s]", resourceUuid));
        }

        if (!configGetter.containsKey(resourceType)) {
            throw new OperationFailureException(operr(ORG_ZSTACK_RESOURCECONFIG_10002, "ResourceConfig [category:%s, name:%s]" +
                    " cannot bind to resourceType: %s", globalConfig.getCategory(), globalConfig.getName(), resourceType));
        }
        return resourceType;
    }

    // the value a canonical update or delete event, or the config's own log line, carries: the mark for a secret
    // setting, never the clear value
    private String eventValue(String clearValue) {
        return globalConfig.isSecret() ? GlobalConfig.SECRET_MARK : clearValue;
    }

    String makeUpdateEventPath() {
        return s(ResourceConfigCanonicalEvents.UPDATE_EVENT_PATH).formatByMap(map(
                e("nodeUuid", Platform.getManagementServerId()),
                e("category", globalConfig.getCategory()),
                e("name", globalConfig.getName())
        ));
    }

    String makeDeleteEventPath() {
        return s(ResourceConfigCanonicalEvents.UPDATE_EVENT_PATH).formatByMap(map(
                e("nodeUuid", Platform.getManagementServerId()),
                e("category", globalConfig.getCategory()),
                e("name", globalConfig.getName())
        ));
    }

    ResourceConfigVO loadConfig(String resourceUuid) {
        return Q.New(ResourceConfigVO.class)
                .eq(ResourceConfigVO_.name, globalConfig.getName())
                .eq(ResourceConfigVO_.category, globalConfig.getCategory())
                .eq(ResourceConfigVO_.resourceUuid, resourceUuid)
                .find();
    }

    public boolean resourceConfigCreated(String resourceUuid) {
        return Q.New(ResourceConfigVO.class)
                .eq(ResourceConfigVO_.name, globalConfig.getName())
                .eq(ResourceConfigVO_.category, globalConfig.getCategory())
                .eq(ResourceConfigVO_.resourceUuid, resourceUuid)
                .isExists();
    }

    private String loadConfigValue(String resourceUuid) {
        // for a secret setting the clear value lives in the store; the ResourceConfigVO row holds only the mark, or
        // still the value it held before the setting was declared secret, until the install that did so moves it
        if (globalConfig.isSecret()) {
            String stored = readSecretStoreValue(resourceUuid);
            return stored != null ? stored : unmoved(readRowValue(resourceUuid));
        }
        return readRowValue(resourceUuid);
    }

    protected String readRowValue(String resourceUuid) {
        return Q.New(ResourceConfigVO.class).select(ResourceConfigVO_.value)
                .eq(ResourceConfigVO_.name, globalConfig.getName())
                .eq(ResourceConfigVO_.category, globalConfig.getCategory())
                .eq(ResourceConfigVO_.resourceUuid, resourceUuid)
                .findValue();
    }

    // a secret setting's row value not moved into the store yet, null for the mark or nothing (not set)
    private static String unmoved(String rowValue) {
        return rowValue == null || rowValue.isEmpty() || GlobalConfig.SECRET_MARK.equals(rowValue) ? null : rowValue;
    }

    private List<Tuple> loadResourceUuidsAndValues(List<String> resourceUuids) {
        if (globalConfig.isSecret()) {
            List<Tuple> values = new ArrayList<>(readSecretStoreValues(resourceUuids));
            Set<String> stored = values.stream().map(t -> t.get(0, String.class)).collect(Collectors.toSet());
            List<String> rest = resourceUuids.stream().filter(u -> !stored.contains(u)).collect(Collectors.toList());
            if (!rest.isEmpty()) {
                readRowValues(rest).stream().filter(t -> unmoved(t.get(1, String.class)) != null).forEach(values::add);
            }
            return values;
        }
        return readRowValues(resourceUuids);
    }

    protected List<Tuple> readRowValues(List<String> resourceUuids) {
        return Q.New(ResourceConfigVO.class)
                .select(ResourceConfigVO_.resourceUuid, ResourceConfigVO_.value)
                .eq(ResourceConfigVO_.name, globalConfig.getName())
                .eq(ResourceConfigVO_.category, globalConfig.getCategory())
                .in(ResourceConfigVO_.resourceUuid, resourceUuids).listTuple();
    }

    // the clear value of this per-resource secret setting from the store, null when none is set for the resource
    protected String readSecretStoreValue(String resourceUuid) {
        return Q.New(PluginSecretConfigVO.class).select(PluginSecretConfigVO_.value)
                .eq(PluginSecretConfigVO_.name, globalConfig.getName())
                .eq(PluginSecretConfigVO_.category, globalConfig.getCategory())
                .eq(PluginSecretConfigVO_.resourceUuid, resourceUuid)
                .findValue();
    }

    protected List<Tuple> readSecretStoreValues(List<String> resourceUuids) {
        return Q.New(PluginSecretConfigVO.class)
                .select(PluginSecretConfigVO_.resourceUuid, PluginSecretConfigVO_.value)
                .eq(PluginSecretConfigVO_.name, globalConfig.getName())
                .eq(PluginSecretConfigVO_.category, globalConfig.getCategory())
                .in(PluginSecretConfigVO_.resourceUuid, resourceUuids).listTuple();
    }

    List<Class> getResourceClasses() {
        return resourceClasses;
    }

    // the uuid of a parent resource that may carry this config, by the getter's parent SQL; null when none
    String loadParentUuid(String sql, String resourceUuid) {
        return SQL.New(String.format(sql, resourceUuid), String.class).find();
    }

    // (parentUuid, resourceUuid) pairs of the resources whose parent may carry this config, by the getter's batch SQL
    List<Tuple> loadParentUuidPairs(String sql, List<String> resourceUuids) {
        return SQL.New(String.format(sql, "'" + String.join("','", resourceUuids) + "'"), Tuple.class).list();
    }

    // the mark into the ResourceConfigVO row, the clear value into the store; called in updateValueInDb's transaction
    protected void writeSecretResourceValue(String resourceUuid, String resourceType, String clearValue) {
        lockSettingRow();
        writeSecretResourceRow(resourceUuid, resourceType, GlobalConfig.SECRET_MARK);
        writeSecretResourceStoreValue(resourceUuid, resourceType, clearValue);
    }

    // the ResourceConfigVO row of a secret setting: it holds the mark, never the value
    /**
     * Locks the setting's GlobalConfigVO row, first in a secret write's transaction (as GlobalConfig does for the
     * global value): two nodes writing the setting at once take turns, so the second finds the first's store row.
     */
    protected void lockSettingRow() {
        dbf.getEntityManager().createQuery("select c from GlobalConfigVO c where c.category = :category" +
                " and c.name = :name", GlobalConfigVO.class)
                .setParameter("category", globalConfig.getCategory()).setParameter("name", globalConfig.getName())
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    }

    protected void writeSecretResourceRow(String resourceUuid, String resourceType, String rowValue) {
        ResourceConfigVO vo = loadConfig(resourceUuid);
        if (vo != null) {
            vo.setValue(rowValue);
            dbf.getEntityManager().merge(vo);
            return;
        }

        vo = new ResourceConfigVO();
        vo.setUuid(Platform.getUuid());
        vo.setCategory(globalConfig.getCategory());
        vo.setName(globalConfig.getName());
        vo.setValue(rowValue);
        vo.setDescription(globalConfig.getDescription());
        vo.setResourceUuid(resourceUuid);
        vo.setResourceType(resourceType);
        dbf.getEntityManager().persist(vo);
    }

    // under the setting's lock (lockSettingRow); the row is read locked, so the latest committed one is seen
    protected void writeSecretResourceStoreValue(String resourceUuid, String resourceType, String clearValue) {
        List<PluginSecretConfigVO> rows = dbf.getEntityManager().createQuery("select s from PluginSecretConfigVO s" +
                " where s.category = :category and s.name = :name and s.resourceKey = :key", PluginSecretConfigVO.class)
                .setParameter("category", globalConfig.getCategory()).setParameter("name", globalConfig.getName())
                .setParameter("key", resourceUuid).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        PluginSecretConfigVO vo = rows.isEmpty() ? null : rows.get(0);
        if (vo != null) {
            vo.setValue(clearValue);
            dbf.getEntityManager().merge(vo);
            return;
        }

        vo = new PluginSecretConfigVO();
        vo.setUuid(Platform.getUuid());
        vo.setCategory(globalConfig.getCategory());
        vo.setName(globalConfig.getName());
        vo.setResourceUuid(resourceUuid);
        vo.setResourceType(resourceType);
        vo.setValue(clearValue);
        dbf.getEntityManager().persist(vo);
    }

    protected void deleteSecretResourceStore(String resourceUuid) {
        SQL.New(PluginSecretConfigVO.class).eq(PluginSecretConfigVO_.resourceUuid, resourceUuid)
                .eq(PluginSecretConfigVO_.name, globalConfig.getName())
                .eq(PluginSecretConfigVO_.category, globalConfig.getCategory())
                .delete();
    }
}
