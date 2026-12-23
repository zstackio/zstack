package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.reflections.Reflections;
import org.reflections.scanners.Scanners;
import org.reflections.util.ClasspathHelper;
import org.reflections.util.ConfigurationBuilder;
import org.reflections.util.FilterBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.abstraction.PluginDriver;
import org.zstack.abstraction.PluginValidator;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.GLock;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.AbstractService;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.external.plugin.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.plugin.contract.ContractVersion;
import org.zstack.header.plugin.sdk.LicenseCheckPoint;
import org.zstack.header.plugin.sdk.PluginDescriptor;
import org.zstack.header.plugin.sdk.PluginLicenseChecker;
import org.zstack.header.plugin.sdk.PluginUsageChecker;
import org.zstack.header.managementnode.ManagementNodeVO;
import org.zstack.header.managementnode.ManagementNodeVO_;
import org.zstack.header.message.APIDeleteMessage;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.utils.Bash;
import org.zstack.utils.ShellResult;
import org.zstack.utils.ShellUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * PluginManagerImpl implementation of PluginManager.
 */
public class PluginManagerImpl extends AbstractService implements PluginManager {
    private static final CLogger logger = Utils.getLogger(PluginManagerImpl.class);
    private static final long PLUGIN_DRIVER_REGISTRATION_LOCK_TIMEOUT = TimeUnit.MINUTES.toSeconds(2);
    public static final String FEATURE_PLUGIN_OPERATION_SIGNATURE = "feature-plugin-operation";
    // the transient systemd unit zstack-ctl plugin apply runs in, it outlives the management node it stops
    static final String APPLY_UNIT = "zstack-feature-plugin-apply";
    // what restarting one management node is expected to take
    private static final int APPLY_SECONDS_PER_NODE = 180;

    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private CloudBus bus;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private ErrorFacade errf;
    @Autowired
    private FeaturePluginCoordinator coordinator;
    @Autowired
    private PluginRegistry pluginRgty;

    private final Set<Class<? extends PluginDriver>> pluginMetadata = new HashSet<>();
    private final Map<String, PluginDriver> pluginInstances = new ConcurrentHashMap<>();
    private final Map<Class<? extends PluginDriver>, List<PluginDriver>>
            pluginRegisters = new HashMap<>();
    private final Map<Class<? extends PluginDriver>, PluginValidator>
            pluginValidators = new HashMap<>();
    private final Map<String, URLClassLoader> pluginClassLoaders = new ConcurrentHashMap<>();
    private final Map<String, FeaturePluginDriverRegistration> featurePluginDriverRegistrations = new ConcurrentHashMap<>();
    private FeaturePluginDriverScan currentFeaturePluginDriverScan;
    private String fileDirPath = PathUtil.join(CoreGlobalProperty.DATA_DIR, "/plugins/");

    private static class FeaturePluginDriverScan {
        private final String jarPath;
        private final Map<String, PluginDriver> registrations = new HashMap<>();
        private final boolean featurePluginOwned;
        private ClassLoader classLoader;
        private boolean complete = true;

        private FeaturePluginDriverScan(String jarPath, boolean featurePluginOwned) {
            this.jarPath = jarPath;
            this.featurePluginOwned = featurePluginOwned;
        }
    }

    private static class FeaturePluginDriverRegistration {
        private final String jarPath;
        private final String jarKey;
        private final PluginDriver driver;

        private FeaturePluginDriverRegistration(String jarPath, String jarKey, PluginDriver driver) {
            this.jarPath = jarPath;
            this.jarKey = jarKey;
            this.driver = driver;
        }
    }

    public String getFileDirPath() {
        return fileDirPath;
    }

    public void setFileDirPath(String fileDirPath) {
        this.fileDirPath = fileDirPath;
    }

    private void collectPluginProtocolMetadata() {
        ConfigurationBuilder builder = ConfigurationBuilder.build()
                .setUrls(ClasspathHelper.forPackage("org.zstack"))
                .setScanners(Scanners.SubTypes, Scanners.MethodsAnnotated,
                        Scanners.FieldsAnnotated, Scanners.TypesAnnotated,
                        Scanners.MethodsParameter)
                .setExpandSuperTypes(false)
                .filterInputsBy(new FilterBuilder().includePackage("org.zstack"));
        Reflections reflections = new Reflections(builder);
        reflections.getSubTypesOf(PluginDriver.class).forEach(clz -> {
            if (!clz.getCanonicalName().contains("org.zstack.abstraction")
                    || !clz.isInterface()) {
                return;
            }

            if (pluginMetadata.contains(clz)) {
                throw new CloudRuntimeException(
                        String.format("duplicate PluginProtocol[name: %s]", clz));
            }

            pluginMetadata.add(clz);
        });
    }

    protected void registerPluginAsSingleton(
            Class<? extends PluginDriver> pluginRegisterClz,
            Class<? extends PluginDriver> pluginDriverClz) {
        try {
            PluginDriver pluginDriver = pluginRegisterClz
                    .getConstructor()
                    .newInstance();

            if (pluginValidators.containsKey(pluginRegisterClz)) {
                pluginValidators.get(pluginRegisterClz).validate(pluginDriver);
            }

            // String format all String methods of plugin from pluginRegister to logger.debug
            logger.debug(String.format("%s[class: %s, productKey: %s, version: %s," +
                            " capabilities: %s, description: %s, vendor: %s, url: %s," +
                            " license: %s]",
                    pluginInstances.containsKey(pluginDriver.uuid()) ? "reload plugin" : "register plugin",
                    pluginRegisterClz,
                    pluginDriver.uuid(),
                    pluginDriver.version(),
                    JSONObjectUtil.toJsonString(pluginDriver.features()),
                    pluginDriver.description(),
                    pluginDriver.vendor(),
                    pluginDriver.url(),
                    pluginDriver.license()));

            verifyPluginProduct(pluginDriver);

            persistPluginDriver(pluginDriver);

            pluginInstances.put(pluginDriver.uuid(), pluginDriver);
            List<PluginDriver> registeredPlugins = pluginRegisters.computeIfAbsent(
                    pluginDriverClz, k -> new ArrayList<>());
            registeredPlugins.removeIf(registered -> Objects.equals(
                    registered.uuid(), pluginDriver.uuid()));
            registeredPlugins.add(pluginDriver);
        } catch (Exception e) {
            throw new CloudRuntimeException(e);
        }
    }

    protected void persistPluginDriver(PluginDriver pluginDriver) {
        GLock lock = createPluginDriverRegistrationLock(pluginDriver.uuid());
        lock.lock();
        try {
            upsertPluginDriver(pluginDriver);
        } finally {
            lock.unlock();
        }
    }

    protected GLock createPluginDriverRegistrationLock(String pluginUuid) {
        String lockUuid = UUID.nameUUIDFromBytes(pluginUuid.getBytes(StandardCharsets.UTF_8)).toString();
        return new GLock(String.format("plugin-driver-%s", lockUuid),
                PLUGIN_DRIVER_REGISTRATION_LOCK_TIMEOUT, dbf);
    }

    protected void upsertPluginDriver(PluginDriver pluginDriver) {
        PluginDriverVO vo = dbf.findByUuid(pluginDriver.uuid(), PluginDriverVO.class);
        boolean newPlugin = vo == null;
        if (newPlugin) {
            vo = new PluginDriverVO();
            vo.setUuid(pluginDriver.uuid());
        }

        vo.setName(pluginDriver.name());
        vo.setVendor(pluginDriver.vendor());
        vo.setFeatures(JSONObjectUtil.toJsonString(pluginDriver.features()));
        vo.setType(pluginDriver.type());
        vo.setDescription(pluginDriver.description());
        vo.setVersion(pluginDriver.version());
        vo.setLicense(pluginDriver.license());
        vo.setOptionTypes(JSONObjectUtil.toJsonString(pluginDriver.optionTypes()));
        if (newPlugin) {
            dbf.persist(vo);
        } else {
            dbf.update(vo);
        }
    }

    private void getPluginInterfaceSingletons(Class<? extends PluginDriver> abstractPluginClz) {
        Platform.getReflections()
                .getSubTypesOf(abstractPluginClz)
                .forEach(pluginDriverClz -> {
                    if (pluginDriverClz.isInterface()) {
                        return;
                    }

                    registerPluginAsSingleton(pluginDriverClz, abstractPluginClz);
                });
    }

    private void loadPluginsFromMetadata() {
        pluginMetadata.forEach(this::getPluginInterfaceSingletons);

        pluginRegisters.forEach((pluginClazz, instanceList) -> {
            PluginValidator validator = pluginValidators.get(pluginClazz);
            if (validator == null) {
                return;
            }

            validator.validateAllPlugins(instanceList);
        });
    }

    private void verifyPluginProduct(PluginDriver pluginDriver) {
        if (!PluginGlobalConfig.ALLOW_UNKNOWN_PRODUCT_PLUGIN.value(Boolean.class)
                && pluginDriver.uuid() == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10000, "unknown product plugin name: %s",
                    pluginDriver.name()));
        }

        if (pluginDriver.name() == null
                || pluginDriver.uuid() == null
                || pluginDriver.vendor() == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10001, "plugin[%s] name," +
                    " productKey and vendor cannot be null",
                    pluginDriver.getClass()));
        }

        doVerification(pluginDriver.name(), pluginDriver.uuid());
    }

    private void doVerification(String productName, String productKey) {
        // TODO: verify plugin driver
    }

    private void collectPluginValidators(Class<?> validatorClazz) throws NoSuchMethodException, InvocationTargetException, InstantiationException, IllegalAccessException {
        PluginValidator pluginValidator = ((Class<? extends PluginValidator>) validatorClazz).getConstructor().newInstance();
        pluginValidators.put(pluginValidator.pluginClass(), pluginValidator);
    }

    @Override
    public boolean start() {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            return true;
        }
        new Bash() {
            @Override
            protected void scripts() {
                mkdirs(fileDirPath);
            }
        }.execute();
        File dir = new File(fileDirPath);
        if (dir.isDirectory() && dir.canRead()) {
            scanAndLoadPlugins(fileDirPath, true);
        } else {
            logger.warn(String.format("plugin driver directory[%s] is not readable, this management node starts without" +
                    " plugin drivers", fileDirPath));
        }
        return true;
    }

    @Override
    public boolean stop() {
        pluginClassLoaders.forEach(this::closePluginClassLoader);
        pluginClassLoaders.clear();
        return true;
    }

    @Override
    public boolean isFeatureSupported(String pluginProductKey,
                                         String capability) {
        if (logger.isTraceEnabled()) {
            logger.trace(String.format("check plugin[%s] capability[%s]",
                    pluginProductKey, capability));
            logger.trace(String.format("plugin features %s",
                    JSONObjectUtil.toJsonString(pluginInstances
                            .get(pluginProductKey)
                            .features())));
            logger.trace(String.format("plugin feature state: %s",
                    JSONObjectUtil.toJsonString(pluginInstances
                            .get(pluginProductKey)
                            .features().get(capability) == Boolean.TRUE)));
        }

        if (pluginInstances.get(pluginProductKey)
                .features() == null) {
            return true;
        }

        return pluginInstances.get(pluginProductKey)
                .features()
                .get(capability) == Boolean.TRUE;
    }

    @Override
    public <T extends PluginDriver> T getPlugin(String pluginProductKey) {
        if (!pluginInstances.containsKey(pluginProductKey)) {
            throw new CloudRuntimeException(String.format("Unsupported plugin %s",
                    pluginProductKey));
        }

        return (T) pluginInstances.get(pluginProductKey);
    }

    @Override
    public <T extends PluginDriver> List<T> getPluginList(Class<? extends PluginDriver> pluginClass) {
        return (List<T>) pluginRegisters.get(pluginClass);
    }

    @Override
    public boolean isPluginTypeExist(Class<? extends PluginDriver> pluginClass, String type) {
        return pluginRegisters.get(pluginClass)
                .stream()
                .anyMatch(plugin -> plugin.type().equals(type));
    }

    @Override
    public <T extends PluginDriver> T getPlugin(Class<? extends PluginDriver> pluginClass, String type) {
        if (pluginRegisters.get(pluginClass)
                .stream()
                .filter(plugin -> plugin.type().equals(type))
                .count() > 1) {
            throw new CloudRuntimeException(String.format("multi plugin with same type %s", type));
        }

        return (T) pluginRegisters.get(pluginClass)
                .stream()
                .filter(plugin -> plugin.type().equals(type))
                .findFirst()
                .orElse(null);
    }

    @Override
    public <T extends PluginDriver> T newDriverInstance(String pluginProductKey) {
        PluginDriver singleton = pluginInstances.get(pluginProductKey);
        if (singleton == null) {
            throw new CloudRuntimeException(String.format("Unsupported plugin %s", pluginProductKey));
        }

        try {
            return (T) singleton.getClass().getConstructor().newInstance();
        } catch (Exception e) {
            throw new CloudRuntimeException(
                    String.format("Failed to create new instance of plugin %s", pluginProductKey), e);
        }
    }

    @Override
    public void handleMessage(Message msg) {
        if (msg instanceof APIRefreshPluginDriversMsg) {
            handle((APIRefreshPluginDriversMsg) msg);
        } else if (msg instanceof APIDeletePluginDriversMsg) {
            handle((APIDeletePluginDriversMsg) msg);
        } else if (msg instanceof APIGetFeaturePluginsMsg) {
            handle((APIGetFeaturePluginsMsg) msg);
        } else if (msg instanceof APIGetFeaturePluginPackagesMsg) {
            handle((APIGetFeaturePluginPackagesMsg) msg);
        } else if (msg instanceof APIAddFeaturePluginPackageMsg) {
            handle((APIAddFeaturePluginPackageMsg) msg);
        } else if (msg instanceof APIInstallFeaturePluginMsg) {
            handle((APIInstallFeaturePluginMsg) msg);
        } else if (msg instanceof APIUninstallFeaturePluginMsg) {
            handle((APIUninstallFeaturePluginMsg) msg);
        } else if (msg instanceof APICheckFeaturePluginUninstallMsg) {
            handle((APICheckFeaturePluginUninstallMsg) msg);
        } else if (msg instanceof APIApplyFeaturePluginsMsg) {
            handle((APIApplyFeaturePluginsMsg) msg);
        } else {
            handleLocalMessage(msg);
        }
    }

    private void handleLocalMessage(Message msg) {
        if (msg instanceof RefreshPluginDriversMsg) {
            handle((RefreshPluginDriversMsg) msg);
        } else if (msg instanceof SyncFeaturePluginPackageMsg) {
            coordinator.handle((SyncFeaturePluginPackageMsg) msg);
        } else if (msg instanceof FetchFeaturePluginPackageMsg) {
            coordinator.handle((FetchFeaturePluginPackageMsg) msg);
        } else if (msg instanceof GetFeaturePluginsOnNodeMsg) {
            coordinator.handle((GetFeaturePluginsOnNodeMsg) msg);
        } else if (msg instanceof DeletePluginDriversMsg) {
            handle((DeletePluginDriversMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    protected List<File> getJarFiles(String dirPath) {
        File dir = new File(dirPath);
        if (!dir.isDirectory() || !dir.canRead()) {
            throw new CloudRuntimeException(String.format("plugin driver directory[%s] is not readable", dirPath));
        }

        File[] files = dir.listFiles((file) -> file.isFile() && file.getName().endsWith(".jar"));
        if (files == null) {
            throw new CloudRuntimeException(String.format("cannot list plugin driver directory[%s]", dirPath));
        }

        List<File> jarFiles = new ArrayList<>();
        Collections.addAll(jarFiles, files);
        return jarFiles;
    }

    protected synchronized void loadPluginsFromJar(File jarFile) {
        loadPluginsFromJar(jarFile, currentFeaturePluginDriverScan);
    }

    private void loadPluginsFromJar(File jarFile, FeaturePluginDriverScan scan) {
        URL jarUrl;
        String classLoaderKey;
        try {
            jarUrl = jarFile.toURI().toURL();
            classLoaderKey = pluginJarKey(jarFile);
        } catch (IOException e) {
            throw new CloudRuntimeException(String.format("invalid plugin jar path[%s]",
                    jarFile.getAbsolutePath()), e);
        }

        if (scan != null) {
            scan.classLoader = pluginClassLoaders.get(classLoaderKey);
        }
        URLClassLoader classLoader = pluginClassLoaders.get(classLoaderKey);
        boolean newClassLoader = classLoader == null;
        if (newClassLoader) {
            classLoader = new URLClassLoader(new URL[]{jarUrl}, getClass().getClassLoader());
        }
        if (scan != null) {
            scan.classLoader = classLoader;
        }
        logger.debug(String.format("plugin jar[%s] uses class loader[%s], reused[%s], key[%s]",
                jarFile.getAbsolutePath(), System.identityHashCode(classLoader),
                !newClassLoader, classLoaderKey));

        boolean retainClassLoader = !newClassLoader;
        List<Throwable> registrationFailures = new ArrayList<>();
        try {
            try (JarFile jar = new JarFile(jarFile)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String entryName = entry.getName();
                    if (!entryName.endsWith(".class")) {
                        continue;
                    }

                    if (entryName.matches(".*\\$\\d+\\.class$")) {
                        continue;
                    }

                    if (entryName.contains("Test")) {
                        continue;
                    }

                    String className = entryName.replace('/', '.').substring(0, entryName.length() - 6);
                    Class<?> tempClazz;
                    try {
                        tempClazz = classLoader.loadClass(className);
                    } catch (Throwable t) {
                        if (scan != null) {
                            scan.complete = false;
                        }
                        logger.warn(String.format("failed to load class[%s] from plugin jar[%s]",
                                className, jarFile.getAbsolutePath()), t);
                        continue;
                    }

                    try {
                        if (PluginValidator.class.isAssignableFrom(tempClazz)
                                && !tempClazz.isInterface()
                                && !Modifier.isAbstract(tempClazz.getModifiers())) {
                            collectPluginValidators(tempClazz);
                            continue;
                        }
                        if (!PluginDriver.class.isAssignableFrom(tempClazz)
                                || tempClazz.isInterface()
                                || Modifier.isAbstract(tempClazz.getModifiers())) {
                            continue;
                        }

                        registerPluginAsSingleton((Class<? extends PluginDriver>) tempClazz,
                                (Class<? extends PluginDriver>) tempClazz.getInterfaces()[0]);
                    } catch (Throwable t) {
                        logger.error(String.format("failed to register plugin class[%s] from jar[%s]",
                                className, jarFile.getAbsolutePath()), t);
                        registrationFailures.add(new CloudRuntimeException(String.format(
                                "failed to register plugin class[%s]", className), t));
                    }
                }
            }

            throwPluginLoadFailures(String.format("plugin jar[%s]", jarFile.getAbsolutePath()), registrationFailures);
            if (newClassLoader) {
                pluginClassLoaders.put(classLoaderKey, classLoader);
                retainClassLoader = true;
            }
        } catch (IOException | SecurityException t) {
            if (scan != null) {
                scan.complete = false;
            }
            logger.warn(String.format("skip unreadable plugin jar[%s]",
                    jarFile.getAbsolutePath()), t);
        } finally {
            if (!retainClassLoader) {
                closePluginClassLoader(classLoaderKey, classLoader);
            }
        }
    }

    private void closePluginClassLoader(String classLoaderKey, URLClassLoader classLoader) {
        try {
            classLoader.close();
        } catch (IOException e) {
            logger.warn(String.format("failed to close plugin class loader[%s]", classLoaderKey), e);
        }
    }

    protected void scanAndLoadPlugins(String directoryPath) {
        scanAndLoadPlugins(directoryPath, false);
    }

    // starting: what is wrong with the drivers of feature plugins is only logged, the management node starts without them
    private synchronized void scanAndLoadPlugins(String directoryPath, boolean starting) {
        List<Throwable> loadFailures = new ArrayList<>();
        List<File> jarFiles = getJarFiles(directoryPath);
        Set<String> denied = new HashSet<>();
        Set<String> featurePluginDriverJars;
        try {
            featurePluginDriverJars = featurePluginDriverJars(directoryPath, denied);
        } catch (IOException | CloudRuntimeException e) {
            // Do not execute jars while ownership and the required add-ons are unknown.
            if (starting) {
                logger.warn("cannot tell which plugin drivers belong to feature plugins, none is loaded", e);
                return;
            }
            throw e instanceof CloudRuntimeException ? (CloudRuntimeException) e : new CloudRuntimeException(e);
        }
        boolean complete = true;
        Map<String, String> jarKeys = new HashMap<>();
        for (File jarFile : jarFiles) {
            try {
                String path = jarFile.getCanonicalPath();
                if (!denied.contains(path)) {
                    jarKeys.put(path, pluginJarKey(jarFile));
                }
            } catch (IOException e) {
                loadFailures.add(e);
                complete = false;
            }
        }
        if (complete) {
            for (FeaturePluginDriverRegistration registration : featurePluginDriverRegistrations.values()) {
                if (registration.jarKey.equals(jarKeys.get(registration.jarPath))) {
                    featurePluginDriverJars.add(registration.jarPath);
                }
            }
        }
        Map<String, Map<String, PluginDriver>> scannedDrivers = new HashMap<>();
        for (File jarFile : jarFiles) {
            FeaturePluginDriverScan scan;
            try {
                String jarPath = jarFile.getCanonicalPath();
                if (denied.contains(jarPath)) {
                    continue;
                }
                scan = new FeaturePluginDriverScan(jarPath, featurePluginDriverJars.contains(jarPath));
            } catch (IOException e) {
                loadFailures.add(e);
                complete = false;
                continue;
            }

            currentFeaturePluginDriverScan = scan;
            try {
                loadPluginsFromJar(jarFile);
                if (scan.classLoader == null) {
                    scan.complete = false;
                } else if (scan.featurePluginOwned) {
                    for (PluginDriver driver : pluginInstances.values()) {
                        if (driver.getClass().getClassLoader() == scan.classLoader) {
                            scan.registrations.put(driver.uuid(), driver);
                        }
                    }
                }
            } catch (Throwable t) {
                logger.error(String.format("failed to load plugin jar[%s]", jarFile.getAbsolutePath()), t);
                if (!starting || !scan.featurePluginOwned) {
                    loadFailures.add(t);
                }
                scan.complete = false;
            } finally {
                currentFeaturePluginDriverScan = null;
            }
            if (scan.complete) {
                scannedDrivers.put(scan.jarPath, scan.registrations);
            } else {
                complete = false;
            }
        }

        if (complete && loadFailures.isEmpty()) {
            Set<String> obsoleteFeaturePluginJars = new HashSet<>();
            for (Map.Entry<String, Map<String, PluginDriver>> jarEntry : scannedDrivers.entrySet()) {
                for (Map.Entry<String, PluginDriver> driverEntry : jarEntry.getValue().entrySet()) {
                    if (pluginInstances.get(driverEntry.getKey()) == driverEntry.getValue()) {
                        FeaturePluginDriverRegistration previous =
                                featurePluginDriverRegistrations.get(driverEntry.getKey());
                        if (previous != null && !previous.jarPath.equals(jarEntry.getKey())
                                && !featurePluginDriverJars.contains(previous.jarPath)) {
                            obsoleteFeaturePluginJars.add(previous.jarPath);
                        }
                        featurePluginDriverRegistrations.put(driverEntry.getKey(),
                                new FeaturePluginDriverRegistration(jarEntry.getKey(),
                                        jarKeys.get(jarEntry.getKey()), driverEntry.getValue()));
                    }
                }
            }
            unregisterRemovedFeaturePluginDrivers(scannedDrivers, featurePluginDriverJars);
            closeUnusedFeaturePluginClassLoaders(obsoleteFeaturePluginJars);
        }
        throwPluginLoadFailures(String.format("plugin directory[%s]", directoryPath), loadFailures);
    }

    private String pluginJarKey(File jarFile) throws IOException {
        return String.format("%s:%s:%s", jarFile.getCanonicalPath(), jarFile.length(), jarFile.lastModified());
    }

    private Set<String> featurePluginDriverJars(String directoryPath, Set<String> denied) throws IOException {
        File recordDir = FeaturePlugins.recordDir();
        if (!recordDir.exists()) {
            return new HashSet<>();
        }
        File[] records = recordDir.listFiles((dir, name) -> name.endsWith(".files"));
        if (records == null) {
            throw new CloudRuntimeException(String.format("cannot list feature plugin records[%s]", recordDir));
        }

        String driverDir = new File(directoryPath).getCanonicalPath() + File.separator;
        Set<String> jars = new HashSet<>();
        FeaturePlugins.refresh();
        Map<String, FeaturePluginInventory> owners = new HashMap<>();
        for (FeaturePluginInventory plugin : FeaturePlugins.records()) {
            owners.put(plugin.getId(), plugin);
        }
        for (File record : records) {
            String id = record.getName().substring(0, record.getName().length() - ".files".length());
            FeaturePluginInventory owner = owners.get(id);
            Boolean allowed = null;
            for (String path : FileUtils.readLines(record, StandardCharsets.UTF_8)) {
                if (!path.endsWith(".jar")) {
                    continue;
                }
                String canonicalPath = new File(path).getCanonicalPath();
                if (canonicalPath.startsWith(driverDir)) {
                    if (allowed == null) {
                        allowed = owner != null && owner.getStatus() == null && (owner.getLicenseAddon() == null ||
                                coordinator.licenseError(new PluginDescriptor(id, owner.getVersion(), owner.getLicenseAddon()),
                                        LicenseCheckPoint.LOAD) == null);
                    }
                    (allowed ? jars : denied).add(canonicalPath);
                }
            }
        }
        jars.removeAll(denied);
        return jars;
    }

    private void unregisterRemovedFeaturePluginDrivers(Map<String, Map<String, PluginDriver>> scannedDrivers,
                                                        Set<String> featurePluginDriverJars) {
        Set<String> removedJars = new HashSet<>();
        for (Map.Entry<String, FeaturePluginDriverRegistration> entry :
                new ArrayList<>(featurePluginDriverRegistrations.entrySet())) {
            String uuid = entry.getKey();
            FeaturePluginDriverRegistration registration = entry.getValue();
            if (pluginInstances.get(uuid) != registration.driver) {
                featurePluginDriverRegistrations.remove(uuid, registration);
                if (!featurePluginDriverJars.contains(registration.jarPath)
                        && !scannedDrivers.containsKey(registration.jarPath)) {
                    removedJars.add(registration.jarPath);
                }
                continue;
            }

            Map<String, PluginDriver> scanned = scannedDrivers.get(registration.jarPath);
            if (scannedDrivers.containsKey(registration.jarPath)
                    && !featurePluginDriverJars.contains(registration.jarPath)) {
                continue;
            }
            if (featurePluginDriverJars.contains(registration.jarPath) && scanned == null) {
                continue;
            }
            if (scanned != null && scanned.get(uuid) == registration.driver) {
                continue;
            }

            unregisterPluginDriverInstance(uuid, registration.driver);
            featurePluginDriverRegistrations.remove(uuid, registration);
            if (!featurePluginDriverJars.contains(registration.jarPath)) {
                removedJars.add(registration.jarPath);
            }
        }
        closeUnusedFeaturePluginClassLoaders(removedJars);
    }

    private void closeUnusedFeaturePluginClassLoaders(Set<String> removedJars) {
        for (Map.Entry<String, URLClassLoader> entry : new ArrayList<>(pluginClassLoaders.entrySet())) {
            URLClassLoader classLoader = entry.getValue();
            String jarPath = pluginClassLoaderJarPath(classLoader);
            if (jarPath == null || !removedJars.contains(jarPath)) {
                continue;
            }

            pluginValidators.entrySet().removeIf(validator -> validator.getKey().getClassLoader() == classLoader
                    || validator.getValue().getClass().getClassLoader() == classLoader);
            boolean inUse = pluginInstances.values().stream()
                    .anyMatch(driver -> driver.getClass().getClassLoader() == classLoader)
                    || pluginValidators.values().stream()
                    .anyMatch(validator -> validator.getClass().getClassLoader() == classLoader);
            if (!inUse && pluginClassLoaders.remove(entry.getKey(), classLoader)) {
                closePluginClassLoader(entry.getKey(), classLoader);
            }
        }
    }

    private String pluginClassLoaderJarPath(URLClassLoader classLoader) {
        for (URL url : classLoader.getURLs()) {
            try {
                if ("file".equals(url.getProtocol())) {
                    return new File(url.toURI()).getCanonicalPath();
                }
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private boolean unregisterPluginDriverInstance(String uuid, PluginDriver expected) {
        if (expected == null || !pluginInstances.remove(uuid, expected)) {
            return false;
        }
        pluginRegisters.values().forEach(registered -> registered.removeIf(driver -> driver == expected));
        return true;
    }

    private void throwPluginLoadFailures(String source, List<Throwable> failures) {
        if (failures.isEmpty()) {
            return;
        }

        CloudRuntimeException error = new CloudRuntimeException(String.format(
                "failed to load plugins from %s: %s", source,
                failures.stream().map(Throwable::toString).collect(java.util.stream.Collectors.joining("; "))));
        failures.forEach(error::addSuppressed);
        throw error;
    }

    private void handle(RefreshPluginDriversMsg msg) {
        RefreshPluginDriversReply reply = new RefreshPluginDriversReply();
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return getName();
            }

            @Override
            public void run(SyncTaskChain chain) {
                try {
                    scanAndLoadPlugins(fileDirPath);
                } catch (Throwable t) {
                    reply.setError(errf.throwableToInternalError(t));
                }
                bus.reply(msg, reply);
                chain.next();
            }

            @Override
            public String getName() {
                return String.format("refresh-%s-plugin-drivers", fileDirPath);
            }
        });
    }

    private void handle(DeletePluginDriversMsg msg) {
        DeletePluginDriversReply reply = new DeletePluginDriversReply();
        unregisterPluginDriverInstance(msg.getUuid(), pluginInstances.get(msg.getUuid()));
        if (msg.getDeletionMode() == APIDeleteMessage.DeletionMode.Permissive) {
            SQL.New(PluginDriverVO.class).eq(PluginDriverVO_.uuid, msg.getUuid()).set(PluginDriverVO_.deleted, true).update();
        } else {
            SQL.New(PluginDriverVO.class).eq(PluginDriverVO_.uuid, msg.getUuid()).hardDelete();
        }
        bus.reply(msg, reply);
    }

    private void handle(APIDeletePluginDriversMsg msg) {
        APIDeletePluginDriversEvent event = new APIDeletePluginDriversEvent(msg.getId());
        new While<>(Q.New(ManagementNodeVO.class).select(ManagementNodeVO_.uuid).listValues()).step((mnUuid, com) -> {
            DeletePluginDriversMsg rmsg = new DeletePluginDriversMsg();
            rmsg.setUuid(msg.getUuid());
            rmsg.setDeletionMode(msg.getDeletionMode());
            bus.makeServiceIdByManagementNodeId(rmsg, SERVICE_ID, (String) mnUuid);
            bus.send(rmsg, new CloudBusCallBack(com) {
                @Override
                public void run(MessageReply reply) {
                    if (!reply.isSuccess()) {
                        com.addError(reply.getError());
                        com.allDone();
                        return;
                    }

                    com.done();
                }
            });
        }, 2).run(new WhileDoneCompletion(msg) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    event.setError(errorCodeList.getCauses().get(0));
                }

                bus.publish(event);
            }
        });
    }

    private void handle(APIGetFeaturePluginsMsg msg) {
        // the other management nodes are asked as well, off the message thread
        thdf.submit(new Task<Void>() {
            @Override
            public Void call() {
                APIGetFeaturePluginsReply reply = new APIGetFeaturePluginsReply();
                try {
                    List<FeaturePluginInventory> inventories = coordinator.installedOnAllNodes(reply);
                    FeaturePlugins.setHosts(inventories, coordinator.deployingHosts());
                    reply.setInventories(inventories);
                    reply.setLastApply(FeaturePlugins.lastApply());
                    reply.setContractVersion(ContractVersion.CURRENT);
                } catch (Exception e) {
                    reply.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s", e.getMessage()));
                }
                bus.reply(msg, reply);
                return null;
            }

            @Override
            public String getName() {
                return "get-feature-plugins";
            }
        });
    }

    private interface FeaturePluginOperation {
        // returns what to run after the API result is published, null if nothing
        Runnable run() throws Exception;
    }

    private List<FeaturePluginPackageInventory> listFeaturePluginPackages() {
        return coordinator.packages();
    }

    private void submitFeaturePluginOperation(APIMessage msg, APIEvent event, String name, FeaturePluginOperation operation) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return FEATURE_PLUGIN_OPERATION_SIGNATURE;
            }

            @Override
            public void run(SyncTaskChain chain) {
                Runnable after = null;
                // all management nodes share the desired plugins, one plugin operation at a time in the cluster;
                // it waits 5 seconds, a delivery to a router holds the lock for a short transaction; a restart does not
                // wait, what holds the lock may be the start of another one
                GLock lock = new GLock(FEATURE_PLUGIN_OPERATION_SIGNATURE, msg instanceof APIApplyFeaturePluginsMsg ? 0 : 5);
                boolean locked = false;
                try {
                    lock.lock();
                    locked = true;
                    after = operation.run();
                } catch (CloudRuntimeException e) {
                    if (locked) {
                        event.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s", e.getMessage()));
                    } else {
                        event.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10004, "another feature plugin operation is in progress, try again later"));
                    }
                } catch (OperationFailureException e) {
                    event.setError(e.getErrorCode());
                } catch (Throwable t) {
                    // an Error too: it must leave neither the lock nor the queue of the operations taken
                    event.setError(coordinator.unexpected(t));
                }

                try {
                    bus.publish(event);
                    if (after != null) {
                        after.run();
                    }
                } finally {
                    if (locked) {
                        lock.unlock();
                    }
                    chain.next();
                }
            }

            @Override
            public String getName() {
                return name;
            }
        });
    }

    private void handle(APIGetFeaturePluginPackagesMsg msg) {
        APIGetFeaturePluginPackagesReply reply = new APIGetFeaturePluginPackagesReply();
        try {
            reply.setInventories(listFeaturePluginPackages());
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
        }
        bus.reply(msg, reply);
    }

    private void handle(APIAddFeaturePluginPackageMsg msg) {
        APIAddFeaturePluginPackageEvent event = new APIAddFeaturePluginPackageEvent(msg.getId());
        submitFeaturePluginOperation(msg, event, String.format("add-feature-plugin-package-%s", msg.getName()), () -> {
            File dir = Files.createTempDirectory("feature-plugin").toFile();
            try {
                File pkg = new File(dir, msg.getName());
                FileUtils.writeByteArrayToFile(pkg, Base64.getDecoder().decode(msg.getContent()));
                coordinator.runCtl(String.format("add %s", pkg.getAbsolutePath()));
            } finally {
                FileUtils.deleteQuietly(dir);
            }

            event.setInventory(listFeaturePluginPackages().stream()
                    .filter(p -> FeaturePluginPackageInventory.SOURCE_UPLOAD.equals(p.getSource())
                            && msg.getName().equals(new File(p.getPath()).getName()))
                    .findFirst().orElse(null));
            if (event.getInventory() != null && event.getInventory().getError() == null) {
                coordinator.packageAdded(event.getInventory());
            }
            return null;
        });
    }

    private void handle(APIInstallFeaturePluginMsg msg) {
        APIInstallFeaturePluginEvent event = new APIInstallFeaturePluginEvent(msg.getId());
        submitFeaturePluginOperation(msg, event, String.format("install-feature-plugin-%s", msg.getPackagePath()), () -> {
            // only packages in the plugin repositories can be installed
            FeaturePluginPackageInventory pkg = listFeaturePluginPackages().stream()
                    .filter(p -> p.getPath().equals(msg.getPackagePath()))
                    .findFirst()
                    .orElseThrow(() -> new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10003,
                            "feature plugin package[%s] is not found in the plugin repositories", msg.getPackagePath())));
            // the audit takes the plugin from it, also when the install fails
            event.setInventory(pkg);
            // installing with zstack-ctl on the command line skips this check, the check when loading covers it
            ErrorCode licenseError = coordinator.licenseError(new PluginDescriptor(pkg.getId(), pkg.getVersion(), pkg.getLicenseAddon()), LicenseCheckPoint.INSTALL);
            if (licenseError != null) {
                throw new OperationFailureException(licenseError);
            }

            coordinator.checkPeersAnswer();
            FeaturePluginVO previous = Q.New(FeaturePluginVO.class).eq(FeaturePluginVO_.id, pkg.getId()).find();
            Map<String, Object> ret = coordinator.runCtlJson(String.format("install %s --json", pkg.getPath()));
            coordinator.refreshDrivers();
            // every management node loads the plugin now, the install holds only when all of them could
            Map<String, String> failures = coordinator.applyOnAllNodes((String) ret.get("package"),
                    FeaturePluginCoordinator.agentChanged(ret), pkg.getId());
            if (!failures.isEmpty()) {
                // what a first install created is known in this operation only, its undo removes it
                @SuppressWarnings("unchecked")
                String undoResult = coordinator.undoInstall(pkg.getId(), previous, (String) ret.get("sha256"),
                        (List<String>) ret.get("created"));
                throw new OperationFailureException(coordinator.installUndone(pkg.getId(), failures, undoResult));
            }

            pkg.setInstalled(true);
            return null;
        });
    }

    private void checkPlatformFeaturePluginUninstallable(String pluginId) {
        List<String> reasons = new ArrayList<>();
        for (FeaturePluginRuntimeExtensionPoint provider : pluginRgty.getExtensionList(FeaturePluginRuntimeExtensionPoint.class)) {
            try {
                List<String> r = provider.featurePluginUninstallRefusals(pluginId);
                if (r != null) {
                    reasons.addAll(r);
                }
            } catch (Throwable t) {
                reasons.add("cannot verify platform resources owned by the plugin");
            }
        }
        if (!reasons.isEmpty()) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10006,
                    "feature plugin[%s] is in use: %s", pluginId, String.join("; ", reasons)));
        }
    }

    /**
     * the checks that need the management node; zstack-ctl then checks the in-use tables of plugin.yaml
     */
    @SuppressWarnings("unchecked")
    private void checkUninstallable(String pluginId) {
        FeaturePluginVO vo = Q.New(FeaturePluginVO.class).eq(FeaturePluginVO_.id, pluginId).find();
        if (vo == null) {
            return;
        }

        Map<String, Object> lifecycle = (Map<String, Object>) JSONObjectUtil.toObject(vo.getDescriptor(), LinkedHashMap.class).get("lifecycle");
        if (lifecycle != null && "forbidden".equals(lifecycle.get("uninstall"))) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10005,
                    "feature plugin[%s] declares that it cannot be uninstalled once loaded", pluginId));
        }

        List<String> reasons = new ArrayList<>();
        for (FeaturePluginRoleExtensionPoint provider : pluginRgty.getExtensionList(FeaturePluginRoleExtensionPoint.class)) {
            try {
                provider.checkFeaturePluginRolesUnused(pluginId);
            } catch (RuntimeException e) {
                logger.warn("failed to verify roles of feature plugin " + pluginId, e);
                reasons.add("cannot remove plugin roles: check role assignments and ownership");
            }
        }
        for (PluginUsageChecker checker : pluginRgty.getExtensionList(PluginUsageChecker.class)) {
            if (!pluginId.equals(FeaturePlugins.pluginIdOf(checker.getClass()))) {
                continue;
            }
            try {
                List<String> r = checker.inUseReasons();
                if (r != null) {
                    reasons.addAll(r);
                }
            } catch (Throwable t) {
                reasons.add(String.format("cannot tell whether the plugin is in use: %s", t.getMessage()));
            }
        }
        if (!reasons.isEmpty()) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10006,
                    "feature plugin[%s] is in use: %s", pluginId, String.join("; ", reasons)));
        }
    }

    /**
     * An uninstall whose data removal did not happen or stopped (a node could not unload the plugin, the removal
     * failed) is finished without the plugin's own in-use checks; zstack-ctl still refuses what it refuses.
     */
    private boolean removalInterrupted(String pluginId) {
        try {
            return Boolean.TRUE.equals(coordinator.runCtlJson(String.format("uninstall %s --check --json", pluginId))
                    .get("interrupted"));
        } catch (OperationFailureException e) {
            // the checks run as before; the uninstall reports what zstack-ctl cannot do
            return false;
        }
    }

    private void handle(APIUninstallFeaturePluginMsg msg) {
        APIUninstallFeaturePluginEvent event = new APIUninstallFeaturePluginEvent(msg.getId());
        submitFeaturePluginOperation(msg, event, String.format("uninstall-feature-plugin-%s", msg.getPluginId()), () -> {
            boolean interrupted = removalInterrupted(msg.getPluginId());
            checkPlatformFeaturePluginUninstallable(msg.getPluginId());
            if (!interrupted) {
                checkUninstallable(msg.getPluginId());
            }
            // zstack-ctl backs up the plugin's data on this node, the nodes unload the plugin, then its data goes
            event.setBackupPath(coordinator.uninstall(msg.getPluginId()));
            if (event.getBackupPath() != null) {
                logger.info(String.format("feature plugin %s uninstalled, its data was backed up to %s on management node %s",
                        msg.getPluginId(), event.getBackupPath(), Platform.getManagementServerIp()));
            }
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private void handle(APICheckFeaturePluginUninstallMsg msg) {
        APICheckFeaturePluginUninstallReply reply = new APICheckFeaturePluginUninstallReply();
        try {
            // what the uninstall would refuse here, then what zstack-ctl refuses and what the plugin's checks find
            List<String> refusals = new ArrayList<>();
            Map<String, Object> ret;
            try {
                ret = coordinator.runCtlJson(String.format("uninstall %s --check --json", msg.getPluginId()));
            } catch (OperationFailureException e) {
                // the refusals found here are still answered; without any, the caller gets zstack-ctl's error
                try {
                    checkPlatformFeaturePluginUninstallable(msg.getPluginId());
                    checkUninstallable(msg.getPluginId());
                } catch (OperationFailureException refusal) {
                    reply.setRefusals(Collections.singletonList(refusal.getErrorCode().getDetails()));
                    reply.setChecks(new ArrayList<>());
                    bus.reply(msg, reply);
                    return;
                }
                throw e;
            }
            try {
                checkPlatformFeaturePluginUninstallable(msg.getPluginId());
                if (!Boolean.TRUE.equals(ret.get("interrupted"))) {
                    checkUninstallable(msg.getPluginId());
                }
            } catch (OperationFailureException e) {
                refusals.add(e.getErrorCode().getDetails());
            }
            refusals.addAll((List<String>) ret.get("refusals"));
            reply.setRefusals(refusals);
            reply.setChecks(uninstallChecks(ret.get("checks")));
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
        }
        bus.reply(msg, reply);
    }

    // the checks of zstack-ctl uninstall --check --json as the API answers them
    @SuppressWarnings("unchecked")
    static List<FeaturePluginUninstallCheck> uninstallChecks(Object checks) {
        return JSONObjectUtil.toCollection(JSONObjectUtil.toJsonString(checks), ArrayList.class,
                FeaturePluginUninstallCheck.class);
    }

    private void handle(APIApplyFeaturePluginsMsg msg) {
        APIApplyFeaturePluginsEvent event = new APIApplyFeaturePluginsEvent(msg.getId());
        submitFeaturePluginOperation(msg, event, "apply-feature-plugins", () -> {
            // the restart goes on in a unit after the API returned, possibly started from another node
            Map<String, String> silent = new LinkedHashMap<>();
            if (coordinator.restartRunning(silent)) {
                throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10004,
                        "another feature plugin operation is in progress, try again later"));
            }
            // one may run on a node that does not tell, and the nodes are restarted one after the other
            if (!silent.isEmpty()) {
                throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10008,
                        "cannot restart the management nodes to apply feature plugins: %s", silent));
            }
            // a node restarted on its own may run what the others wait for
            if (coordinator.installedOnAllNodes().stream().noneMatch(p -> FeaturePluginInventory.STATUS_PENDING_RESTART.equals(p.getStatus()))) {
                throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10007,
                        "no feature plugin waits for a restart of the management nodes"));
            }
            coordinator.restartStarted = true;
            // zstack-ctl stops this node as well, it runs in a unit of its own; one restart at a time
            ShellResult ret = ShellUtils.runAndReturn(String.format("systemd-run --unit=%s --collect zstack-ctl plugin apply",
                    APPLY_UNIT), true);
            if (ret.getRetCode() != 0) {
                throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10008,
                        "cannot restart the management nodes to apply feature plugins: %s", ret.getStderr()));
            }
            event.setEstimatedSeconds((int) (APPLY_SECONDS_PER_NODE * Q.New(ManagementNodeVO.class).count()));
            return null;
        });
    }

    private void handle(APIRefreshPluginDriversMsg msg) {
        APIRefreshPluginDriversEvent event = new APIRefreshPluginDriversEvent(msg.getId());
        new While<>(Q.New(ManagementNodeVO.class).select(ManagementNodeVO_.uuid).listValues()).step((mnUuid, com) -> {
            RefreshPluginDriversMsg rmsg = new RefreshPluginDriversMsg();
            bus.makeServiceIdByManagementNodeId(rmsg, SERVICE_ID, (String) mnUuid);
            bus.send(rmsg, new CloudBusCallBack(com) {
                @Override
                public void run(MessageReply reply) {
                    if (!reply.isSuccess()) {
                        com.addError(reply.getError());
                        com.allDone();
                        return;
                    }

                    com.done();
                }
            });
        }, 2).run(new WhileDoneCompletion(msg) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    event.setError(errorCodeList.getCauses().get(0));
                }

                bus.publish(event);
            }
        });
    }

    @Override
    public String getId() {
        return bus.makeLocalServiceId(SERVICE_ID);
    }
}
