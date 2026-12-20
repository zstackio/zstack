package org.zstack.core.plugin;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.IOUtils;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.utils.YamlUtils;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Only the platform may transfer an embedded module to a hot-loaded package. */
final class AdoptableModules {
    private static final String MANIFEST = "META-INF/MANIFEST.sha256";
    private static final String SIGNATURE = "META-INF/zpkg.sig";

    final RBAC.AdoptedRole role;
    final List<String> sharedResources;

    private AdoptableModules(RBAC.AdoptedRole role, List<String> sharedResources) {
        this.role = role;
        this.sharedResources = Collections.unmodifiableList(sharedResources);
    }

    @SuppressWarnings("unchecked")
    static AdoptableModules verify(String id, File dir, Map<String, Object> desc, int minor, List<String> jars) throws Exception {
        if (!desc.containsKey("adopts")) {
            return new AdoptableModules(null, Collections.emptyList());
        }
        if (minor < 5 || !"H".equals(desc.getOrDefault("activation", "H")) || desc.containsKey("module")
                || jars.isEmpty() || !id.equals(desc.get("id")) || !(desc.get("adopts") instanceof String)) {
            throw new CloudRuntimeException("adopts requires a hot management node plugin with contract >=1.5");
        }
        String name = (String) desc.get("adopts");
        Map<?, ?> modules = (Map<?, ?>) YamlUtils.load(resource("/adoptableModules.yaml"));
        Map<?, ?> module = (Map<?, ?>) modules.get(name);
        if (module == null || !id.equals(module.get("id"))) {
            throw new CloudRuntimeException("plugin is not authorized to adopt module " + name);
        }

        // Verify the original zpkg signature before defining classes or building the plugin's Spring context.
        // Local publishers and allowUnsigned never confer ownership of a platform module.
        String pem = resource("/featurePluginKeys/" + module.get("publisherKey"));
        byte[] der = Base64.getMimeDecoder().decode(pem.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", ""));
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der)));
        Path root = dir.toPath();
        byte[] manifest = Files.readAllBytes(root.resolve(MANIFEST));
        verifier.update(manifest);
        if (!verifier.verify(Files.readAllBytes(root.resolve(SIGNATURE)))) {
            throw new CloudRuntimeException("module adoption requires the platform signature");
        }

        // Only the management node portion is staged here. Check it in both directions.
        Map<String, String> expected = new HashMap<>();
        for (String line : new String(manifest, StandardCharsets.UTF_8).split("\n")) {
            String[] entry = line.split("  ", 2);
            if (entry.length != 2 || !entry[0].matches("[0-9a-f]{64}")) {
                throw new CloudRuntimeException("malformed signed module manifest");
            }
            String path = entry[1];
            if (path.equals("plugin.yaml") || path.startsWith("lib/") || path.startsWith("classes/")) {
                if (expected.put(path, entry[0]) != null) {
                    throw new CloudRuntimeException("duplicate signed module entry");
                }
            }
        }
        if (!expected.containsKey("plugin.yaml") || !expected.keySet().containsAll(jars)
                || jars.stream().anyMatch(j -> !j.startsWith("lib/") || !j.endsWith(".jar"))) {
            throw new CloudRuntimeException("module descriptor or jar absent from signed manifest");
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                if (Files.isSymbolicLink(path)) {
                    throw new CloudRuntimeException("symbolic link in staged module");
                }
                String relative = root.relativize(path).toString().replace(File.separatorChar, '/');
                if (Files.isDirectory(path) || relative.equals(MANIFEST) || relative.equals(SIGNATURE)) {
                    continue;
                }
                try (InputStream in = Files.newInputStream(path)) {
                    if (!DigestUtils.sha256Hex(in).equals(expected.remove(relative))) {
                        throw new CloudRuntimeException("unsigned or modified staged module file: " + relative);
                    }
                }
            }
        }
        if (!expected.isEmpty()) {
            throw new CloudRuntimeException("staged module is missing signed files");
        }
        Map<?, ?> role = (Map<?, ?>) module.get("role");
        RBAC.AdoptedRole adopted = role == null ? null : new RBAC.AdoptedRole((String) role.get("name"), (String) role.get("uuid"),
                (String) role.get("permission"), (List<String>) role.get("apis"), (List<String>) role.get("legacyActions"),
                role.containsKey("targetResources") ? (List<String>) role.get("targetResources") : Collections.emptyList());
        List<String> shared = (List<String>) module.get("sharedResources");
        return new AdoptableModules(adopted, shared == null ? Collections.emptyList() : shared);
    }

    private static String resource(String path) throws Exception {
        try (InputStream in = AdoptableModules.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new CloudRuntimeException("missing platform module resource " + path);
            }
            return IOUtils.toString(in, StandardCharsets.UTF_8);
        }
    }
}
