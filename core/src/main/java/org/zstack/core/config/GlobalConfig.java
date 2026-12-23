package org.zstack.core.config;

import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.EventCallback;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.config.GlobalConfigCanonicalEvents.UpdateEvent;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SQLBatch;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.db.SimpleQuery.Op;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.DebugUtils;
import org.zstack.utils.TypeUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.data.StringTemplate;
import org.zstack.utils.function.ForEachFunction;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import javax.persistence.LockModeType;
import javax.persistence.Tuple;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.CollectionDSL.e;
import static org.zstack.utils.CollectionDSL.map;
import static org.zstack.utils.StringDSL.s;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 */
@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class GlobalConfig {
    private static final CLogger logger = Utils.getLogger(GlobalConfig.class);

    // the mark the platform's own setting row of a secret setting holds in place of the value; the one mask text of
    // the plan, as LogSafeGson and AuditDumpMasker print it
    public static final String SECRET_MARK = "*****";
    private static final Pattern SECRET_NAME = Pattern.compile(".*(password|secret|token)", Pattern.CASE_INSENSITIVE);

    private String name;
    private String category;
    private String description;
    private String type;
    private String validatorRegularExpression;
    private String defaultValue;
    private volatile String value;
    // the group of other defaults that a loaded feature plugin declares and this setting is in, null for none
    private transient volatile DeclaredValues declared;
    // the reads of a secret's store row that set its value on this node (takeStoredValue), counted under its monitor
    private transient int storeReads;
    private boolean linked;
    // declared by a hot-loaded plugin's XML (<secret>true</secret>): the value is kept in PluginSecretConfigVO and the
    // platform's GlobalConfigVO/ResourceConfigVO row holds only the mark. false for every platform and ordinary setting
    private boolean secret;
    // taken by the node from its database row alone at start: no loaded definition says whether it is secret
    private transient boolean undefined;
    private transient List<GlobalConfigUpdateExtensionPoint> updateExtensions = new ArrayList<>();
    private transient List<GlobalConfigBeforeUpdateExtensionPoint> beforeUpdateExtensions = new ArrayList<>();
    private transient List<GlobalConfigBeforeResetExtensionPoint> beforeResetExtensions = new ArrayList<>();
    private transient List<GlobalConfigValidatorExtensionPoint> validators = new ArrayList<>();
    private transient List<GlobalConfigQueryExtensionPoint> queryExtensions = new ArrayList<>();
    private transient List<GlobalConfigUpdateExtensionPoint> localUpdateExtensions = new ArrayList<>();
    private transient List<GlobalConfigBeforeUpdateExtensionPoint> localBeforeUpdateExtensions = new ArrayList<>();
    private transient BiConsumer<Object, Boolean> localUpdateExecutor;
    private GlobalConfigDef configDef;

    private static Map<String, String> propertiesMap = new HashMap<>();
    static {
        boolean noTrim = System.getProperty("DoNotTrimPropertyFile") != null;
        for (final String name : System.getProperties().stringPropertyNames()) {
            String value = System.getProperty(name);
            if (!noTrim) {
                value = value.trim();
            }
            propertiesMap.put(name, value);
        }
    }

    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private EventFacade evtf;
    // what init() subscribed to the updates made on other management nodes
    private transient EventCallback updateListener;

    public EventFacade getEvtf() {
        return evtf;
    }

    void wire(DatabaseFacade dbf, EventFacade evtf) {
        this.dbf = dbf;
        this.evtf = evtf;
    }

    // the text of error and debug lines: a secret setting's value is the mark when set, never the clear value
    @Override
    public String toString() {
        return JSONObjectUtil.toJsonString(map(
                e("name", name),
                e("category", category),
                e("type", type),
                e("description", description),
                e("defaultValue", defaultValue),
                e("value", isSecret() && value != null && !value.isEmpty() ? SECRET_MARK : value),
                e("validatorRegularExpression", validatorRegularExpression)
        ));
    }

    public void normalize() {
        if (type == null) {
            // means String, no need to normalize
            return;
        }

        // for bug: http://dev.zstack.io/browse/ZSTAC-8753
        DebugUtils.Assert(value != null, String.format("value cannot be null, category: %s, name: %s", category, name));

        value = normalized(value);
    }

    // a value in the form the type of this setting gives it
    String normalized(String v) {
        if (type == null || v == null) {
            return v;
        }

        try {
            Class<?> clz = Class.forName(type);
            return TypeUtils.stringToValue(v, clz).toString();
        } catch (ClassNotFoundException e) {
            throw new CloudRuntimeException(e);
        }
    }

    boolean isDefault(String v) {
        return TypeUtils.nullSafeEquals(v, defaultValue)
                || TypeUtils.nullSafeEquals(normalized(v), normalized(defaultValue));
    }

    public GlobalConfig(String category, String name) {
        this.category = category;
        this.name = name;
    }

    GlobalConfig() {
    }

    GlobalConfig copy(GlobalConfig g){
        setName(g.getName());
        setCategory(g.getCategory());
        setDescription(g.getDescription());
        setType(g.getType());
        setValidatorRegularExpression(g.getValidatorRegularExpression());
        setDefaultValue(g.getDefaultValue());
        setValue(g.value());
        setLinked(g.isLinked());
        setSecret(g.isSecret());

        validators = new ArrayList<>();
        queryExtensions = new ArrayList<>();
        updateExtensions = new ArrayList<>();
        localUpdateExtensions = new ArrayList<>();
        beforeUpdateExtensions = new ArrayList<>();

        updateExtensions.addAll(g.getUpdateExtensions());
        beforeUpdateExtensions.addAll(g.getBeforeUpdateExtensions());
        localUpdateExtensions.addAll(g.getLocalUpdateExtensions());
        beforeResetExtensions.addAll(g.getBeforeResetExtensions());
        validators.addAll(g.getValidators());
        queryExtensions.addAll(g.getQueryExtensions());
        configDef = g.getConfigDef();
        localUpdateExecutor = g.localUpdateExecutor;
        return this;
    }

    /**
     * Re-reads the new value a remote node wrote and applies it to the in-memory value, writing no database row. For a
     * secret setting the clear value is re-read from the store, as the row holds only the mark (no store row, after a
     * clear or a reset: the empty string, as the writing node and a node that loads later hold); otherwise from the row.
     */
    void applyRemoteUpdate() {
        String newValue;
        if (isSecret()) {
            String stored = loadSecretValue();
            newValue = stored == null ? "" : stored;
        } else {
            newValue = loadRowValue();
        }
        update(newValue, false);
    }

    String makeUpdateEventPath() {
        return s(GlobalConfigCanonicalEvents.UPDATE_EVENT_PATH).formatByMap(map(
                e("nodeUuid", Platform.getManagementServerId()),
                e("category", category),
                e("name", name)
        ));
    }

    public GlobalConfigVO reload() {
        SimpleQuery<GlobalConfigVO> q = dbf.createQuery(GlobalConfigVO.class);
        q.add(GlobalConfigVO_.category, Op.EQ, category);
        q.add(GlobalConfigVO_.name, Op.EQ, name);
        return q.find();
    }

    public void installLocalUpdateExtension(GlobalConfigUpdateExtensionPoint ext) {
        localUpdateExtensions.add(ext);
    }

    public void installLocalUpdateExecutor(BiConsumer<Object, Boolean> executor) {
        localUpdateExecutor = executor;
    }

    public void installUpdateExtension(GlobalConfigUpdateExtensionPoint ext) {
        updateExtensions.add(ext);
    }

    public void installBeforeResetExtension(GlobalConfigBeforeResetExtensionPoint ext) {
        beforeResetExtensions.add(ext);
    }

    public void installBeforeUpdateExtension(GlobalConfigBeforeUpdateExtensionPoint ext) {
        beforeUpdateExtensions.add(ext);
    }

    public void installLocalBeforeUpdateExtension(GlobalConfigBeforeUpdateExtensionPoint ext) {
        localBeforeUpdateExtensions.add(ext);
    }

    public void installValidateExtension(GlobalConfigValidatorExtensionPoint ext) {
        validators.add(ext);
    }

    public void installQueryExtension(GlobalConfigQueryExtensionPoint ext) {
        queryExtensions.add(ext);
    }

    public String getName() {
        return name;
    }

    void setName(String name) {
        this.name = name;
    }

    public String getCategory() {
        return category;
    }

    void setCategory(String category) {
        this.category = category;
    }

    public String getDescription() {
        return description;
    }

    void setDescription(String description) {
        this.description = description;
    }

    public String getType() {
        return type;
    }

    void setType(String type) {
        this.type = type;
    }

    public String getValidatorRegularExpression() {
        return validatorRegularExpression;
    }

    void setValidatorRegularExpression(String validatorRegularExpression) {
        this.validatorRegularExpression = validatorRegularExpression;
    }

    public String getDefaultValue() {
        return defaultValue;
    }

    void setDefaultValue(String defaultValue) {
        this.defaultValue = defaultValue;
    }

    /** The value in effect: the stored one, or the other default a loaded feature plugin declares. */
    public String value() {
        String other = DeclaredValues.of(this);
        return other == null ? value : other;
    }

    String storedValue() {
        return value;
    }

    DeclaredValues getDeclared() {
        return declared;
    }

    void setDeclared(DeclaredValues declared) {
        this.declared = declared;
    }

    // whether a change is carried out by the management node that takes the update, and not by each one
    boolean changedByOneNode() {
        return localUpdateExecutor != null || !localUpdateExtensions.isEmpty() || !localBeforeUpdateExtensions.isEmpty();
    }

    // a setting of the platform that holds a secret says so only by its name
    boolean isNamedSecret() {
        return SECRET_NAME.matcher(name).matches();
    }

    // the value the config's own log lines print: the mark for a secret setting, never the clear value
    private String logValue(String clear) {
        return isSecret() ? SECRET_MARK : clear;
    }

    void setValue(String value) {
        this.value = value;
    }

    public boolean isSecret() {
        return secret;
    }

    void setSecret(boolean secret) {
        this.secret = secret;
    }

    public <T> T value(Class<T> clz) {
        return TypeUtils.stringToValue(value(), clz);
    }

    public <T> T defaultValue(Class<T> clz) {
        return TypeUtils.stringToValue(defaultValue, clz);
    }

    public static GlobalConfig valueOf(GlobalConfigVO vo) {
        GlobalConfig conf = new GlobalConfig();
        conf.setName(vo.getName());
        conf.setCategory(vo.getCategory());
        conf.setDefaultValue(vo.getDefaultValue());
        conf.setDescription(vo.getDescription());
        conf.setValue(vo.getValue());
        return conf;
    }

    public static GlobalConfig valueOf(GlobalConfig old) {
        GlobalConfig ng = new GlobalConfig();
        ng.setName(old.getName());
        ng.setValue(old.value());
        ng.setCategory(old.getCategory());
        ng.setDescription(old.getDescription());
        ng.setDefaultValue(old.getDefaultValue());
        ng.setValidatorRegularExpression(old.getValidatorRegularExpression());
        ng.setSecret(old.isSecret());
        return ng;
    }

    public GlobalConfigVO toVO() {
        GlobalConfigVO vo = new GlobalConfigVO();
        vo.setCategory(category);
        vo.setValue(value);
        vo.setDescription(description);
        vo.setDefaultValue(defaultValue);
        vo.setName(name);
        return vo;
    }

    public static GlobalConfig valueOf(org.zstack.core.config.schema.GlobalConfig.Config c) {
        GlobalConfig conf = new GlobalConfig();
        conf.setName(c.getName());
        conf.setCategory(c.getCategory());
        conf.setDefaultValue(c.getDefaultValue());
        conf.setDescription(c.getDescription());
        conf.setValue(c.getValue());
        conf.setType(c.getType());
        conf.setSecret(c.isSecret());
        return conf;
    }

    public String getIdentity() {
        return produceIdentity(category, name);
    }

    public static String produceIdentity(String category, String name) {
        return String.format("%s.%s", category, name);
    }

    void validate() {
        validate(value);
    }

    public void validate(String newValue) {
        for  (GlobalConfigValidatorExtensionPoint ext : validators) {
            ext.validateGlobalConfig(category, name, value, newValue);
        }
    }

    void init() {
        updateListener = new EventCallback() {
            @Override
            public void run(Map tokens, Object data) {
                String nodeUuid = (String) tokens.get("nodeUuid");
                if (Platform.getManagementServerId().equals(nodeUuid)) {
                    return;
                }

                applyRemoteUpdate();

                UpdateEvent evt = (UpdateEvent)data;
                logger.info(String.format("GlobalConfig[category: %s, name: %s] was updated in other management node[uuid:%s]," +
                        "in line with that change, updated ours. %s --> %s", category, name, nodeUuid,
                        logValue(evt.getOldValue()), logValue(value)));
            }
        };
        evtf.on(s(GlobalConfigCanonicalEvents.UPDATE_EVENT_PATH).formatByMap(map(
                e("category", category),
                e("name", name)
        )), updateListener);
    }

    /**
     * Undoes init(): the config of a feature plugin goes when the plugin is unloaded, the listener would keep it, and
     * through its validators the plugin's classes.
     */
    void dispose() {
        if (updateListener != null) {
            evtf.off(updateListener);
            updateListener = null;
        }
    }

    /**
     * Sets the in-memory value of a secret setting to the clear value kept in the store, at the node's start and at the
     * plugin's load. An ordinary setting does nothing; a secret one with no stored value is not set (the empty string).
     */
    void loadValueFromStore() {
        if (!isSecret()) {
            return;
        }
        // a row holding the mark with no store row (left by a removal that kept the platform's row, or an ordinary value
        // that was literally the mark) is not set: the rows say so too, one transaction under the setting's lock
        inOneTransaction(this::writeUnsetRows);
        // a version that declares secret a setting holding an ordinary value is refused before this (holdsOrdinaryValue)
        String stored = loadSecretValue();
        setValue(stored == null ? "" : stored);
    }

    // under the setting's lock, the global row and, on their own, the per-resource rows that hold the mark with no
    // store row back to the empty string
    void writeUnsetRows() {
        lockSettingRow();
        if (SECRET_MARK.equals(loadRowValue()) && loadSecretValue() == null) {
            writeSecretRow("");
        }
        healResourceRows();
    }

    void healResourceRows() {
        SQL.New("update ResourceConfigVO r set r.value = '' where r.category = :category and r.name = :name" +
                " and r.value = :mark and not exists (select s.uuid from PluginSecretConfigVO s where" +
                " s.category = :category and s.name = :name and s.resourceKey = r.resourceUuid)")
                .param("category", category).param("name", name).param("mark", SECRET_MARK).execute();
    }

    // the clear value of this global secret setting from the store (resourceUuid NULL), null when none is set
    String loadSecretValue() {
        return Q.New(PluginSecretConfigVO.class).select(PluginSecretConfigVO_.value)
                .eq(PluginSecretConfigVO_.category, category)
                .eq(PluginSecretConfigVO_.name, name)
                .eq(PluginSecretConfigVO_.resourceKey, "")
                .findValue();
    }

    // the mark into the platform's GlobalConfigVO row and the clear value into the store, in one transaction; an empty
    // new value (a reset of all settings, or an explicit clear) instead takes the row back to the empty string and
    // removes the store row, so nothing secret is left to read in clear
    void persistSecretValue(final String clearValue) {
        inOneTransaction(() -> writeSecretValue(clearValue));
    }

    // the writes of persistSecretValue, in the transaction the caller runs
    void writeSecretValue(String clearValue) {
        lockSettingRow();
        if (clearValue == null || clearValue.isEmpty()) {
            writeSecretRow("");
            deleteSecretStoreValue();
        } else {
            writeSecretRow(SECRET_MARK);
            writeSecretStoreValue(clearValue);
        }
    }

    /**
     * Locks this setting's GlobalConfigVO row, first in a secret write's transaction: two nodes writing the setting (its
     * global value or a resource's) at once take turns, so the second finds the store row the first added.
     */
    void lockSettingRow() {
        dbf.getEntityManager().createQuery("select c from GlobalConfigVO c where c.category = :category" +
                " and c.name = :name", GlobalConfigVO.class)
                .setParameter("category", category).setParameter("name", name)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    }

    void inOneTransaction(final Runnable runnable) {
        new SQLBatch() {
            @Override
            protected void scripts() {
                runnable.run();
            }
        }.execute();
    }

    // the platform's GlobalConfigVO row of a secret setting: the mark when a value is set, the empty string when not
    void writeSecretRow(String rowValue) {
        SQL.New(GlobalConfigVO.class)
                .eq(GlobalConfigVO_.category, category)
                .eq(GlobalConfigVO_.name, name)
                .set(GlobalConfigVO_.value, rowValue)
                .update();
    }

    // removes the global store row (resourceUuid NULL) of this secret setting, when it is reset or cleared
    void deleteSecretStoreValue() {
        SQL.New(PluginSecretConfigVO.class)
                .eq(PluginSecretConfigVO_.category, category)
                .eq(PluginSecretConfigVO_.name, name)
                .eq(PluginSecretConfigVO_.resourceKey, "")
                .delete();
    }

    // the global store row of this setting, written or replaced under the setting's lock (lockSettingRow); the row
    // is read locked, so the latest committed one is seen. Written through the caller's entity manager, in its
    // transaction (as ResourceConfig writes a resource's): DatabaseFacade's persist and update run in a transaction
    // of their own, which would wait on the lock this transaction holds on the row
    void writeSecretStoreValue(String clearValue) {
        List<PluginSecretConfigVO> rows = dbf.getEntityManager().createQuery("select s from PluginSecretConfigVO s" +
                " where s.category = :category and s.name = :name and s.resourceKey = :key", PluginSecretConfigVO.class)
                .setParameter("category", category).setParameter("name", name).setParameter("key", "")
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        PluginSecretConfigVO vo = rows.isEmpty() ? null : rows.get(0);
        if (vo == null) {
            vo = new PluginSecretConfigVO();
            vo.setUuid(newStoreRowUuid());
            vo.setCategory(category);
            vo.setName(name);
            vo.setValue(clearValue);
            dbf.getEntityManager().persist(vo);
        } else {
            vo.setValue(clearValue);
            dbf.getEntityManager().merge(vo);
        }
    }

    // the uuid of a new store row
    String newStoreRowUuid() {
        return Platform.getUuid();
    }

    // the value of this setting's GlobalConfigVO row
    String loadRowValue() {
        return Q.New(GlobalConfigVO.class).select(GlobalConfigVO_.value)
                .eq(GlobalConfigVO_.category, category)
                .eq(GlobalConfigVO_.name, name)
                .findValue();
    }

    /**
     * Whether this setting, declared secret by the version being loaded, holds an ordinary value: a value in its
     * global row or in a per-resource row that is neither empty nor the mark, with no store row. Such a version is
     * refused at its load (GlobalConfigFacadeImpl.turnedSecretError); this reads only.
     */
    boolean holdsOrdinaryValue() {
        String row = loadRowValue();
        if (row != null && !row.isEmpty() && !SECRET_MARK.equals(row) && loadSecretValue() == null) {
            return true;
        }
        return countOrdinaryResourceValues() > 0;
    }

    // the per-resource rows of this setting holding a value, neither empty nor the mark, with no store row.
    // ResourceConfigVO is the resourceconfig module's entity, named here by its entity name
    long countOrdinaryResourceValues() {
        Long count = SQL.New("select count(r) from ResourceConfigVO r where r.category = :category and r.name = :name" +
                " and r.value <> :mark and r.value <> '' and not exists (select s.uuid from PluginSecretConfigVO s" +
                " where s.category = :category and s.name = :name and s.resourceKey = r.resourceUuid)", Long.class)
                .param("category", category).param("name", name).param("mark", SECRET_MARK).find();
        return count == null ? 0 : count;
    }

    boolean isUndefined() {
        return undefined;
    }

    void setUndefined(boolean undefined) {
        this.undefined = undefined;
    }

    // whether the store holds a value of this setting, global or per-resource
    boolean hasStoredSecret() {
        return Q.New(PluginSecretConfigVO.class)
                .eq(PluginSecretConfigVO_.category, category)
                .eq(PluginSecretConfigVO_.name, name)
                .isExists();
    }

    /**
     * Whether this config takes no value: no loaded definition declares it secret (the node knows it from its row
     * alone) while the store holds its values. A write that only removes (an empty value) is not refused. Asks the
     * database only for such a config with a value.
     */
    boolean refusesValue(String newValue) {
        return undefined && !isSecret() && newValue != null && !newValue.isEmpty() && hasStoredSecret();
    }

    // an empty value for a config with no loaded definition whose store holds values: it removes them
    private boolean removesStoredValue(String newValue) {
        return undefined && !isSecret() && (newValue == null || newValue.isEmpty()) && hasStoredSecret();
    }

    static String storedSecretRefusal(String category, String name) {
        return String.format("the config %s.%s holds secret values but no loaded feature plugin declares it secret, so it" +
                " takes no value: remove its values (an empty global value, a delete of each per-resource value) or load" +
                " a plugin version that declares it secret", category, name);
    }

    private void update(String newValue, boolean localUpdate) {
        if (localUpdate && refusesValue(newValue)) {
            throw new GlobalConfigException(storedSecretRefusal(category, name));
        }
        if (localUpdate && removesStoredValue(newValue)) {
            // the global store row goes with the row's content, and nothing secret is shown
            persistSecretValue("");
            value = "";
            logger.debug(String.format("removed the stored secret value of global config[category:%s, name:%s]",
                    category, name));
            return;
        }

        if (!isSecret()) {
            // a secret value is never passed through system-property substitution, so a ${ in it is kept as typed
            newValue = StringTemplate.substitute(newValue, propertiesMap);
        }

        DeclaredValues.checkUpdate(this, newValue);

        executeUpdate(newValue, localUpdate);
    }

    // the setting as its listeners get the old one: its row, with the value that is in effect until now
    private GlobalConfig originOf(GlobalConfigVO vo) {
        GlobalConfig origin = valueOf(vo);
        if (declared != null) {
            origin.setValue(value());
        }
        return origin;
    }

    /**
     * Another default a feature plugin declares for this setting came into effect or went. No row changes, and each node
     * tells its own listeners.
     */
    void valueInEffectChanged(String oldValue) {
        GlobalConfig origin = valueOf(this);
        origin.setValue(oldValue);
        notifyUpdate(origin, value(), false);
    }

    private void executeUpdate(String newValue, boolean localUpdate) {
        final Map<GlobalConfig, String> before = DeclaredValues.inEffectWith(this);
        final GlobalConfig origin;
        GlobalConfigVO vo = null;
        if (isSecret()) {
            // oldConfig carries the previous in-memory clear value, not the row's mark
            origin = valueOf(this);
        } else {
            SimpleQuery<GlobalConfigVO> q = dbf.createQuery(GlobalConfigVO.class);
            q.add(GlobalConfigVO_.category, Op.EQ, category);
            q.add(GlobalConfigVO_.name, Op.EQ, name);
            vo = q.find();
            origin = originOf(vo);
        }

        notifyBeforeUpdate(origin, newValue, localUpdate);

        if (isSecret()) {
            if (localUpdate) {
                // one transaction: the mark into the platform's row, the clear value into the store
                persistSecretValue(newValue);
            }
            // after the commit, the store's row: a peer's write committed after this one, or a peer's event read
            // while this write waited for the setting's lock, may not leave this node serving another value
            takeStoredValueAfterCommit(localUpdate ? (newValue == null ? "" : newValue) : null);
        } else {
            value = newValue;

            if (localUpdate) {
                vo.setValue(newValue);
                dbf.update(vo);
            }
        }

        notifyUpdate(origin, newValue, localUpdate);
        DeclaredValues.tellChanges(before, this);
    }

    /**
     * Sets a secret setting's in-memory value to the store's committed row (the empty string when none), read and
     * set as one step on this node: its own write and the update events of other nodes' writes each end with this,
     * so the last of them on the node reads the row the last commit left.
     */
    synchronized void takeStoredValue() {
        String stored = loadSecretValue();
        value = stored == null ? "" : stored;
        storeReads++;
    }

    // takeStoredValue() after a commit. The value is committed whether the read back works or not: a failed read
    // does not fail the write or hold back its event (the peers re-read); this node serves what its own write
    // committed (committed, null for a peer's update: it keeps its value) until its next read, unless a read of the
    // store set the value after this commit (a peer's event while the read back was slow to fail): that row is newer
    private void takeStoredValueAfterCommit(String committed) {
        int readsBefore;
        synchronized (this) {
            readsBefore = storeReads;
        }
        try {
            takeStoredValue();
        } catch (RuntimeException e) {
            if (committed != null) {
                synchronized (this) {
                    if (storeReads == readsBefore) {
                        value = committed;
                    }
                }
            }
            logger.warn(String.format("the stored value of global config[category:%s, name:%s] could not be read" +
                    " back after its update", category, name), e);
        }
    }

    private void notifyBeforeUpdate(GlobalConfig origin, String newValue, boolean localUpdate) {
        for (GlobalConfigBeforeUpdateExtensionPoint ext : beforeUpdateExtensions) {
            try {
                ext.beforeUpdateExtensionPoint(origin, newValue);
            } catch (Throwable t) {
                logger.warn(String.format("unhandled exception when calling %s", ext.getClass()), t);
                throw t;
            }
        }

        if (localUpdate) {
            for (GlobalConfigBeforeUpdateExtensionPoint ext : localBeforeUpdateExtensions) {
                try {
                    ext.beforeUpdateExtensionPoint(origin, newValue);
                } catch (Throwable t) {
                    logger.warn(String.format("unhandled exception when calling %s", ext.getClass()), t);
                    throw t;
                }
            }
        }

    }

    private void notifyUpdate(final GlobalConfig origin, String newValue, boolean localUpdate) {
        if (localUpdate) {
            final GlobalConfig self = this;
            CollectionUtils.safeForEach(localUpdateExtensions, new ForEachFunction<GlobalConfigUpdateExtensionPoint>() {
                @Override
                public void run(GlobalConfigUpdateExtensionPoint ext) {
                    ext.updateGlobalConfig(origin, self);
                }
            });
        }

        for (GlobalConfigUpdateExtensionPoint ext : updateExtensions) {
            try {
                ext.updateGlobalConfig(origin, this);
            } catch (Throwable t) {
                logger.warn(String.format("unhandled exception when calling %s", ext.getClass()), t);
            }
        }

        if (localUpdate) {
            UpdateEvent evt = new UpdateEvent();
            // a secret setting's canonical update event carries the mark only, never the clear value, on the bus and
            // its web hooks; node 2 re-reads the clear value from the store, it never trusts the event's value
            evt.setOldValue(isSecret() ? SECRET_MARK : origin.value());
            evt.setNewValue(isSecret() ? SECRET_MARK : newValue);
            evtf.fire(makeUpdateEventPath(), evt);
        }

        logger.debug(String.format("updated global config[category:%s, name:%s]: %s to %s", category, name,
                logValue(origin.value()), logValue(value())));
    }

    public void resetValue() {
        updateValue(defaultValue);
    }

    public void updateValue(Object val) {
        if (localUpdateExecutor != null) {
            localUpdateExecutor.accept(val, false);
            return;
        }

        if (TypeUtils.nullSafeEquals(value, val)) {
            return;
        }

        String newValue = val == null ? null : val.toString();
        update(newValue, true);
    }

    public void updateValueFromApi(Object val) {
        if (localUpdateExecutor == null) {
            updateValue(val);
        } else {
            localUpdateExecutor.accept(val, true);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void updateValueInCurrentTransaction(Object val) {
        if (isSecret()) {
            updateSecretInCurrentTransaction(val == null ? null : val.toString());
            return;
        }

        final String given = val == null ? null : val.toString();
        if (refusesValue(given)) {
            throw new GlobalConfigException(storedSecretRefusal(category, name));
        }
        if (removesStoredValue(given)) {
            lockedRow();
            writeSecretValue("");
            afterCommit(() -> value = "");
            return;
        }

        final String newValue = StringTemplate.substitute(given, propertiesMap);
        GlobalConfigVO vo = lockedRow();
        final GlobalConfig origin = originOf(vo);
        DeclaredValues.checkUpdate(this, newValue);
        notifyBeforeUpdate(origin, newValue, true);
        vo.setValue(newValue);
        mergeRow(vo);
        afterCommit(() -> {
            Map<GlobalConfig, String> before = DeclaredValues.inEffectWith(this);
            value = newValue;
            notifyUpdate(origin, newValue, true);
            DeclaredValues.tellChanges(before, this);
        });
    }

    // a secret setting updated in the caller's transaction as the ordinary update path does it: no substitution, the
    // mark (or nothing) into the row and the clear value into the store, the listeners given the clear values
    private void updateSecretInCurrentTransaction(final String newValue) {
        lockedRow();
        final GlobalConfig origin = valueOf(this);
        validate(newValue);
        notifyBeforeUpdate(origin, newValue, true);
        writeSecretValue(newValue);
        afterCommit(() -> {
            takeStoredValueAfterCommit(newValue == null ? "" : newValue);
            notifyUpdate(origin, newValue, true);
        });
    }

    // the setting's GlobalConfigVO row, which the caller of a transactional update must have locked
    GlobalConfigVO lockedRow() {
        GlobalConfigVO vo = Q.New(GlobalConfigVO.class)
                .eq(GlobalConfigVO_.category, category)
                .eq(GlobalConfigVO_.name, name).find();
        if (vo == null || dbf.getEntityManager().getLockMode(vo) != LockModeType.PESSIMISTIC_WRITE) {
            throw new CloudRuntimeException("global config row must be locked before a transactional update");
        }
        return vo;
    }

    void mergeRow(GlobalConfigVO vo) {
        dbf.getEntityManager().merge(vo);
        dbf.getEntityManager().flush();
    }

    void afterCommit(final Runnable runnable) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCommit() {
                runnable.run();
            }
        });
    }

    public GlobalConfigOptions getOptions() {
        GlobalConfigOptions configOptions = null;
        for  (GlobalConfigQueryExtensionPoint ext : queryExtensions) {
            configOptions = ext.getConfigOptions();

        }
        if (isSecret()) {
            // tell the page the setting is secret so it shows "set / not set" and a password input; the flag is
            // absent for every other setting, so their options are unchanged
            if (configOptions == null) {
                configOptions = new GlobalConfigOptions();
            }
            configOptions.setSecret(true);
        }
        return configOptions;
    }

    public void updateValueSkipValidation(Object val) {
        if (!CoreGlobalProperty.UNIT_TEST_ON) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_CONFIG_10004, "do not allow skip verification"));
        }

        if (TypeUtils.nullSafeEquals(value, val)) {
            return;
        }

        String newValue = val == null ? null : val.toString();
        // substitute system properties in newValue
        newValue = StringTemplate.substitute(newValue, propertiesMap);
        executeUpdate(newValue, true);
    }

    boolean isLinked() {
        return linked;
    }

    void setLinked(boolean linked) {
        this.linked = linked;
    }

    public boolean isMe(GlobalConfig other) {
        return category.equals(other.getCategory()) && name.equals(other.getName());
    }

    public GlobalConfigDef getConfigDef() {
        return configDef;
    }

    public void setConfigDef(GlobalConfigDef configDef) {
        this.configDef = configDef;
    }

    public String getCanonicalName() {
        return String.format("Global config[category: %s, name: %s]", category, name);
    }

    void setValidators(List<GlobalConfigValidatorExtensionPoint> validators) {
        this.validators = validators;
    }

    void setUpdateExtensions(List<GlobalConfigUpdateExtensionPoint> updateExtensions) {
        this.updateExtensions = updateExtensions;
    }

    void setLocalUpdateExtensions(List<GlobalConfigUpdateExtensionPoint> localUpdateExtensions) {
        this.localUpdateExtensions = localUpdateExtensions;
    }

    public List<GlobalConfigValidatorExtensionPoint> getValidators() {
        return validators;
    }

    public List<GlobalConfigQueryExtensionPoint> getQueryExtensions() {
        return queryExtensions;
    }

    public List<GlobalConfigUpdateExtensionPoint> getUpdateExtensions() {
        return updateExtensions;
    }

    public List<GlobalConfigBeforeUpdateExtensionPoint> getBeforeUpdateExtensions() {
        return beforeUpdateExtensions;
    }

    public List<GlobalConfigUpdateExtensionPoint> getLocalUpdateExtensions() {
        return localUpdateExtensions;
    }

    public List<GlobalConfigBeforeUpdateExtensionPoint> getLocalBeforeUpdateExtensions() {
        return localBeforeUpdateExtensions;
    }

    public List<GlobalConfigBeforeResetExtensionPoint> getBeforeResetExtensions() {
        return beforeResetExtensions;
    }

    public void setBeforeResetExtensions(List<GlobalConfigBeforeResetExtensionPoint> beforeResetExtensions) {
        this.beforeResetExtensions = beforeResetExtensions;
    }
}
