package org.zstack.core.rest;

import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.util.io.pem.PemReader;

import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.*;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.List;

/** A separate trust domain for management commands and their responses. */
public final class AgentTls {
    static final String MN_ROLE = "mn";
    static final String HOST_ROLE = "host";
    private static final String CA_CERTIFICATE_FILE = "ca.crt";

    private final SSLContext context;
    private final X509TrustManager trust;
    private final String peerRole;

    private AgentTls(Path directory, String localRole) throws Exception {
        if (!MN_ROLE.equals(localRole) && !HOST_ROLE.equals(localRole)) {
            throw new IllegalArgumentException("Invalid Agent certificate role");
        }
        peerRole = MN_ROLE.equals(localRole) ? HOST_ROLE : MN_ROLE;
        X509Certificate ca = readCertificate(directory.resolve(CA_CERTIFICATE_FILE));
        ca.checkValidity();
        if (ca.getBasicConstraints() < 0) throw new CertificateException("Agent trust anchor is not a CA");
        X509Certificate leaf = readCertificate(directory.resolve(localRole + ".crt"));
        checkIdentity(leaf, localRole);
        leaf.verify(ca.getPublicKey());
        KeyStore identity = KeyStore.getInstance(KeyStore.getDefaultType());
        identity.load(null, null);
        try (PemReader reader = new PemReader(Files.newBufferedReader(
                directory.resolve(localRole + ".key"), StandardCharsets.US_ASCII))) {
            identity.setKeyEntry("identity", KeyFactory.getInstance("RSA").generatePrivate(
                    new PKCS8EncodedKeySpec(reader.readPemObject().getContent())), new char[0],
                    new java.security.cert.Certificate[]{leaf, ca});
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(identity, new char[0]);
        KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType());
        anchors.load(null, null);
        anchors.setCertificateEntry("cluster-ca", ca);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(anchors);
        trust = (X509TrustManager) factory.getTrustManagers()[0];
        context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), new TrustManager[]{new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return trust.getAcceptedIssuers(); }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                trust.checkClientTrusted(chain, authType);
                checkPeer(chain);
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                trust.checkServerTrusted(chain, authType);
                checkPeer(chain);
            }
        }}, null);
    }

    public static AgentTls load(Path directory, String role) throws Exception {
        return new AgentTls(directory, role);
    }

    public SSLContext getContext() { return context; }

    public static X509Certificate readCertificate(Path path) throws Exception {
        try (InputStream input = Files.newInputStream(path)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
    }

    public void verifyPeer(X509Certificate[] chain) throws CertificateException {
        trust.checkClientTrusted(chain, "RSA");
        checkPeer(chain);
    }

    private void checkPeer(X509Certificate[] chain) throws CertificateException {
        if (chain == null || chain.length == 0) throw new CertificateException("Missing Agent identity");
        checkIdentity(chain[0], peerRole);
        for (X509Certificate certificate : chain) certificate.checkValidity();
    }

    private static void checkIdentity(X509Certificate certificate, String role) throws CertificateException {
        certificate.checkValidity();
        try {
            int roles = 0;
            for (Rdn rdn : new LdapName(certificate.getSubjectX500Principal().getName()).getRdns()) {
                if ("OU".equalsIgnoreCase(rdn.getType())) {
                    roles++;
                    if (!role.equals(rdn.getValue())) {
                        throw new CertificateException("Agent certificate OU role must be " + role);
                    }
                }
            }
            if (roles != 1) {
                throw new CertificateException("Agent certificate must contain exactly one OU role");
            }
            if (certificate.getBasicConstraints() >= 0) {
                throw new CertificateException("Agent identity certificate must not be a CA");
            }
            List<String> usages = certificate.getExtendedKeyUsage();
            if (usages == null || !usages.contains(KeyPurposeId.id_kp_serverAuth.getId()) ||
                    !usages.contains(KeyPurposeId.id_kp_clientAuth.getId())) {
                throw new CertificateException("Agent certificate requires serverAuth and clientAuth usages");
            }
        } catch (javax.naming.InvalidNameException e) {
            throw new CertificateException("Invalid Agent certificate subject", e);
        }
    }
}
