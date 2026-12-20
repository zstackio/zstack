package org.zstack.network.service.virtualrouter;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class TestRouterPluginTrustBundle {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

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
        Path war = dir("war", "zstack.pem", "WAR", "README", "x");
        Path local = dir("local", "mine.pem", "LOCAL", "revoked.sha256", "abc\n", "notes.txt", "x");
        byte[] tar = RouterPluginTrustBundle.build(war, local);
        Map<String, String> e = entries(tar);
        assertEquals(Arrays.asList("local-mine.pem", "revoked.sha256", "war-zstack.pem"), Arrays.asList(e.keySet().toArray()));
        assertEquals("WAR", e.get("war-zstack.pem"));
        assertEquals("abc\n", e.get("revoked.sha256"));
        assertArrayEquals("the same keys give the same bytes", tar, RouterPluginTrustBundle.build(war, local));
        Files.write(local.resolve("revoked.sha256"), "def\n".getBytes(StandardCharsets.UTF_8));
        assertFalse(Arrays.equals(tar, RouterPluginTrustBundle.build(war, local)));
        assertEquals(1, entries(RouterPluginTrustBundle.build(war, new File(folder.getRoot(), "missing").toPath())).size());
    }

    @Test
    public void aRealTarReadsTheBundle() throws Exception {
        if (!new File("/bin/tar").exists() && !new File("/usr/bin/tar").exists()) {
            return;
        }
        Path out = folder.newFile("bundle.tar").toPath();
        Files.write(out, RouterPluginTrustBundle.build(dir("war", "zstack.pem", "WAR"), dir("local", "revoked.sha256", "")));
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
    public void unsafeKeyFilesAreRefused() throws Exception {
        Path war = dir("war", "zstack.pem", "WAR");
        Path local = dir("local", "mine.pem", "LOCAL");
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
