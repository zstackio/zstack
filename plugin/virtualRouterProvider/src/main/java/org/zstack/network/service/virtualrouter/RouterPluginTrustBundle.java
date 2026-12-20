package org.zstack.network.service.virtualrouter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Map;
import java.util.TreeMap;

/**
 * The feature plugin publisher keys a router checks package signatures against: the same files zstack-ctl trusts
 * (the platform's featurePluginKeys/*.pem, the local &lt;dataDir&gt;/feature-plugins/keys/*.pem and its revoked.sha256),
 * as one deterministic tar. It reaches the router with zvr itself, over the bootstrap path, never over the command
 * channel it protects.
 */
public final class RouterPluginTrustBundle {
    private static final int MAX_FILE = 1 << 20;

    private RouterPluginTrustBundle() {
    }

    private static boolean unsafe(PosixFileAttributes a) {
        return a.permissions().contains(PosixFilePermission.GROUP_WRITE) || a.permissions().contains(PosixFilePermission.OTHERS_WRITE);
    }

    private static void collect(Path dir, String prefix, boolean revocations, Map<String, byte[]> into) throws IOException {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        PosixFileAttributes da = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!da.isDirectory() || unsafe(da)) {
            throw new IllegalStateException("unsafe feature plugin key directory " + dir);
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path f : files) {
                String name = f.getFileName().toString();
                boolean revoked = revocations && name.equals("revoked.sha256");
                if (!name.endsWith(".pem") && !revoked) {
                    continue;
                }
                PosixFileAttributes fa = Files.readAttributes(f, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!fa.isRegularFile() || unsafe(fa) || fa.size() > MAX_FILE) {
                    throw new IllegalStateException("unsafe feature plugin trust file " + f);
                }
                into.put(revoked ? name : prefix + name, Files.readAllBytes(f));
            }
        }
    }

    /** The bundle of the platform keys and the local keys and revocations; the same files give the same bytes. */
    public static byte[] build(Path platformKeys, Path localKeys) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        collect(platformKeys, "war-", false, files);
        collect(localKeys, "local-", true, files);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            out.write(header(e.getKey(), e.getValue().length));
            out.write(e.getValue());
            out.write(new byte[(512 - e.getValue().length % 512) % 512]);
        }
        out.write(new byte[1024]);
        return out.toByteArray();
    }

    private static void put(byte[] h, int off, int len, String value) {
        byte[] b = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, h, off, Math.min(b.length, len));
    }

    private static byte[] header(String name, long size) {
        byte[] h = new byte[512];
        put(h, 0, 100, name);
        put(h, 100, 8, "0000600");
        put(h, 108, 8, "0000000");
        put(h, 116, 8, "0000000");
        put(h, 124, 12, String.format("%011o", size));
        put(h, 136, 12, String.format("%011o", 0));
        h[156] = '0';
        put(h, 257, 6, "ustar");
        put(h, 263, 2, "00");
        for (int i = 148; i < 156; i++) {
            h[i] = ' ';
        }
        long sum = 0;
        for (byte b : h) {
            sum += b & 0xff;
        }
        put(h, 148, 8, String.format("%06o", sum));
        h[154] = 0;
        h[155] = ' ';
        return h;
    }
}
