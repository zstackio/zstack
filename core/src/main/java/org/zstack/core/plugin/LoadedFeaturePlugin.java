package org.zstack.core.plugin;

import org.springframework.context.ApplicationContext;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.exception.CloudRuntimeException;

import java.io.File;
import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * The management node part of a feature plugin loaded at runtime: its class loader, its classes, the files under its
 * classes/ folder keyed by relative path (e.g. serviceConfig/net-probe.xml) and its entities.
 */
public class LoadedFeaturePlugin {
    private final String id;
    private final int contractMinor;
    private final String adoptedModule;
    private final String licenseAddon;
    private final ClassLoader classLoader;
    private final List<Class<?>> classes;
    private final Map<String, File> files;
    private final List<Class<?>> entities;
    private final ApplicationContext context;
    // Scoped to a single load, even during a switch between packages with the same id.
    private boolean acceptingCalls = true;
    private int calls;
    private String packageSha256;

    // Only the coordinator binds the installed record, after activation succeeds. A failed switch
    // restores the digest of the previous load, never that of the pending installation.
    synchronized void bindPackageSha256(String sha256) {
        if (sha256 != null && sha256.matches("[0-9a-f]{64}")) {
            if (packageSha256 != null && !packageSha256.equals(sha256)) {
                throw new IllegalStateException("a loaded plugin cannot change package identity");
            }
            packageSha256 = sha256;
        }
    }

    /** Full package identity for cross-node work. Unbound and retiring loads cannot participate. */
    public synchronized String activePackageSha256() {
        return acceptingCalls ? packageSha256 : null;
    }

    synchronized void acceptCalls(boolean accept) {
        acceptingCalls = accept;
    }

    synchronized boolean enterCall() {
        if (!acceptingCalls) {
            return false;
        }
        calls++;
        return true;
    }

    synchronized void leaveCall() {
        if (--calls == 0) {
            notifyAll();
        }
    }

    /**
     * Keep a runtime service owned by this load until both the invocation and its last-argument
     * completion have returned. A caller retaining the service cannot invoke a retired load.
     */
    public <T> T guardService(Class<T> type, T service, Class<?>... additionalTypes) {
        Class<?>[] types = new Class<?>[additionalTypes.length + 1];
        types[0] = type;
        System.arraycopy(additionalTypes, 0, types, 1, additionalTypes.length);
        return type.cast(Proxy.newProxyInstance(classLoader, types, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "equals": return proxy == args[0];
                    case "hashCode": return System.identityHashCode(proxy);
                    default: return type.getName() + "[" + id + "]";
                }
            }
            if (!enterCall()) {
                throw new CloudRuntimeException("feature plugin " + id + " is no longer active, please retry");
            }
            PendingCall call = null;
            boolean returned = false;
            try {
                int last = method.getParameterCount() - 1;
                if (last >= 0 && args[last] != null) {
                    Class<?> parameter = method.getParameterTypes()[last];
                    if (parameter == Completion.class || parameter == ReturnValueCompletion.class) {
                        call = new PendingCall();
                        args[last] = call.wrap(args[last]);
                    }
                }
                Object result = method.invoke(service, args);
                returned = true;
                return result;
            } catch (InvocationTargetException ex) {
                throw ex.getTargetException();
            } finally {
                if (call == null) {
                    leaveCall();
                } else {
                    if (!returned) {
                        call.answer(() -> { });
                    }
                    call.finish();
                }
            }
        }));
    }

    private final class PendingCall {
        private final AtomicBoolean answered = new AtomicBoolean();
        private final AtomicInteger remaining = new AtomicInteger(2);

        void finish() {
            if (remaining.decrementAndGet() == 0) {
                leaveCall();
            }
        }

        void answer(Runnable deliver) {
            if (!answered.compareAndSet(false, true)) {
                return;
            }
            try {
                deliver.run();
            } finally {
                finish();
            }
        }

        @SuppressWarnings("unchecked")
        Object wrap(Object original) {
            if (original instanceof Completion) {
                Completion done = (Completion) original;
                return new Completion(done) {
                    @Override public void success() { answer(done::success); }
                    @Override public void fail(ErrorCode error) { answer(() -> done.fail(error)); }
                };
            }
            ReturnValueCompletion<Object> done = (ReturnValueCompletion<Object>) original;
            return new ReturnValueCompletion<Object>(done) {
                @Override public void success(Object result) { answer(() -> done.success(result)); }
                @Override public void fail(ErrorCode error) { answer(() -> done.fail(error)); }
            };
        }
    }

    synchronized boolean stopIfIdle() {
        if (calls != 0) {
            return false;
        }
        acceptingCalls = false;
        return true;
    }

    synchronized boolean awaitCalls(long millis) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (calls > 0) {
            long remaining = end - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    public LoadedFeaturePlugin(String id, ClassLoader classLoader, List<Class<?>> classes, Map<String, File> files,
                               List<Class<?>> entities, ApplicationContext context) {
        this(id, classLoader, classes, files, entities, context, null);
    }

    LoadedFeaturePlugin(String id, ClassLoader classLoader, List<Class<?>> classes, Map<String, File> files,
                        List<Class<?>> entities, ApplicationContext context, String adoptedModule) {
        this(id, classLoader, classes, files, entities, context, adoptedModule, -1);
    }

    LoadedFeaturePlugin(String id, ClassLoader classLoader, List<Class<?>> classes, Map<String, File> files,
                        List<Class<?>> entities, ApplicationContext context, String adoptedModule, int contractMinor) {
        this(id, classLoader, classes, files, entities, context, adoptedModule, null, contractMinor);
    }

    LoadedFeaturePlugin(String id, ClassLoader classLoader, List<Class<?>> classes, Map<String, File> files,
                        List<Class<?>> entities, ApplicationContext context, String adoptedModule,
                        String licenseAddon, int contractMinor) {
        this.contractMinor = contractMinor;
        this.adoptedModule = adoptedModule;
        this.licenseAddon = licenseAddon;
        this.context = context;
        this.id = id;
        this.classLoader = classLoader;
        this.classes = Collections.unmodifiableList(classes);
        this.files = Collections.unmodifiableMap(files);
        this.entities = Collections.unmodifiableList(entities);
    }

    /**
     * The plugin's Spring context, whose parent is the platform's: it finds the beans of both.
     */
    public ApplicationContext getApplicationContext() {
        return context;
    }

    /** The module verified by the platform before loading, null for ordinary plugins. */
    public String getAdoptedModule() {
        return adoptedModule;
    }

    /** The add-on declared by the verified package, or null when it has no license declaration. */
    public String getLicenseAddon() {
        return licenseAddon;
    }

    /** The minor of the contract 1.x the package requires, negative for a legacy SDK package. */
    public int getContractMinor() {
        return contractMinor;
    }

    /** A contract package must opt in before a registry publishes a new capability. Legacy SDK packages
     * are checked against their platform builds instead. */
    public void requireContractMinor(int minor, Class<?> capability) {
        requireContractMinor(minor, capability.getName());
    }

    public void requireContractMinor(int minor, String capability) {
        requireContractMinor(contractMinor, minor, capability);
    }

    static void requireContractMinor(int contractMinor, int minor, String capability) {
        if (contractMinor >= 0 && contractMinor < minor) {
            throw new IllegalArgumentException(capability + " requires contract >=1." + minor);
        }
    }

    public String getId() {
        return id;
    }

    public ClassLoader getClassLoader() {
        return classLoader;
    }

    public List<Class<?>> getClasses() {
        return classes;
    }

    public List<Class<?>> getEntities() {
        return entities;
    }

    /**
     * @param folder a folder under classes/ ending with a slash, e.g. "globalConfig/"
     */
    public List<File> filesUnder(String folder) {
        return files.entrySet().stream().filter(e -> e.getKey().startsWith(folder))
                .sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue).collect(Collectors.toList());
    }

    public List<Class<?>> classesAnnotatedWith(Class<? extends Annotation> annotation) {
        return classes.stream().filter(c -> c.isAnnotationPresent(annotation)).collect(Collectors.toList());
    }

    public List<Class<?>> subTypesOf(Class<?> type) {
        return classes.stream().filter(c -> type.isAssignableFrom(c) && c != type).collect(Collectors.toList());
    }
}
