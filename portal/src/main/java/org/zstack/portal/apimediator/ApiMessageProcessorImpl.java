package org.zstack.portal.apimediator;

import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.springframework.context.ApplicationContext;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.core.componentloader.ComponentLoader;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.ApiMessageInterceptor;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor.InterceptorPosition;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.*;
import org.zstack.portal.apimediator.schema.Service;
import org.zstack.utils.FieldUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;

import javax.xml.bind.JAXBContext;
import javax.xml.bind.JAXBException;
import javax.xml.bind.Unmarshaller;
import java.io.File;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Created with IntelliJ IDEA.
 * User: frank
 * Time: 11:46 PM
 * To change this template use File | Settings | File Templates.
 */
@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class ApiMessageProcessorImpl implements ApiMessageProcessor {
    private static CLogger logger = Utils.getLogger(ApiMessageProcessorImpl.class);
    // feature plugins loaded at runtime add and drop theirs
    private Map<Class, ApiMessageDescriptor> descriptors = new java.util.concurrent.ConcurrentHashMap<Class, ApiMessageDescriptor>();
    private Map<Class, Set<GlobalApiMessageInterceptor>> globalInterceptors = new HashMap<Class, Set<GlobalApiMessageInterceptor>>();
    private Set<GlobalApiMessageInterceptor> globalInterceptorsForAllMsg = new HashSet<GlobalApiMessageInterceptor>();
    // the registry's list, which feature plugins loaded at runtime change in place
    private List<GlobalApiMessageInterceptor> registeredGlobalInterceptors;
    // the global interceptors the descriptors were built with
    private volatile List<GlobalApiMessageInterceptor> installedGlobalInterceptors = Collections.emptyList();
    // the interceptors a message names in its service config
    private Map<Class, List<ApiMessageInterceptor>> namedInterceptors =
            new java.util.concurrent.ConcurrentHashMap<Class, List<ApiMessageInterceptor>>();
    private Comparator<ApiMessageInterceptor> msgInterceptorComparator = Comparator
            .comparingInt(ApiMessageProcessorImpl::interceptorPositionToOrder)
            .thenComparing(ApiMessageInterceptor::getPriority);

    private static int interceptorPositionToOrder(ApiMessageInterceptor interceptor) {
        if (interceptor instanceof GlobalApiMessageInterceptor) {
            return ((GlobalApiMessageInterceptor) interceptor).getPosition().ordinal();
        }

        return InterceptorPosition.DEFAULT.ordinal();
    }

    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ErrorFacade errf;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private CloudBus bus;
    @Autowired
    private ThreadFacade thdf;

    FeaturePluginHookCalls pluginCalls = new FeaturePluginHookCalls("GlobalApiMessageInterceptor",
            FeaturePluginHookCalls.CONCURRENT_CALLS);
    long pluginBoundMillis = TimeUnit.SECONDS.toMillis(30);

    private boolean unitTestOn;
    //    add switch to skip api check for minimal
    private boolean minimalOn;
    private List<String> configFolders;
    List<String> supportApis;

    private void dump() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Class, ApiMessageDescriptor> e : descriptors.entrySet()) {
            ApiMessageDescriptor desc = e.getValue();
            sb.append("\n-------------------------------------------");
            sb.append(String.format("\nname: %s", desc.getName()));
            sb.append(String.format("\nconfigured service id: %s", desc.getServiceId()));
            sb.append(String.format("\nconfig path: %s", desc.getConfigPath()));
            List<String> inc = new ArrayList<String>();
            for (ApiMessageInterceptor ic : desc.getInterceptors()) {
                inc.add(ic.getClass().getName());
            }
            sb.append(String.format("\ninterceptors: %s", inc));
            sb.append("\n-------------------------------------------");
        }

        logger.debug(String.format("ApiMessageDescriptor dump:\n%s", sb.toString()));
    }

    public ApiMessageProcessorImpl(Map<String, Object> config) {
        this.unitTestOn = CoreGlobalProperty.UNIT_TEST_ON;
        this.minimalOn = Platform.isMinimalOn();
        this.configFolders = (List<String>) config.get("serviceConfigFolders");
        this.supportApis = new java.util.concurrent.CopyOnWriteArrayList<>();

        registeredGlobalInterceptors = pluginRgty.getExtensionList(GlobalApiMessageInterceptor.class);
        installedGlobalInterceptors = populateGlobalInterceptors();

        try {
            JAXBContext context = JAXBContext.newInstance("org.zstack.portal.apimediator.schema");
            List<String> paths = new ArrayList<String>();
            for (String configFolder : this.configFolders) {
                paths.addAll(PathUtil.scanFolderOnClassPath(configFolder));
            }

            for (String p : paths) {
                if (!p.endsWith(".xml")) {
                    logger.warn(String.format("ignore %s which is not ending with .xml", p));
                    continue;
                }

                File cfg = new File(p);
                Unmarshaller unmarshaller = context.createUnmarshaller();
                Service schema = (Service) unmarshaller.unmarshal(cfg);
                createDescriptor(schema, cfg.getAbsolutePath(), null, null);
            }

            if (!this.unitTestOn) {
                dump();
            }
        } catch (JAXBException e) {
            throw new CloudRuntimeException(e);
        }
    }

    // beans: the Spring context of a feature plugin loaded at runtime, null for the platform's own messages
    private void prepareInterceptors(ApiMessageDescriptor desc, Service.Message mschema, Service schema, ApplicationContext beans) {
        ComponentLoader loader = Platform.getComponentLoader();
        List<ApiMessageInterceptor> interceptors = new ArrayList<ApiMessageInterceptor>();
        List<String> icNames = new ArrayList<String>();
        icNames.addAll(mschema.getInterceptor());
        icNames.addAll(schema.getInterceptor());
        for (String name : icNames) {
            try {
                ApiMessageInterceptor ic = beans == null ? loader.getComponentByBeanName(name)
                        : beans.getBean(name, ApiMessageInterceptor.class);
                interceptors.add(ic);
            } catch (NoSuchBeanDefinitionException ne) {
                if (this.minimalOn) {
                    continue;
                }
                if (!this.unitTestOn) {
                    throw new CloudRuntimeException(String.format("Cannot find ApiMessageInterceptor[%s] for message[%s] described in %s. Make sure the ApiMessageInterceptor is configured in spring bean xml file", name, desc.getName(), desc.getConfigPath()), ne);
                }
            }
        }

        namedInterceptors.put(desc.getClazz(), interceptors);
        installInterceptors(desc);
    }

    private void installInterceptors(ApiMessageDescriptor desc) {
        Set<GlobalApiMessageInterceptor> gis = new HashSet<GlobalApiMessageInterceptor>();
        for (Map.Entry<Class, Set<GlobalApiMessageInterceptor>> e : globalInterceptors.entrySet()) {
            Class baseMsgClz = e.getKey();
            if (baseMsgClz.isAssignableFrom(desc.getClazz())) {
                gis.addAll(e.getValue());
            }
        }

        List<ApiMessageInterceptor> globalInterceptors = new ArrayList<>();

        for (GlobalApiMessageInterceptor gi : gis) {
            if (logger.isTraceEnabled()) {
                logger.trace(String.format("install GlobalApiMessageInterceptor[%s] to message[%s]", gi.getClass().getName(), desc.getClazz().getName()));
            }
            globalInterceptors.add(gi);
        }

        for (GlobalApiMessageInterceptor gi : globalInterceptorsForAllMsg) {
            if (logger.isTraceEnabled()) {
                logger.trace(String.format("install GlobalApiMessageInterceptor[%s] to message[%s]", gi.getClass().getName(), desc.getClazz().getName()));
            }
            globalInterceptors.add(gi);
        }

        globalInterceptors.addAll(namedInterceptors.get(desc.getClazz()));
        globalInterceptors.sort(this.msgInterceptorComparator);

        desc.setInterceptors(globalInterceptors);
    }


    /**
     * API messages a feature plugin loaded at runtime declares in its service config files.
     */
    public synchronized void addServiceConfigs(List<File> files, ClassLoader cl, ApplicationContext beans) {
        try {
            JAXBContext context = JAXBContext.newInstance("org.zstack.portal.apimediator.schema");
            for (File cfg : files) {
                Service schema = (Service) context.createUnmarshaller().unmarshal(cfg);
                createDescriptor(schema, cfg.getAbsolutePath(), cl, beans);
            }
        } catch (JAXBException e) {
            throw new CloudRuntimeException(e);
        }
    }

    public synchronized void removeMessages(Collection<Class<?>> classes) {
        for (Class<?> clz : classes) {
            namedInterceptors.remove(clz);
            if (descriptors.remove(clz) != null) {
                supportApis.remove(clz.getSimpleName());
            }
        }
    }

    private void createDescriptor(Service schema, String cfgPath, ClassLoader cl, ApplicationContext beans) {
        for (Service.Message mschema : schema.getMessage()) {
            Class msgClz = null;
            try {
                msgClz = cl == null ? Class.forName(mschema.getName()) : Class.forName(mschema.getName(), true, cl);
            } catch (ClassNotFoundException e) {
                String err = String.format("unable to create ApiMessageDescriptor for message[name:%s, path:%s]", mschema.getName(), cfgPath);
                throw new CloudRuntimeException(err, e);
            }

            ApiMessageDescriptor old = descriptors.get(msgClz);
            if (old != null) {
                throw new CloudRuntimeException(String.format("Duplicate message description. Message[%s] is described in %s and %s", mschema.getName(), old.getConfigPath(), cfgPath));
            }

            ApiMessageDescriptor desc = new ApiMessageDescriptor();
            desc.setName(mschema.getName());
            String serviceId = mschema.getServiceId() != null ? mschema.getServiceId() : schema.getId();
            desc.setServiceId(serviceId);
            desc.setConfigPath(cfgPath);
            desc.setClazz(msgClz);

            prepareInterceptors(desc, mschema, schema, beans);
            List<org.zstack.header.Service> services = new ArrayList<>(pluginRgty.getExtensionList(org.zstack.header.Service.class));
            // a feature plugin's services are registered after its APIs, from its own context
            if (beans != null) {
                services.addAll(beans.getBeansOfType(org.zstack.header.Service.class).values());
            }
            if (services.stream().anyMatch(it -> bus.makeLocalServiceId(desc.getServiceId()).equals(it.getId()))) {
                supportApis.add(desc.getClazz().getSimpleName());
            }
            buildApiParams(desc);

            descriptors.put(msgClz, desc);
        }
    }

    private void buildApiParams(ApiMessageDescriptor desc) {
        Class msgClz = desc.getClazz();
        List<Field> fields = FieldUtils.getAllFields(msgClz);

        class FP {
            Field field;
            APIParam param;
        }

        Map<String, FP> fmap = new HashMap<String, FP>();
        for (Field f : fields) {
            APIParam at = f.getAnnotation(APIParam.class);
            if (at == null) {
                continue;
            }

            FP fp = new FP();
            fp.field = f;
            fp.param = f.getAnnotation(APIParam.class);
            fmap.put(f.getName(), fp);
        }

        OverriddenApiParams at = desc.getClazz().getAnnotation(OverriddenApiParams.class);
        if (at != null) {
            for (OverriddenApiParam atp : at.value()) {
                Field f = FieldUtils.getField(atp.field(), msgClz);
                if (f == null) {
                    throw new CloudRuntimeException(String.format("cannot find the field[%s] specified in @OverriddenApiParam of class[%s]",
                            atp.field(), msgClz));
                }

                FP fp = new FP();
                fp.field = f;
                fp.param = atp.param();
                fmap.put(atp.field(), fp);
            }
        }

        for (FP fp : fmap.values()) {
            desc.getFieldApiParams().put(fp.field, fp.param);
        }
    }

    @Override
    public APIMessage process(APIMessage msg) throws ApiMessageInterceptionException {
        if (!registeredGlobalInterceptors.equals(installedGlobalInterceptors)) {
            reinstallGlobalInterceptors();
        }

        ApiMessageDescriptor desc = descriptors.get(msg.getClass());
        if (desc == null) {
            throw new CloudRuntimeException(String.format("Message[%s] has no ApiMessageDescriptor", msg.getClass().getName()));
        }

        for (ApiMessageInterceptor ic : desc.getInterceptors()) {
            String pluginId = FeaturePlugins.pluginIdOf(ic.getClass());
            msg = pluginId == null ? ic.intercept(msg) : interceptInPlugin(pluginId, ic, msg);
        }

        return msg;
    }

    // all APIs share a few threads: one of a plugin's checks that hangs must not hold them
    private APIMessage interceptInPlugin(String pluginId, ApiMessageInterceptor ic, APIMessage msg) {
        // the check may still change its message when it is no longer waited for: the API goes on with a copy
        String asked = CloudBusGson.toJson(msg);
        Object[] answer = pluginCalls.callOrPass(thdf, pluginId,
                String.format("%s-%x", ic.getClass().getName(), System.identityHashCode(ic)),
                String.format("for %s[id:%s]", msg.getClass().getSimpleName(), msg.getId()),
                () -> FeaturePlugins.pluginIdOf(ic.getClass()) != null, pluginBoundMillis, () -> {
                    try {
                        return new Object[]{ic.intercept(msg)};
                    } catch (RuntimeException refusal) {
                        return new Object[]{refusal};
                    }
                });
        if (answer == null) {
            return (APIMessage) CloudBusGson.fromJson(asked);
        }
        if (answer[0] instanceof RuntimeException) {
            throw (RuntimeException) answer[0];
        }
        return (APIMessage) answer[0];
    }

    @Override
    public ApiMessageDescriptor getApiMessageDescriptor(APIMessage msg) {
        return descriptors.get(msg.getClass());
    }

    @Override
    public List<String> getSupportApis() {
        return supportApis;
    }

    // a feature plugin loaded or unloaded at runtime changed the global interceptors
    private synchronized void reinstallGlobalInterceptors() {
        if (registeredGlobalInterceptors.equals(installedGlobalInterceptors)) {
            return;
        }

        List<GlobalApiMessageInterceptor> registered = populateGlobalInterceptors();
        try {
            for (ApiMessageDescriptor desc : descriptors.values()) {
                installInterceptors(desc);
            }
        } finally {
            // last: an API that meets the change meanwhile waits for the descriptors; also after a failure, which would
            // come again with every API
            installedGlobalInterceptors = registered;
        }
        logger.info(String.format("global API interceptors changed, reinstalled the interceptors of %s APIs",
                descriptors.size()));
    }

    private List<GlobalApiMessageInterceptor> populateGlobalInterceptors() {
        List<GlobalApiMessageInterceptor> registered =
                new ArrayList<GlobalApiMessageInterceptor>(registeredGlobalInterceptors);
        Map<Class, Set<GlobalApiMessageInterceptor>> byMsg = new HashMap<Class, Set<GlobalApiMessageInterceptor>>();
        Set<GlobalApiMessageInterceptor> forAllMsg = new HashSet<GlobalApiMessageInterceptor>();
        for (GlobalApiMessageInterceptor gi : registered) {
            if (gi.getMessageClassToIntercept() == null) {
                forAllMsg.add(gi);
            } else {
                for (Class msgClz : gi.getMessageClassToIntercept()) {
                    Set<GlobalApiMessageInterceptor> gis = byMsg.get(msgClz);
                    if (gis == null) {
                        gis = new HashSet<GlobalApiMessageInterceptor>();
                        byMsg.put(msgClz, gis);
                    }
                    gis.add(gi);
                }
            }
        }

        globalInterceptors = byMsg;
        globalInterceptorsForAllMsg = forAllMsg;
        return registered;
    }
}
