package org.zstack.tag;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.MessageSafe;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.db.*;
import org.zstack.core.db.SimpleQuery.Op;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.AbstractService;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.header.core.NonCloneable;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.AccountResourceRefVO;
import org.zstack.header.identity.AccountResourceRefVO_;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.message.APICreateMessage;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.plugin.contract.ResourceTagWriter;
import org.zstack.header.tag.*;
import org.zstack.header.vo.ResourceVO;
import org.zstack.query.QueryFacade;
import org.zstack.utils.*;
import org.zstack.utils.function.Function;
import org.zstack.utils.logging.CLogger;

import javax.persistence.Query;
import javax.persistence.TypedQuery;
import javax.persistence.metamodel.EntityType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.*;
import static org.zstack.utils.CollectionDSL.list;
import static org.zstack.utils.CollectionUtils.removeDuplicateFromList;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class TagManagerImpl extends AbstractService implements TagManager, ResourceTagWriter,
        SoftDeleteEntityExtensionPoint, GlobalApiMessageInterceptor, SystemTagLifeCycleExtension,
        HardDeleteEntityExtensionPoint, FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(TagManagerImpl.class);

    @Autowired
    protected DatabaseFacade dbf;
    @Autowired
    protected CloudBus bus;
    @Autowired
    private QueryFacade qf;
    @Autowired
    protected ErrorFacade errf;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;

    // feature plugins loaded at runtime add to and remove from these
    private List<SystemTag> systemTags = new CopyOnWriteArrayList<>();
    private List<SystemTag> adminOnlySystemTags = new CopyOnWriteArrayList<>();
    private List<PatternedSystemTag> sensitiveTags = new CopyOnWriteArrayList<>();
    private List<SystemTag> nonCloneableTags = new CopyOnWriteArrayList<>();
    private Map<String, List<SystemTag>> resourceTypeSystemTagMap = new ConcurrentHashMap<>();
    // the system tags each feature plugin loaded at runtime registered, by its class loader
    private final Map<ClassLoader, List<SystemTag>> pluginTags = new ConcurrentHashMap<>();
    private ResourceConfigSystemTag resourceConfigSystemTag;
    private final Map<String, Class> resourceTypeClassMap = new ConcurrentHashMap<>();
    private final Map<Class, Class> resourceTypeCreateMessageMap = new ConcurrentHashMap<>();
    private Map<String, List<SystemTagCreateMessageValidator>> createMessageValidators = new HashMap<>();
    private Map<String, List<SystemTagResourceDeletionOperator>> resourceDeletionOperators = new HashMap<>();
    private Map<String, List<SystemTagLifeCycleExtension>> lifeCycleExtensions = new HashMap<>();
    private List<CreateTagFromMsgExtensionPoint> createTagExtensions = new ArrayList<>();
    private List<Class> autoDeleteTagClasses;


    private void initSystemTags() throws IllegalAccessException {
        Set<Class<?>> classes = BeanUtils.reflections.getTypesAnnotatedWith(TagDefinition.class);
        for (Class clz : classes) {
            List<Field> fields = FieldUtils.getAllFields(clz);
            for (Field f : fields) {
                registerTagField(f);
            }
        }
    }

    /**
     * Registers the system tag a static field of a @TagDefinition class declares: the field then holds the registered
     * tag. Returns it, null when the field declares none.
     */
    SystemTag registerTagField(Field f) throws IllegalAccessException {
        if (!Modifier.isStatic(f.getModifiers())) {
            return null;
        }

        if (!SystemTag.class.isAssignableFrom(f.getType())) {
            return null;
        }

        f.setAccessible(true);
        SystemTag stag = (SystemTag) f.get(null);
        if (stag == null) {
            throw new CloudRuntimeException(String.format("%s.%s defines a null system tag",
                    f.getDeclaringClass(), f.getName()));
        }

        if (EphemeralPatternSystemTag.class.isAssignableFrom(f.getType())) {
            EphemeralPatternSystemTag ptag = new EphemeralPatternSystemTag(((EphemeralPatternSystemTag) stag).getTagFormatWithoutEphemeralPrefix(), stag.getResourceClass());
            ptag.setValidators(stag.getValidators());
            f.set(null, ptag);
            systemTags.add(ptag);
            stag = ptag;
        } else if (PatternedSystemTag.class.isAssignableFrom(f.getType())) {
            PatternedSystemTag ptag = new PatternedSystemTag(stag.getTagFormat(), stag.getResourceClass());
            ptag.setValidators(stag.getValidators());
            f.set(null, ptag);
            systemTags.add(ptag);
            stag = ptag;
        } else if (EphemeralSystemTag.class.isAssignableFrom(f.getType())) {
            // pass
            // ephemeral tag is not needed to inject and validate
            systemTags.add(stag);
        } else {
            SystemTag sstag = new SystemTag(stag.getTagFormat(), stag.getResourceClass());
            sstag.setValidators(stag.getValidators());
            f.set(null, sstag);
            systemTags.add(sstag);
            stag = sstag;
        }

        if (f.isAnnotationPresent(AdminOnlyTag.class)) {
            adminOnlySystemTags.add(stag);
        }

        if (f.isAnnotationPresent(NonCloneable.class)) {
            nonCloneableTags.add(stag);
        }

        if (f.isAnnotationPresent(SensitiveTag.class) && stag instanceof PatternedSystemTag) {
            sensitiveTags.add((PatternedSystemTag) stag);
            ((PatternedSystemTag) stag).annotation = f.getAnnotation(SensitiveTag.class);
        }

        stag.setTagMgr(this);
        resourceTypeSystemTagMap.computeIfAbsent(stag.getResourceClass().getSimpleName(),
                k -> new CopyOnWriteArrayList<>()).add(stag);
        return stag;
    }

    /**
     * Registers the system tags of the @TagDefinition classes of a feature plugin loaded at runtime, on the loader's
     * thread: only the fields its own classes declare (not those a class inherits from the platform). Every tag is
     * checked before any is registered, so a refused load leaves nothing: it is not null, has a format and a resource
     * class, and is the plugin's own: its format begins with a literal token, it matches no registered tag (the
     * platform's or another plugin's) and none matches it, by the tags' own matching applied to the formats.
     */
    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        for (Class<?> type : plugin.getEntities()) {
            if (type.getClassLoader() == plugin.getClassLoader() && ResourceVO.class.isAssignableFrom(type)
                    && resourceTypeClassMap.putIfAbsent(type.getSimpleName(), type) != null) {
                throw new CloudRuntimeException("duplicate tag resource type: " + type.getSimpleName());
            }
        }
        for (Class<?> message : plugin.classesAnnotatedWith(TagResourceType.class)) {
            Class<?> resource = message.getAnnotation(TagResourceType.class).value();
            // Transferred APIs retain their platform validators. Ordinary plugins register only their own VOs.
            if (message.getClassLoader() == plugin.getClassLoader() && (plugin.getAdoptedModule() != null
                    || (resource.getClassLoader() == plugin.getClassLoader() && plugin.getEntities().contains(resource)))) {
                registerCreateMessage(message);
            }
        }
        List<Field> fields = new ArrayList<>();
        for (Class<?> clz : plugin.classesAnnotatedWith(TagDefinition.class)) {
            for (Field f : FieldUtils.getAllFields(clz)) {
                if (f.getDeclaringClass().getClassLoader() == plugin.getClassLoader()
                        && Modifier.isStatic(f.getModifiers()) && SystemTag.class.isAssignableFrom(f.getType())) {
                    checkPluginTag(plugin.getId(), f);
                    fields.add(f);
                }
            }
        }
        if (fields.isEmpty()) {
            return;
        }

        List<SystemTag> registered = pluginTags.computeIfAbsent(plugin.getClassLoader(),
                k -> new CopyOnWriteArrayList<>());
        for (Field f : fields) {
            try {
                registered.add(registerTagField(f));
            } catch (Throwable t) {
                throw new CloudRuntimeException(String.format("cannot register the system tag %s.%s of feature plugin"
                        + " %s: %s", f.getDeclaringClass().getName(), f.getName(), plugin.getId(), t), t);
            }
        }
    }

    private void checkPluginTag(String pluginId, Field f) {
        String name = String.format("feature plugin %s declares the system tag %s.%s", pluginId,
                f.getDeclaringClass().getName(), f.getName());
        SystemTag stag;
        try {
            f.setAccessible(true);
            stag = (SystemTag) f.get(null);
        } catch (Throwable t) {
            throw new CloudRuntimeException(String.format("%s, which cannot be read: %s", name, t), t);
        }
        if (stag == null) {
            throw new CloudRuntimeException(name + ", which is null");
        }
        String format = stag.getTagFormat();
        if (format == null || format.isEmpty()) {
            throw new CloudRuntimeException(name + " with no format");
        }
        if (stag.getResourceClass() == null) {
            throw new CloudRuntimeException(name + " with no resource class");
        }
        if (format.charAt(0) == '{') {
            throw new CloudRuntimeException(String.format("%s with the format %s, which does not begin with a literal"
                    + " token", name, format));
        }
        for (SystemTag other : systemTags) {
            boolean collides;
            try {
                collides = other.isMatch(format) || stag.isMatch(other.getTagFormat());
            } catch (Throwable t) {
                throw new CloudRuntimeException(String.format("%s with the format %s, which cannot be compared with"
                        + " the system tag %s: %s", name, format, other.getTagFormat(), t), t);
            }
            if (collides) {
                throw new CloudRuntimeException(String.format("%s with the format %s, which collides with the system"
                        + " tag %s", name, format, other.getTagFormat()));
            }
        }
    }

    /**
     * Removes the system tags the plugin's load registered: an API then refuses them as any unknown tag.
     */
    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        List<SystemTag> registered = pluginTags.remove(plugin.getClassLoader());
        if (registered == null || registered.isEmpty()) {
            return;
        }

        systemTags.removeAll(registered);
        adminOnlySystemTags.removeAll(registered);
        nonCloneableTags.removeAll(registered);
        sensitiveTags.removeAll(registered);
        for (SystemTag stag : registered) {
            resourceTypeSystemTagMap.computeIfPresent(stag.getResourceClass().getSimpleName(), (k, lst) -> {
                lst.remove(stag);
                return lst.isEmpty() ? null : lst;
            });
        }
    }

    @Override
    public void featurePluginDrained(LoadedFeaturePlugin plugin) {
        for (Class<?> message : plugin.getClasses()) {
            if (message.getClassLoader() == plugin.getClassLoader()) {
                resourceTypeCreateMessageMap.remove(message);
            }
        }
        for (Class<?> type : plugin.getEntities()) {
            if (type.getClassLoader() == plugin.getClassLoader()) {
                resourceTypeClassMap.remove(type.getSimpleName(), type);
            }
        }
    }

    private void registerCreateMessage(Class<?> message) {
        Class<?> resource = message.getAnnotation(TagResourceType.class).value();
        if (!resourceTypeClassMap.containsValue(resource)) {
            throw new CloudRuntimeException(String.format(
                    "tag resource type[%s] defined in @TagResourceType of class[%s] is not a VO entity",
                    resource.getName(), message.getName()));
        }
        resourceTypeCreateMessageMap.put(message, resource);
    }

    void init() {
        for (EntityType<?> entity : dbf.getEntityManager().getMetamodel().getEntities()) {
            Class type = entity.getJavaType();
            String name = type.getSimpleName();
            resourceTypeClassMap.put(name, type);
            if (logger.isTraceEnabled()) {
                logger.trace(String.format("discovered tag resource type[%s], class[%s]", name, type));
            }
        }

        try {
            // this makes sure DatabaseFacade is injected into every SystemTag object
            initSystemTags();
            resourceConfigSystemTag = new ResourceConfigSystemTag();
        } catch (Exception e) {
            throw new CloudRuntimeException(e);
        }

        registrySensitiveTagHider();

        Set<Class<?>> createMessageClass = BeanUtils.reflections.getTypesAnnotatedWith(TagResourceType.class)
                .stream().filter(i->i.isAnnotationPresent(TagResourceType.class)).collect(Collectors.toSet());
        createMessageClass.forEach(this::registerCreateMessage);

        autoDeleteTagClasses = new ArrayList<>(BeanUtils.reflections.getTypesAnnotatedWith(AutoDeleteTag.class));
        List<String> clzNames = CollectionUtils.transformToList(autoDeleteTagClasses, new Function<String, Class>() {
            @Override
            public String call(Class arg) {
                return arg.getSimpleName();
            }
        });

        logger.debug(String.format("tags of following resources are auto-deleting enabled: %s", clzNames));
    }

    private void registrySensitiveTagHider() {
        LogSafeGson.registryTagHider(this::hideSensitiveInfoInTag);
    }

    private String hideSensitiveInfoInTag(String tag) {
        for (PatternedSystemTag sensitiveTag : sensitiveTags) {
            if (sensitiveTag.isMatch(tag)) {
                return sensitiveTag.hideSensitiveInfo(tag);
            }
        }

        return tag;
    }

    private void populateExtensions() {
        for (SystemTagLifeCycleExtension ext : pluginRgty.getExtensionList(SystemTagLifeCycleExtension.class)) {
            for (String resType : ext.getResourceTypeOfSystemTags()) {
                if (!resourceTypeClassMap.containsKey(resType)) {
                    throw new CloudRuntimeException(String.format("%s returns a unknown resource type[%s] for system tag",
                            ext.getClass(), resType));
                }

                List<SystemTagLifeCycleExtension> lst = lifeCycleExtensions.get(resType);
                if (lst == null) {
                    lst = new ArrayList<>();
                    lifeCycleExtensions.put(resType, lst);
                }

                lst.add(ext);
            }
        }

        createTagExtensions.addAll(pluginRgty.getExtensionList(CreateTagFromMsgExtensionPoint.class));
    }

    private boolean isTagExisting(String resourceUuid, String tag, TagType type, String resourceType) {
        if (type == TagType.User) {
            return Q.New(UserTagVO.class).eq(UserTagVO_.resourceType, resourceType)
                    .eq(UserTagVO_.tag, tag)
                    .eq(UserTagVO_.resourceUuid, resourceUuid)
                    .isExists();
        } else {
            return Q.New(SystemTagVO.class).eq(SystemTagVO_.resourceType, resourceType)
                    .eq(SystemTagVO_.tag, tag)
                    .eq(SystemTagVO_.resourceUuid, resourceUuid)
                    .isExists();
        }
    }

    @Transactional
    private TagInventory createTag(String resourceUuid, String tag, TagType type, String resourceType) {
        if (!resourceTypeClassMap.keySet().contains(resourceType)) {
            throw new IllegalArgumentException(String.format("no resource type[%s] found for tag", resourceType));
        }

        if (isTagExisting(resourceUuid, tag, type, resourceType)) {
            throw new OperationFailureException(operr(ORG_ZSTACK_TAG_10000, "Duplicated Tag[tag:%s, type:%s, resourceType:%s, resourceUuid:%s]",
                    tag, type, resourceType, resourceUuid));
        }

        if (type == TagType.User) {
            UserTagVO vo = new UserTagVO();
            vo.setResourceType(resourceType);
            vo.setResourceUuid(resourceUuid);
            vo.setUuid(Platform.getUuid());
            vo.setTag(tag);
            vo.setType(type);
            dbf.getEntityManager().persist(vo);
            dbf.getEntityManager().flush();
            dbf.getEntityManager().refresh(vo);
            return UserTagInventory.valueOf(vo);
        } else {
            SystemTagVO vo = new SystemTagVO();
            vo.setResourceType(resourceType);
            vo.setUuid(Platform.getUuid());
            vo.setResourceUuid(resourceUuid);
            vo.setInherent(true);
            vo.setTag(tag);
            vo.setType(type);

            preTagCreated(SystemTagInventory.valueOf(vo));

            dbf.getEntityManager().persist(vo);
            dbf.getEntityManager().flush();
            dbf.getEntityManager().refresh(vo);

            SystemTagInventory stag = SystemTagInventory.valueOf(vo);
            fireTagCreated(list(stag));
            return stag;
        }
    }

    private SystemTagInventory createResourceConfigFromTag(String resourceUuid, String tag) {
        try {
            resourceConfigSystemTag.newResourceConfig(resourceUuid, tag);
        } catch (GlobalConfigException e) {
            logger.debug(String.format("Failed to create resource config, because %s", e.getMessage()));
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_TAG_10001, e.getMessage()));
        }

        return null;
    }

    @Override
    @Deferred
    @Transactional(noRollbackFor = ApiMessageInterceptionException.class)
    public SystemTagInventory createNonInherentSystemTag(String resourceUuid, String tag, String resourceType) {
        if (isTagExisting(resourceUuid, tag, TagType.System, resourceType)) {
            return null;
        }

        if (resourceConfigSystemTag.isMatch(tag)) {
            return createResourceConfigFromTag(resourceUuid, tag);
        }

        validateSystemTag(resourceUuid, resourceType, tag);

        SystemTagVO vo = new SystemTagVO();
        vo.setResourceType(resourceType);
        vo.setUuid(Platform.getUuid());
        vo.setResourceUuid(resourceUuid);
        vo.setInherent(false);
        vo.setTag(tag);
        vo.setType(TagType.System);

        preTagCreated(SystemTagInventory.valueOf(vo));

        dbf.getEntityManager().persist(vo);
        dbf.getEntityManager().flush();
        dbf.getEntityManager().refresh(vo);

        SystemTagInventory inv = SystemTagInventory.valueOf(vo);

        final SystemTagVO finalVo = vo;
        if (!mustFailOnListenerError(inv)) {
            Defer.guard(() -> dbf.remove(finalVo));
        }

        fireTagCreated(list(inv));
        return inv;
    }

    @Override
    @Transactional
    public SystemTagInventory createInherentSystemTag(String resourceUuid, String tag, String resourceType) {
        if (isTagExisting(resourceUuid, tag, TagType.System, resourceType)) {
            return null;
        }

        validateSystemTag(resourceUuid, resourceType, tag);

        SystemTagVO vo = new SystemTagVO();
        vo.setResourceType(resourceType);
        vo.setUuid(Platform.getUuid());
        vo.setResourceUuid(resourceUuid);
        vo.setInherent(true);
        vo.setTag(tag);
        vo.setType(TagType.System);

        preTagCreated(SystemTagInventory.valueOf(vo));

        if (mustFailOnListenerError(SystemTagInventory.valueOf(vo))) {
            final SystemTagVO tagVO = vo;
            vo = new SQLBatchWithReturn<SystemTagVO>() {
                @Override
                protected SystemTagVO scripts() {
                    return reload(persist(tagVO));
                }
            }.execute();
        } else {
            vo = dbf.persistAndRefresh(vo);
        }

        SystemTagInventory inv = SystemTagInventory.valueOf(vo);
        fireTagCreated(list(inv));

        return inv;
    }

    @Override
    public void createInherentSystemTags(List<String> sysTags, String resourceUuid, String resourceType) {
        for (String tag : sysTags) {
            createInherentSystemTag(resourceUuid, tag, resourceType);
        }
    }

    @Override
    public void createNonInherentSystemTags(List<String> sysTags, String resourceUuid, String resourceType) {
        for (String tag : sysTags) {
            if (TagConstant.isEphemeralTag(tag)) {
                continue;
            }
            createNonInherentSystemTag(resourceUuid, tag, resourceType);
        }
    }

    @Override
    public void createResourceTags(APIMessage request, ResourceVO resource) {
        Class<?> type = resource.getClass();
        Class<?> declared = resourceTypeCreateMessageMap.get(request.getClass());
        boolean transferred = RBAC.isAdoptedAPI(request.getClass());
        // The old create API may name a different validation type. Never take a target type from the caller.
        if (declared == null || request.getClass().getClassLoader() != type.getClassLoader()
                || !FeaturePluginPersistenceUnits.isAccountResource(type)
                || (transferred ? !RBAC.contractTenantPermission(request.getClass()).getTargetResources().contains(type)
                                : declared != type || !(request instanceof APICreateMessage))
                || request.getSession() == null || request.getSession().getAccountUuid() == null
                || resource.getUuid() == null || !Q.New(AccountResourceRefVO.class)
                        .eq(AccountResourceRefVO_.resourceUuid, resource.getUuid())
                        .eq(AccountResourceRefVO_.ownerAccountUuid, request.getSession().getAccountUuid())
                        .eq(AccountResourceRefVO_.concreteResourceType, type.getName()).isExists()) {
            throw new CloudRuntimeException("expected a registered create API and its account-owned plugin resource");
        }
        if (request instanceof APICreateMessage) {
            createTagsFromAPICreateMessage((APICreateMessage) request, resource.getUuid(), declared.getSimpleName());
        } else {
            createTags(request.getSystemTags(), request.getUserTags(), resource.getUuid(), type.getSimpleName());
        }
    }

    @Override
    @Transactional
    public void createTagsFromAPICreateMessage(APICreateMessage msg, String resourceUuid, String resourceType) {
        createTagsFromAPICreateMessage(msg, resourceUuid, resourceType, true);
    }

    @Override
    public void createTagsFromAPICreateMessage(APICreateMessage msg, String resourceUuid, String resourceType, boolean forceMatch) {
        if (forceMatch) {
            createTags(msg.getSystemTags(), msg.getUserTags(), resourceUuid, resourceType);
        } else {
            // User tags first, then system tags
            createTags(Collections.emptyList(), msg.getUserTags(), resourceUuid, resourceType);
            if (msg.getSystemTags() != null) {
                for (String tag: msg.getSystemTags()) {
                    if (isValidSystemTag(resourceUuid, resourceType, tag)) {
                        createTags(Collections.singletonList(tag), Collections.emptyList(), resourceUuid, resourceType);
                    }
                }
            }
        }
        createTagExtensions.forEach(it -> it.afterCreateTagFromMsg(msg, resourceUuid));
    }

    @Override
    public TagInventory createSysTag(String resourceUuid, String tag, String resourceType) {
        validateSystemTag(resourceUuid, resourceType, tag);

        return createTag(resourceUuid, tag, TagType.System, resourceType);
    }

    @Override
    public TagInventory createUserTag(String resourceUuid, String tag, String resourceType) {
        return createTag(resourceUuid, tag, TagType.User, resourceType);
    }

    @Override
    public TagInventory createSysTag(String resourceUuid, Enum tag, String resourceType) {
        validateSystemTag(resourceUuid, resourceType, tag.toString());

        return createSysTag(resourceUuid, tag.toString(), resourceType);
    }

    @Override
    public TagInventory createUserTag(String resourceUuid, Enum tag, String resourceType) {
        return createUserTag(resourceUuid, tag.toString(), resourceType);
    }

    @Override
    @Transactional
    public void copySystemTag(String srcResourceUuid, String srcResourceType,
                              String dstResourceUuid, String dstResourceType) {
        copySystemTag(srcResourceUuid, srcResourceType, dstResourceUuid, dstResourceType, true);
        copySystemTag(srcResourceUuid, srcResourceType, dstResourceUuid, dstResourceType, false);
    }

    @Override
    @Transactional
    public void copySystemTag(String srcResourceUuid, String srcResourceType,
                              String dstResourceUuid, String dstResourceType, boolean inherent) {
        String sql = "select stag" +
                " from SystemTagVO stag" +
                " where stag.resourceUuid = :ruuid" +
                " and stag.resourceType = :rtype" +
                " and stag.inherent = :ih";
        TypedQuery<SystemTagVO> srcq = dbf.getEntityManager().createQuery(sql, SystemTagVO.class);
        srcq.setParameter("ruuid", srcResourceUuid);
        srcq.setParameter("rtype", srcResourceType);
        srcq.setParameter("ih", inherent);
        List<SystemTagVO> srctags = srcq.getResultList();
        if (srctags.isEmpty()) {
            return;
        }

        for (SystemTagVO stag : srctags) {
            SystemTagVO ntag = new SystemTagVO(stag);
            ntag.setUuid(Platform.getUuid());
            ntag.setResourceType(dstResourceType);
            ntag.setResourceUuid(dstResourceUuid);
            dbf.getEntityManager().persist(ntag);
        }
    }

    @Override
    public SystemTagInventory findSystemTagInventory(String tagUuid) {
        SystemTagVO tag = dbf.findByUuid(tagUuid, SystemTagVO.class);
        return tag == null ? null : SystemTagInventory.valueOf(tag);
    }

    @Override
    @Transactional
    public SystemTagInventory updateSystemTag(String tagUuid, String newTag) {
        SystemTagVO vo = dbf.findByUuid(tagUuid, SystemTagVO.class);
        SystemTagInventory old = SystemTagInventory.valueOf(vo);
        if (!vo.getTag().equals(newTag)) {
            SystemTagInventory target = SystemTagInventory.valueOf(vo);
            target.setTag(newTag);
            if (mustFailOnListenerError(old) || mustFailOnListenerError(target)) {
                throw new OperationFailureException(argerr(ORG_ZSTACK_TAG_10005,
                        "validate system tag [%s] for resourceType[%s] failed", newTag, vo.getResourceType()));
            }
            vo.setTag(newTag);

            preTagUpdated(old, vo.toInventory());

            vo = dbf.updateAndRefresh(vo);
            SystemTagInventory nt = SystemTagInventory.valueOf(vo);
            fireTagUpdated(old, nt);
            return SystemTagInventory.valueOf(vo);
        } else {
            return old;
        }
    }

    @Override
    public List<String> findSystemTags(String resourceUuid) {
        SimpleQuery<SystemTagVO> q = dbf.createQuery(SystemTagVO.class);
        q.select(SystemTagVO_.tag);
        q.add(SystemTagVO_.resourceUuid, SimpleQuery.Op.EQ, resourceUuid);
        return q.listValue();
    }

    @Override
    public List<String> findUserTags(String resourceUuid) {
        SimpleQuery<UserTagVO> q = dbf.createQuery(UserTagVO.class);
        q.select(UserTagVO_.tag);
        q.add(UserTagVO_.resourceUuid, SimpleQuery.Op.EQ, resourceUuid);
        return q.listValue();
    }

    private boolean hasTag(String resourceUuid, String tag, TagType tagType) {
        if (tagType == TagType.System) {
            SimpleQuery<SystemTagVO> q = dbf.createQuery(SystemTagVO.class);
            q.add(SystemTagVO_.resourceUuid, SimpleQuery.Op.EQ, resourceUuid);
            q.add(SystemTagVO_.tag, SimpleQuery.Op.EQ, tag);
            return q.isExists();
        } else {
            SimpleQuery<UserTagVO> q = dbf.createQuery(UserTagVO.class);
            q.add(UserTagVO_.resourceUuid, SimpleQuery.Op.EQ, resourceUuid);
            q.add(UserTagVO_.tag, SimpleQuery.Op.EQ, tag);
            return q.isExists();
        }
    }

    @Override
    public boolean hasSystemTag(String resourceUuid, String tag) {
        return hasTag(resourceUuid, tag, TagType.System);
    }

    @Override
    public boolean hasSystemTag(String resourceUuid, Enum tag) {
        return hasTag(resourceUuid, tag.toString(), TagType.System);
    }

    @Override
    @Transactional
    public void deleteSystemTag(String uuid) {
        SystemTagVO vo = Q.New(SystemTagVO.class).eq(SystemTagVO_.uuid, uuid).find();

        if (vo == null) {
            return;
        }

        preTagDeleted(SystemTagInventory.valueOf(vo));

        if (mustFailOnListenerError(SystemTagInventory.valueOf(vo))) {
            dbf.removeByPrimaryKeysInCurrentTransaction(Collections.singletonList(vo.getUuid()), SystemTagVO.class);
        } else {
            dbf.remove(vo);
        }

        fireTagDeleted(Collections.singletonList(SystemTagInventory.valueOf(vo)));
    }

    @Override
    public void deleteSystemTag(String tag, String resourceUuid, String resourceType, Boolean inherit) {
        deleteSystemTag(tag, resourceUuid, resourceType, inherit, false);
    }

    @Transactional
    private void deleteSystemTag(String tag, String resourceUuid, String resourceType, Boolean inherit, boolean useLike) {
        deleteSystemTag(tag, resourceUuid, resourceType, inherit, useLike, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteSystemTagInCurrentTransaction(String tag, String resourceUuid, String resourceType, Boolean inherent) {
        DebugUtils.Assert(tag != null && resourceUuid != null && resourceType != null,
                "current transaction tag deletion requires an exact tag and resource");
        deleteSystemTag(tag, resourceUuid, resourceType, inherent, false, true);
    }

    private void deleteSystemTag(String tag, String resourceUuid, String resourceType, Boolean inherit,
                                 boolean useLike, boolean currentTransaction) {
        DebugUtils.Assert(tag != null || resourceUuid != null || resourceType != null,
                "tag, resourceUuid, resourceType cannot all be null");
        SimpleQuery<SystemTagVO> q = dbf.createQuery(SystemTagVO.class);
        if (tag != null) {
            if (useLike) {
                q.add(SystemTagVO_.tag, Op.LIKE, tag);
            } else {
                q.add(SystemTagVO_.tag, Op.EQ, tag);
            }
        }
        if (resourceUuid != null) {
            q.add(SystemTagVO_.resourceUuid, Op.EQ, resourceUuid);
        }
        if (resourceType != null) {
            q.add(SystemTagVO_.resourceType, Op.EQ, resourceType);
        }
        if (inherit != null) {
            q.add(SystemTagVO_.inherent, Op.EQ, inherit);
        }

        List<SystemTagVO> vos;
        if (currentTransaction) {
            SQL current = SQL.New("select t from SystemTagVO t where t.tag = :tag"
                    + " and t.resourceUuid = :resourceUuid and t.resourceType = :resourceType"
                    + (inherit == null ? "" : " and t.inherent = :inherent"), SystemTagVO.class)
                    .param("tag", tag).param("resourceUuid", resourceUuid).param("resourceType", resourceType);
            if (inherit != null) {
                current.param("inherent", inherit);
            }
            vos = current.list();
        } else {
            vos = q.list();
        }

        if (!vos.isEmpty()) {
            for (SystemTagVO vo : vos) {
                preTagDeleted(SystemTagInventory.valueOf(vo));
            }
        }

        List<SystemTagVO> independentTags = new ArrayList<>();
        for (SystemTagVO vo : vos) {
            if (currentTransaction || mustFailOnListenerError(SystemTagInventory.valueOf(vo))) {
                dbf.removeByPrimaryKeysInCurrentTransaction(Collections.singletonList(vo.getUuid()), SystemTagVO.class);
            } else {
                independentTags.add(vo);
            }
        }
        dbf.removeCollection(independentTags, SystemTagVO.class);

        if (!vos.isEmpty()) {
            fireTagDeleted(SystemTagInventory.valueOf(vos));
        }
    }

    @Override
    public void deleteSystemTagUseLike(String tag, String resourceUuid, String resourceType, Boolean inherit) {
        deleteSystemTag(tag, resourceUuid, resourceType, inherit, true);
    }

    private boolean mustFailOnListenerError(SystemTagInventory tag) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(tag.getResourceType());
        return tags != null && tags.stream().anyMatch(t -> t.isMatch(tag.getTag()) && t.isFailOnListenerError());
    }

    void fireTagDeleted(List<SystemTagInventory> tags) {
        for (SystemTagInventory tag : tags) {
            List<SystemTagLifeCycleExtension> exts = lifeCycleExtensions.get(tag.getResourceType());
            if (exts != null) {
                for (SystemTagLifeCycleExtension ext : exts) {
                    try {
                        ext.tagDeleted(tag);
                    } catch (Exception e) {
                        if (mustFailOnListenerError(tag)) {
                            // Tag creation deliberately excludes API interception failures from rollback.
                            // A listener failure occurs after persistence and must roll back instead.
                            if (e instanceof ApiMessageInterceptionException) {
                                throw new OperationFailureException(((ApiMessageInterceptionException) e).getError());
                            }
                            throw e instanceof RuntimeException ? (RuntimeException) e : new CloudRuntimeException(e);
                        }
                        logger.warn(String.format("unhandled exception when calling %s", ext.getClass()), e);
                    }
                }
            }
        }
    }

    void fireTagCreated(List<SystemTagInventory> tags) {
        for (SystemTagInventory tag : tags) {
            List<SystemTagLifeCycleExtension> exts = lifeCycleExtensions.get(tag.getResourceType());
            if (exts != null) {
                for (SystemTagLifeCycleExtension ext : exts) {
                    try {
                        ext.tagCreated(tag);
                    } catch (Exception e) {
                        if (mustFailOnListenerError(tag)) {
                            // Tag creation deliberately excludes API interception failures from rollback.
                            // A listener failure occurs after persistence and must roll back instead.
                            if (e instanceof ApiMessageInterceptionException) {
                                throw new OperationFailureException(((ApiMessageInterceptionException) e).getError());
                            }
                            throw e instanceof RuntimeException ? (RuntimeException) e : new CloudRuntimeException(e);
                        }
                        logger.warn(String.format("unhandled exception when calling %s", ext.getClass()));
                    }
                }
            }
        }
    }

    private void fireTagUpdated(SystemTagInventory old, SystemTagInventory newTag) {
        List<SystemTagLifeCycleExtension> exts = lifeCycleExtensions.get(old.getResourceType());
        if (exts != null) {
            for (SystemTagLifeCycleExtension ext : exts) {
                try {
                    ext.tagUpdated(old, newTag);
                } catch (Exception e) {
                    logger.warn(String.format("unhandled exception when calling %s", ext.getClass()));
                }
            }
        }
    }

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
        for (SystemTagApiMessageExtensionPoint extension : pluginRgty.getExtensionList(SystemTagApiMessageExtensionPoint.class)) {
            String resourceUuid = extension.getResourceUuid(msg);
            if (resourceUuid == null) {
                continue;
            }
            String owner = bus.makeTargetServiceIdByResourceUuid(TagConstant.SERVICE_ID, resourceUuid);
            if (!getId().equals(owner)) {
                msg.setServiceId(owner);
                bus.send(msg);
                return;
            }
            thdf.chainSubmit(new ChainTask(msg) {
                @Override
                public String getSyncSignature() {
                    return extension.getSyncSignature(resourceUuid);
                }

                @Override
                public String getName() {
                    return String.format("system-tag-%s-for-%s", msg.getClass().getSimpleName(), resourceUuid);
                }

                @Override
                public void run(SyncTaskChain chain) {
                    try {
                        extension.beforeHandle(msg);
                        dispatchApiMessage(msg);
                    } catch (ApiMessageInterceptionException e) {
                        bus.replyErrorByMessageType(msg, e.getError());
                    } catch (Exception e) {
                        bus.replyErrorByMessageType(msg, e);
                    } finally {
                        chain.next();
                    }
                }
            });
            return;
        }
        dispatchApiMessage(msg);
    }

    private void dispatchApiMessage(APIMessage msg) {
        if (msg instanceof APICreateUserTagMsg) {
            handle((APICreateUserTagMsg) msg);
        } else if (msg instanceof APICreateSystemTagMsg) {
            handle((APICreateSystemTagMsg) msg);
        } else if (msg instanceof APICreateSystemTagsMsg) {
            handle((APICreateSystemTagsMsg) msg);  
        } else if (msg instanceof APIDeleteTagMsg) {
            handle((APIDeleteTagMsg) msg);
        } else if (msg instanceof APIUpdateSystemTagMsg) {
            handle((APIUpdateSystemTagMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handle(APICreateSystemTagsMsg msg) {
        APICreateSystemTagsEvent evt = new APICreateSystemTagsEvent(msg.getId());

        for (String tag : msg.getTags()) {
            ErrorCode err = checkPemission(tag, msg.getSession());
            if (err != null) {
                evt.setError(err);
                bus.publish(evt);
                return;
            }

            if (resourceConfigSystemTag.isMatch(tag)) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_TAG_10002, "no system tag matches[%s] for resourceType[%s]", tag, msg.getResourceType()));
            }
        }

        ArrayList<SystemTagInventory> inventories = new ArrayList<>();
        for (String tag : msg.getTags()) {
            SystemTagInventory inv = createNonInherentSystemTag(msg.getResourceUuid(), tag, msg.getResourceType());
            inventories.add(inv);
        }
        evt.setInventories(inventories);
        bus.publish(evt);
    }

    @Deferred
    private void handle(APIUpdateSystemTagMsg msg) {
        APIUpdateSystemTagEvent evt = new APIUpdateSystemTagEvent(msg.getId());
        ErrorCode err = checkPemission(msg.getTag(), msg.getSession());
        if (err != null) {
            evt.setError(err);
            bus.publish(evt);
            return;
        }

        evt.setInventory(updateSystemTag(msg.getUuid(), msg.getTag()));
        bus.publish(evt);
    }

    private void handle(APICreateSystemTagMsg msg) {
        APICreateSystemTagEvent evt = new APICreateSystemTagEvent(msg.getId());
        ErrorCode err = checkPemission(msg.getTag(), msg.getSession());
        if (err != null) {
            evt.setError(err);
            bus.publish(evt);
            return;
        }

        if (resourceConfigSystemTag.isMatch(msg.getTag())) {
            throw new ApiMessageInterceptionException(
                    argerr(ORG_ZSTACK_TAG_10003, "no system tag matches[%s] for resourceType[%s]", msg.getTag(), msg.getResourceType()));
        }

        SystemTagInventory inv = createNonInherentSystemTag(msg.getResourceUuid(), msg.getTag(), msg.getResourceType());
        evt.setInventory(inv);
        bus.publish(evt);
    }

    private void handle(APICreateUserTagMsg msg) {
        APICreateUserTagEvent evt = new APICreateUserTagEvent(msg.getId());
        UserTagInventory inv = (UserTagInventory) createUserTag(msg.getResourceUuid(), msg.getTag(), msg.getResourceType());
        evt.setInventory(inv);
        bus.publish(evt);
    }

    private void handle(APIDeleteTagMsg msg) {
        APIDeleteTagEvent evt = new APIDeleteTagEvent(msg.getId());
        SystemTagVO stag = dbf.findByUuid(msg.getUuid(), SystemTagVO.class);
        if (stag != null) {
            ErrorCode err = checkPemission(stag.getTag(), msg.getSession());
            if (err != null) {
                evt.setError(err);
                bus.publish(evt);
                return;
            }
            deleteSystemTag(msg.getUuid());
        } else {
            dbf.removeByPrimaryKey(msg.getUuid(), UserTagVO.class);
        }
        dbf.removeByPrimaryKey(msg.getUuid(), TagPatternVO.class);

        bus.publish(evt);
    }

    @Override
    public Collection<String> getManagedEntityNames() {
        return resourceTypeClassMap.keySet();
    }

    private boolean isValidSystemTag(String resourceUuid, String resourceType, String tag) {
        boolean checked = false;
        List<SystemTag> tags = resourceTypeSystemTagMap.get(resourceType);
        if (tags != null) {
            for (SystemTag stag : tags) {
                if (stag.isMatch(tag)) {
                    stag.validate(resourceUuid, resourceTypeClassMap.get(resourceType), tag);
                    checked = true;
                }
            }
        }
        return checked;
    }

    @Override
    public void validateSystemTag(String resourceUuid, String resourceType, String tag) {
        if (!isValidSystemTag(resourceUuid, resourceType, tag)) {
            throw new ApiMessageInterceptionException(
                    argerr(ORG_ZSTACK_TAG_10004, "no system tag matches[%s] for resourceType[%s]", tag, resourceType));
        }

        for (ValidateSystemTagExtensionPoint exp: pluginRgty.getExtensionList(ValidateSystemTagExtensionPoint.class)) {
            if (!exp.validateSystemTag(resourceUuid, resourceType, tag)) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_TAG_10005, "validate system tag [%s] for resourceType[%s] failed", tag, resourceType));
            }
        }
    }

    @Override
    public boolean isResourceConfigSystemTag(String tag) {
        return resourceConfigSystemTag.isMatch(tag);
    }

    @Override
    public void installAfterResourceDeletionOperator(String resourceType, SystemTagResourceDeletionOperator operator) {
        if (!resourceTypeClassMap.containsKey(resourceType)) {
            throw new CloudRuntimeException(String.format("cannot find resource type[%s] in tag system ", resourceType));
        }

        List<SystemTagResourceDeletionOperator> operators = resourceDeletionOperators.get(resourceType);
        if (operators == null) {
            operators = new ArrayList<>();
            resourceDeletionOperators.put(resourceType, operators);
        }
        operators.add(operator);
    }

    public List<String> filterSystemTags(List<String> systemTags, String resourceType) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(resourceType);
        return systemTags.stream()
                .filter(it -> tags.stream().anyMatch(sys -> sys.isMatch(it)))
                .collect(Collectors.toList());
    }

    @Override
    public boolean isCloneable(String tag, String resourceType) {
        return nonCloneableTags.stream().noneMatch(it -> resourceType.equals(it.resourceClass.getSimpleName())
                && it.isMatch(tag));
    }

    @Override
    public void installCreateMessageValidator(String resourceType, SystemTagCreateMessageValidator validator) {
        if (!resourceTypeClassMap.containsKey(resourceType)) {
            throw new CloudRuntimeException(String.format("cannot find resource type[%s] in tag system ", resourceType));
        }

        List<SystemTagCreateMessageValidator> validators = createMessageValidators.get(resourceType);
        if (validators == null) {
            validators = new ArrayList<SystemTagCreateMessageValidator>();
            createMessageValidators.put(resourceType, validators);
        }
        validators.add(validator);
    }

    @Override
    public void createTags(List<String> systemTags, List<String> userTags, String resourceUuid, String resourceType) {
        if (systemTags != null && !systemTags.isEmpty()) {
            for (String sysTag : systemTags) {
                if (TagConstant.isEphemeralTag(sysTag)) {
                    continue;
                }

                // Not all systemTags are for the resources used by APICreateMessage
                createNonInherentSystemTag(resourceUuid, sysTag, resourceType);
            }
        }
        if (userTags != null && !userTags.isEmpty()) {
            for (String utag : userTags) {
                createUserTag(resourceUuid, utag, resourceType);
            }
        }
    }

    @Override
    public String getId() {
        return bus.makeLocalServiceId(TagConstant.SERVICE_ID);
    }

    @Override
    public boolean start() {
        populateExtensions();
        return true;
    }

    @Override
    public boolean stop() {
        return true;
    }

    @Override
    public List<Class> getEntityClassForSoftDeleteEntityExtension() {
        return null;
    }

    private List<String> getResourceTypes(Class entityClass) {
        List<String> types = new ArrayList<>();
        while (entityClass != Object.class) {
            types.add(entityClass.getSimpleName());
            entityClass = entityClass.getSuperclass();
        }
        return types;
    }

    @Transactional
    private void postDelete(Collection entityIds, Class entityClass) {
        List<String> rtypes = getResourceTypes(entityClass);
        String sql = "delete from SystemTagVO s" +
                " where s.resourceType in (:resourceTypes)" +
                " and s.resourceUuid in (:resourceUuids)";
        Query q = dbf.getEntityManager().createQuery(sql);
        q.setParameter("resourceTypes", rtypes);
        q.setParameter("resourceUuids", entityIds);
        q.executeUpdate();

        sql = "delete from UserTagVO s" +
                " where s.resourceType in (:resourceTypes)" +
                " and s.resourceUuid in (:resourceUuids)";
        q = dbf.getEntityManager().createQuery(sql);
        q.setParameter("resourceTypes", rtypes);
        q.setParameter("resourceUuids", entityIds);
        q.executeUpdate();

        List<SystemTagResourceDeletionOperator> operators = resourceDeletionOperators.get(entityClass.getSimpleName());

        if (operators == null) {
            return;
        }

        for (SystemTagResourceDeletionOperator operator : operators) {
            operator.execute(entityIds);
        }
    }

    @Override
    public void postSoftDelete(Collection entityIds, Class entityClass) {
        postDelete(entityIds, entityClass);
    }

    @Override
    public List<Class> getMessageClassToIntercept() {
        return list((Class) APICreateMessage.class);
    }

    @Override
    public InterceptorPosition getPosition() {
        return InterceptorPosition.END;
    }

    private boolean isCheckSystemTags(APIMessage msg) {
        if (msg.getSystemTags() == null) {
            return false;
        }

        if (msg.getSystemTags().isEmpty()) {
            return false;
        }

        for (String s : msg.getSystemTags()) {
            if (!TagConstant.isEphemeralTag(s)) {
                return true;
            }
        }

        return false;
    }

    boolean isMatchedSystemTag(String tag) {
        return systemTags.parallelStream().anyMatch(stag -> stag.isMatch(tag));
    }

    @Override
    public APIMessage intercept(APIMessage msg) throws ApiMessageInterceptionException {
        APICreateMessage cmsg = (APICreateMessage) msg;
        if (isCheckSystemTags(msg)) {
            cmsg.setSystemTags(removeDuplicateFromList(cmsg.getSystemTags()));

            for (String tag : cmsg.getSystemTags()) {
                boolean matchSystemTag = isMatchedSystemTag(tag);
                boolean matchResourceTag = isResourceConfigSystemTag(tag);

                ErrorCode err = checkPemission(tag, msg.getSession());
                if (err != null) {
                    throw new ApiMessageInterceptionException(err);
                }

                if (!matchSystemTag && !matchResourceTag) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_TAG_10006, "no system tag matches %s", tag));
                }

                // resource config system tag will create new resource config
                // so need a early validate for api message
                if (matchResourceTag) {
                    resourceConfigSystemTag.validateResourceConfig(tag);
                }
            }

            Class resourceType = resourceTypeCreateMessageMap.get(cmsg.getClass());
            if (resourceType == null) {
                throw new ApiMessageInterceptionException(inerr(
                ORG_ZSTACK_TAG_10007,         "API message[%s] doesn't define resource type by @TagResourceType",
                        cmsg.getClass().getName()
                ));
            }

            List<SystemTagCreateMessageValidator> validators = createMessageValidators.get(resourceType.getSimpleName());
            if (validators != null && !validators.isEmpty()) {
                for (SystemTagCreateMessageValidator validator : validators) {
                    validator.validateSystemTagInCreateMessage(cmsg);
                }
            }
        }

        return msg;
    }

    private ErrorCode checkPemission(String tag, SessionInventory session){
        if (session == null || session.getUuid() == null || AccountConstant.isAdminPermission(session.getAccountUuid())) {
            return null;
        }

        if (adminOnlySystemTags.stream().anyMatch(it -> it.isMatch(tag))) {
            return operr(ORG_ZSTACK_TAG_10008, "tag[%s] is only for admin", tag);
        }
        return null;
    }

    private boolean isTagMatch(SystemTagInventory t, SystemTag s) {
        return s.isMatch(t.getTag());
    }

    @Override
    public List<String> getResourceTypeOfSystemTags() {
        List<String> lst = new ArrayList<>();
        lst.addAll(resourceTypeClassMap.keySet());
        return lst;
    }

    void preTagCreated(SystemTagInventory tag) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(tag.getResourceType());
        if (tags != null) {
            for (SystemTag stag : tags) {
                if (isTagMatch(tag, stag)) {
                    stag.callCreatedJudger(tag);
                }
            }
        }
    }

    @Override
    public void tagCreated(SystemTagInventory tag) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(tag.getResourceType());
        if (tags != null) {
            for (SystemTag stag : tags) {
                if (isTagMatch(tag, stag)) {
                    stag.callTagCreatedListener(tag);
                }
            }
        }
    }

    void preTagDeleted(SystemTagInventory tag) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(tag.getResourceType());
        if (tags != null) {
            for (SystemTag stag : tags) {
                if (isTagMatch(tag, stag)) {
                    stag.callDeletedJudger(tag);
                }
            }
        }
    }

    @Override
    public void tagDeleted(SystemTagInventory tag) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(tag.getResourceType());
        if (tags != null) {
            for (SystemTag stag : tags) {
                if (isTagMatch(tag, stag)) {
                    stag.callTagDeletedListener(tag);
                }
            }
        }
    }

    private void preTagUpdated(SystemTagInventory old, SystemTagInventory newTag) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(old.getResourceType());
        if (tags != null) {
            for (SystemTag stag : tags) {
                if (isTagMatch(old, stag) && isTagMatch(newTag, stag)) {
                    stag.callUpdatedJudger(old, newTag);
                }
            }
        }
    }

    @Override
    public void tagUpdated(SystemTagInventory old, SystemTagInventory newTag) {
        List<SystemTag> tags = resourceTypeSystemTagMap.get(old.getResourceType());
        if (tags != null) {
            for (SystemTag stag : tags) {
                if (isTagMatch(old, stag) && isTagMatch(newTag, stag)) {
                    stag.callTagUpdatedListener(old, newTag);
                }
            }
        }
    }

    @Override
    public List<Class> getEntityClassForHardDeleteEntityExtension() {
        return autoDeleteTagClasses;
    }

    @Override
    public void postHardDelete(Collection entityIds, Class entityClass) {
        postDelete(entityIds, entityClass);
    }
}
