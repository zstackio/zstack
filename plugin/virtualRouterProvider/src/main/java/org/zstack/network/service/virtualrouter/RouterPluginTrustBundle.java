package org.zstack.network.service.virtualrouter;

import org.apache.commons.codec.digest.DigestUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The feature plugin publisher keys a router checks package signatures against: the same files zstack-ctl trusts
 * (the platform's featurePluginKeys/*.pem, the local &lt;dataDir&gt;/feature-plugins/keys/*.pem and its revoked.sha256),
 * as one deterministic tar. Each key file goes as the public key it holds, re-encoded; a file that holds anything
 * else, a private key in particular, is left out. The bundle reaches the router over the bootstrap SSH path, never
 * over the command channel it protects.
 */
public final class RouterPluginTrustBundle {
    private static final int MAX_FILE = 1 << 20;
    private static final String BEGIN = "-----BEGIN PUBLIC KEY-----";
    private static final String END = "-----END PUBLIC KEY-----";
    static final String REVOKED = "revoked.sha256";

    private RouterPluginTrustBundle() {
    }

    private static boolean unsafe(PosixFileAttributes a) {
        return a.permissions().contains(PosixFilePermission.GROUP_WRITE) || a.permissions().contains(PosixFilePermission.OTHERS_WRITE);
    }

    /** The public key a PEM file holds, as DER SubjectPublicKeyInfo, or null for anything else. */
    static PublicKey publicKey(byte[] pem) {
        String text = new String(pem, StandardCharsets.US_ASCII);
        int begin = text.indexOf(BEGIN);
        int end = text.indexOf(END);
        if (text.contains("PRIVATE KEY") || begin < 0 || end < begin || text.indexOf(BEGIN, begin + 1) >= 0) {
            return null;
        }
        byte[] der;
        try {
            der = Base64.getMimeDecoder().decode(text.substring(begin + BEGIN.length(), end));
        } catch (IllegalArgumentException e) {
            return null;
        }
        for (String algorithm : new String[]{"RSA", "EC"}) {
            try {
                return KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(der));
            } catch (GeneralSecurityException ignored) {
                // try the next algorithm
            }
        }
        return null;
    }

    static byte[] pem(PublicKey key) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.getEncoded());
        return (BEGIN + "\n" + body + "\n" + END + "\n").getBytes(StandardCharsets.US_ASCII);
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
                boolean revoked = revocations && name.equals(REVOKED);
                if (!name.endsWith(".pem") && !revoked) {
                    continue;
                }
                PosixFileAttributes fa = Files.readAttributes(f, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!fa.isRegularFile() || unsafe(fa) || fa.size() > MAX_FILE) {
                    throw new IllegalStateException("unsafe feature plugin trust file " + f);
                }
                if (revoked) {
                    into.put(name, Files.readAllBytes(f));
                    continue;
                }
                PublicKey key = publicKey(Files.readAllBytes(f));
                if (key != null) {
                    into.put(prefix + name, pem(key));
                }
            }
        }
    }

    private static Map<String, byte[]> files(Path platformKeys, Path localKeys) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        collect(platformKeys, "war-", false, files);
        collect(localKeys, "local-", true, files);
        return files;
    }

    /** The bundle of the platform keys and the local keys and revocations; the same files give the same bytes. */
    public static byte[] build(Path platformKeys, Path localKeys) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<String, byte[]> e : files(platformKeys, localKeys).entrySet()) {
            out.write(header(e.getKey(), e.getValue().length));
            out.write(e.getValue());
            out.write(new byte[(512 - e.getValue().length % 512) % 512]);
        }
        out.write(new byte[1024]);
        return out.toByteArray();
    }

    /** The keys of the bundle a package signature may verify against: every key the revocations do not name. */
    public static List<PublicKey> trustedKeys(Path platformKeys, Path localKeys) throws IOException {
        Map<String, byte[]> files = files(platformKeys, localKeys);
        Set<String> revoked = new HashSet<>();
        byte[] list = files.remove(REVOKED);
        if (list != null) {
            for (String line : new String(list, StandardCharsets.US_ASCII).split("\n")) {
                if (!line.trim().isEmpty()) {
                    revoked.add(line.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        List<PublicKey> keys = new ArrayList<>();
        for (byte[] pem : files.values()) {
            PublicKey key = publicKey(pem);
            if (key != null && !revoked.contains(DigestUtils.sha256Hex(key.getEncoded()))) {
                keys.add(key);
            }
        }
        return keys;
    }

    private static void put(byte[] h, int off, int len, String value) {
        byte[] b = value.getBytes(StandardCharsets.US_ASCII);
        if (b.length > len) {
            throw new IllegalStateException("tar field too long: " + value);
        }
        System.arraycopy(b, 0, h, off, b.length);
    }

    private static byte[] header(String name, long size) {
        if (name.getBytes(StandardCharsets.US_ASCII).length > 100) {
            throw new IllegalStateException("feature plugin key file name too long: " + name);
        }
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
