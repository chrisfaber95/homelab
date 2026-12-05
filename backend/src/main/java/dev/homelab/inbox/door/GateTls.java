package dev.homelab.inbox.door;

import com.sun.net.httpserver.HttpsConfigurator;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * The Tailscale certificate of the kitt gate (H-033). A directory holds {@code fullchain.pem} (the certificate chain) and
 * {@code key.pem} (the private key as PKCS#8, {@code BEGIN PRIVATE KEY}); {@code scripts/32-kitt-cert.sh} writes both
 * from {@code tailscale cert} and renews them from a timer. {@link #changed()} says whether the files were replaced
 * since the last {@link #load()}, so the gate can pick up a renewed certificate without a restart.
 */
final class GateTls {

    static final String CHAIN = "fullchain.pem";
    static final String KEY = "key.pem";

    private final Path dir;
    private FileTime seen;

    GateTls(Path dir) {
        this.dir = dir;
    }

    /** Reads the files and builds the TLS configuration; throws when a file is missing or not usable (the gate then stays off). */
    synchronized HttpsConfigurator load() throws IOException {
        Path chainFile = dir.resolve(CHAIN);
        Path keyFile = dir.resolve(KEY);
        FileTime stamp = stamp();
        try {
            List<Certificate> chain;
            try (var in = new ByteArrayInputStream(Files.readAllBytes(chainFile))) {
                chain = List.copyOf(CertificateFactory.getInstance("X.509").generateCertificates(in));
            }
            if (chain.isEmpty()) {
                throw new IOException(chainFile + " holds no certificate");
            }
            PrivateKey key = privateKey(Files.readString(keyFile, StandardCharsets.US_ASCII));
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("kitt", key, new char[0], chain.toArray(new Certificate[0]));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(store, new char[0]);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            seen = stamp;
            return new HttpsConfigurator(ctx);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("the certificate in " + dir + " is not usable: " + e.getMessage(), e);
        }
    }

    /** True when either file is newer or older than at the last load. */
    synchronized boolean changed() {
        try {
            return !stamp().equals(seen);
        } catch (IOException e) {
            return false; // keep serving the loaded certificate
        }
    }

    private FileTime stamp() throws IOException {
        long a = Files.getLastModifiedTime(dir.resolve(CHAIN)).toMillis();
        long b = Files.getLastModifiedTime(dir.resolve(KEY)).toMillis();
        return FileTime.fromMillis(Math.max(a, b) * 31 + Math.min(a, b));
    }

    private static PrivateKey privateKey(String pem) throws GeneralSecurityException {
        if (!pem.contains("BEGIN PRIVATE KEY")) {
            throw new IllegalArgumentException("key.pem must be a PKCS#8 key (BEGIN PRIVATE KEY)");
        }
        String b64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64));
        GeneralSecurityException last = null;
        for (String algorithm : List.of("EC", "RSA")) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec);
            } catch (GeneralSecurityException e) {
                last = e;
            }
        }
        throw last;
    }
}
