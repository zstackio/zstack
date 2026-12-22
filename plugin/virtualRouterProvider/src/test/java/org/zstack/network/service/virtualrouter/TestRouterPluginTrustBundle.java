package org.zstack.network.service.virtualrouter;

import org.apache.commons.codec.digest.DigestUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.utils.ssh.Ssh;
import org.zstack.utils.ssh.SshResult;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class TestRouterPluginTrustBundle {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final KeyPair WAR_KEY = keys("RSA", 2048);
    private static final KeyPair LOCAL_KEY = keys("EC", 256);
    private static final String WAR = pem("PUBLIC KEY", WAR_KEY.getPublic().getEncoded());
    private static final String LOCAL = pem("PUBLIC KEY", LOCAL_KEY.getPublic().getEncoded());

    private static KeyPair keys(String algorithm, int size) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance(algorithm);
            g.initialize(size);
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(der) + "\n-----END " + type + "-----\n";
    }

    private Path dir(String name, String... files) throws Exception {
        Path d = folder.newFolder(name).toPath();
        Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwx------"));
        for (int i = 0; i < files.length; i += 2) {
            Path f = d.resolve(files[i]);
            Files.write(f, files[i + 1].getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        }
        return d;
    }

    // a reader of the ustar entries the router's Go tar reader takes
    private static Map<String, String> entries(byte[] tar) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int off = 0; off + 512 <= tar.length; ) {
            String name = new String(tar, off, 100, StandardCharsets.US_ASCII).trim().replace("\0", "");
            if (name.isEmpty()) {
                break;
            }
            int size = Integer.parseInt(new String(tar, off + 124, 11, StandardCharsets.US_ASCII).trim(), 8);
            assertEquals('0', (char) tar[off + 156]);
            result.put(name, new String(tar, off + 512, size, StandardCharsets.UTF_8));
            off += 512 + (size + 511) / 512 * 512;
        }
        return result;
    }

    @Test
    public void theBundleCarriesThePlatformAndLocalKeysAndTheRevocations() throws Exception {
        Path war = dir("war", "zstack.pem", "comment\n" + WAR, "README", "x");
        Path local = dir("local", "mine.pem", LOCAL, "revoked.sha256", "abc\n", "notes.txt", "x");
        byte[] tar = RouterPluginTrustBundle.build(war, local);
        Map<String, String> e = entries(tar);
        assertEquals(Arrays.asList("local-mine.pem", "revoked.sha256", "war-zstack.pem"), Arrays.asList(e.keySet().toArray()));
        assertEquals("only the key itself goes", WAR, e.get("war-zstack.pem"));
        assertEquals(LOCAL, e.get("local-mine.pem"));
        assertEquals("abc\n", e.get("revoked.sha256"));
        assertArrayEquals("the same keys give the same bytes", tar, RouterPluginTrustBundle.build(war, local));
        Files.write(local.resolve("revoked.sha256"), "def\n".getBytes(StandardCharsets.UTF_8));
        assertFalse(Arrays.equals(tar, RouterPluginTrustBundle.build(war, local)));
        assertEquals(1, entries(RouterPluginTrustBundle.build(war, new File(folder.getRoot(), "missing").toPath())).size());
    }

    /** Stands for a router behind Ssh: the files it was sent, and where each came from on the management node. */
    private static final class Router {
        final Map<String, byte[]> files = new LinkedHashMap<>();
        final List<Path> sources = new ArrayList<>();

        Ssh ssh() {
            return new Ssh() {
                private String asked;
                private String local;
                private String remote;

                @Override
                public Ssh command(String... cmds) {
                    asked = cmds[0];
                    return this;
                }

                @Override
                public SshResult run() {
                    SshResult ret = new SshResult();
                    byte[] file = files.get(asked.split(" ")[1]);
                    ret.setReturnCode(file == null ? 1 : 0);
                    ret.setStdout(file == null ? "" : DigestUtils.md5Hex(file) + "  " + asked.split(" ")[1] + "\n");
                    return ret;
                }

                @Override
                public Ssh scpUpload(String local, String remote) {
                    this.local = local;
                    this.remote = remote;
                    return this;
                }

                @Override
                public void runErrorByExceptionAndClose() {
                    try {
                        files.put(remote, Files.readAllBytes(Paths.get(local)));
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                    sources.add(Paths.get(local));
                }

                @Override
                public void close() {
                }
            };
        }
    }

    // zstack-ctl makes <dataDir>/feature-plugins as root; the management node runs as user zstack and may only read there
    @Test
    public void theBundleReachesARouterFromANodeThatMayNotWriteThePluginFolder() throws Exception {
        Path plugins = folder.newFolder("data", "feature-plugins").toPath();
        Files.setPosixFilePermissions(plugins, PosixFilePermissions.fromString("r-xr-xr-x"));
        byte[] bundle = RouterPluginTrustBundle.build(dir("war", "zstack.pem", WAR), null);
        Router router = new Router();
        String dataDir = CoreGlobalProperty.DATA_DIR;
        CoreGlobalProperty.DATA_DIR = plugins.getParent().toString();
        RouterPluginDirectory directory = new RouterPluginDirectory() {
            @Override
            Ssh ssh() {
                return router.ssh();
            }
        };
        try {
            directory.uploadTrust(bundle, "192.0.2.1", 22, "zstack", "key");
            assertEquals(Collections.singleton("/home/zstack/zvr-plugin-trust.tar"), router.files.keySet());
            assertArrayEquals(bundle, router.files.get("/home/zstack/zvr-plugin-trust.tar"));
            assertFalse("the uploaded copy stayed on the management node", Files.exists(router.sources.get(0)));
            directory.uploadTrust(bundle, "192.0.2.1", 22, "zstack", "key");
            assertEquals("a router that has the bundle is not sent it again", 1, router.sources.size());
            byte[] changed = RouterPluginTrustBundle.build(dir("war2", "zstack.pem", LOCAL), null);
            directory.uploadTrust(changed, "192.0.2.1", 22, "zstack", "key");
            assertArrayEquals(changed, router.files.get("/home/zstack/zvr-plugin-trust.tar"));
        } finally {
            CoreGlobalProperty.DATA_DIR = dataDir;
            Files.setPosixFilePermissions(plugins, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    public void aRealTarReadsTheBundle() throws Exception {
        if (!new File("/bin/tar").exists() && !new File("/usr/bin/tar").exists()) {
            return;
        }
        Path out = folder.newFile("bundle.tar").toPath();
        Files.write(out, RouterPluginTrustBundle.build(dir("war", "zstack.pem", WAR), dir("local", "revoked.sha256", "")));
        Process p = new ProcessBuilder("tar", "-tvf", out.toString()).redirectErrorStream(true).start();
        String listing = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8);
        assertEquals(listing, 0, p.waitFor());
        assertEquals(true, listing.contains("war-zstack.pem") && listing.contains("revoked.sha256"));
    }

    private static byte[] readAll(java.io.InputStream in) throws java.io.IOException {
        ByteArrayOutputStreamHolder h = new ByteArrayOutputStreamHolder();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) {
            h.out.write(buf, 0, n);
        }
        return h.out.toByteArray();
    }

    private static final class ByteArrayOutputStreamHolder {
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    }

    @Test
    public void aPrivateKeyOrAnythingButAPublicKeyStaysOnTheManagementNode() throws Exception {
        String privateKey = pem("PRIVATE KEY", LOCAL_KEY.getPrivate().getEncoded());
        Path war = dir("war", "zstack.pem", WAR);
        Path local = dir("local", "private.pem", privateKey, "both.pem", LOCAL + privateKey, "garbage.pem",
                "-----BEGIN PUBLIC KEY-----\nnot a key\n-----END PUBLIC KEY-----\n", "mine.pem", LOCAL);
        Map<String, String> e = entries(RouterPluginTrustBundle.build(war, local));
        assertEquals(Arrays.asList("local-mine.pem", "war-zstack.pem"), Arrays.asList(e.keySet().toArray()));
        for (String content : e.values()) {
            assertFalse(content.contains("PRIVATE"));
        }
    }

    @Test
    public void theTrustedKeysAreTheBundledOnesTheRevocationsDoNotName() throws Exception {
        Path war = dir("war", "zstack.pem", WAR);
        Path local = dir("local", "mine.pem", LOCAL, "revoked.sha256",
                DigestUtils.sha256Hex(WAR_KEY.getPublic().getEncoded()).toUpperCase() + "\n");
        List<PublicKey> keys = RouterPluginTrustBundle.trustedKeys(war, local);
        assertEquals(1, keys.size());
        assertArrayEquals(LOCAL_KEY.getPublic().getEncoded(), keys.get(0).getEncoded());
    }

    @Test
    public void aKeyNameTooLongForTarIsRefusedNotCut() throws Exception {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            name.append('k');
        }
        try {
            RouterPluginTrustBundle.build(dir("war", name + ".pem", WAR), null);
            fail("a long key file name was cut");
        } catch (IllegalStateException expected) {
        }
    }

    @Test
    public void unsafeKeyFilesAreRefused() throws Exception {
        Path war = dir("war", "zstack.pem", WAR);
        Path local = dir("local", "mine.pem", LOCAL);
        Files.setPosixFilePermissions(local.resolve("mine.pem"), PosixFilePermissions.fromString("rw-rw-r--"));
        try {
            RouterPluginTrustBundle.build(war, local);
            fail("a group-writable key was bundled");
        } catch (IllegalStateException expected) {
        }
        Files.setPosixFilePermissions(local.resolve("mine.pem"), PosixFilePermissions.fromString("rw-r--r--"));
        Files.setPosixFilePermissions(local, PosixFilePermissions.fromString("rwxrwxrwx"));
        try {
            RouterPluginTrustBundle.build(war, local);
            fail("a world-writable key folder was used");
        } catch (IllegalStateException expected) {
        }
    }
}
