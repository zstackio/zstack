import java.io.File;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.lang.reflect.*;

public class MetricCatalogGenerator {
    public static void main(String[] args) throws Exception {
        File lib = new File(args[0]);
        File[] jars = lib.listFiles((dir, name) -> name.endsWith(".jar"));
        if (jars == null || jars.length == 0) {
            throw new IllegalArgumentException("platform library has no jars");
        }
        Arrays.sort(jars, Comparator.comparing(File::getName));
        Set<String> namespaceClasses = new TreeSet<>();
        for (File file : jars) {
            try (JarFile jar = new JarFile(file)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith("org/zstack/zwatch/namespace/") && name.endsWith("Namespace.class")
                            && !name.contains("$")) {
                        namespaceClasses.add(name.substring(0, name.length() - 6).replace('/', '.'));
                    }
                }
            }
        }

        Class<?> properties = Class.forName("org.zstack.zwatch.ZWatchGlobalProperty");
        properties.getField("DISABLE_METRICS_LIST").set(null, "");
        Class<?> base = Class.forName("org.zstack.zwatch.namespace.AbstractNamespace");
        Class<?> driver = Class.forName("org.zstack.zwatch.driver.DatabaseDriver");
        Map<String, Set<String>> catalog = new TreeMap<>();
        for (String name : namespaceClasses) {
            Class<?> type = Class.forName(name);
            if (!base.isAssignableFrom(type) || Modifier.isAbstract(type.getModifiers())) {
                continue;
            }

            Object namespace;
            try {
                namespace = type.getDeclaredConstructor().newInstance();
            } catch (NoSuchMethodException e) {
                namespace = type.getConstructor(driver).newInstance(new Object[]{null});
            }
            String namespaceName = String.valueOf(type.getMethod("getName").invoke(namespace));
            Collection<?> metrics = (Collection<?>) type.getMethod("getMetrics").invoke(namespace);
            if (metrics == null) {
                continue;
            }
            for (Object metric : metrics) {
                String metricName = String.valueOf(metric.getClass().getMethod("getName").invoke(metric));
                Collection<?> labels = (Collection<?>) metric.getClass().getMethod("getLabelNames").invoke(metric);
                Set<String> labelNames = new TreeSet<>();
                if (labels != null) {
                    for (Object label : labels) {
                        labelNames.add(String.valueOf(label));
                    }
                }
                String key = namespaceName + "\t" + metricName;
                Set<String> earlier = catalog.putIfAbsent(key, labelNames);
                if (earlier != null && !earlier.equals(labelNames)) {
                    throw new IllegalStateException("conflicting labels for " + namespaceName + "/" + metricName);
                }
            }
        }

        for (Map.Entry<String, Set<String>> entry : catalog.entrySet()) {
            System.out.println(entry.getKey() + "\t" + String.join(",", entry.getValue()));
        }
    }
}
