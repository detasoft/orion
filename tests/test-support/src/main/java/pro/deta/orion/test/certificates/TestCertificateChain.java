package pro.deta.orion.test.certificates;

import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.security.auth.x500.X500Principal;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.concurrent.atomic.AtomicLong;

public final class TestCertificateChain {
    private static final AtomicLong SERIAL = new AtomicLong(1);

    private TestCertificateChain() {
    }

    public static X509Certificate selfSignedLeaf(String commonName, KeyPair keyPair) throws Exception {
        X500Principal subject = new X500Principal("CN=" + commonName);
        return issue(subject, keyPair, subject, keyPair, false);
    }

    public static X509Certificate selfSignedLeaf(String commonName, KeyPair keyPair, Instant before, Instant after)
            throws Exception {
        X500Principal subject = new X500Principal("CN=" + commonName);
        return issue(subject, keyPair, subject, keyPair, false, before, after);
    }

    public static Authority root(String commonName) throws Exception {
        KeyPair keyPair = keyPair();
        X500Principal subject = new X500Principal("CN=" + commonName);
        return new Authority(keyPair, issue(subject, keyPair, subject, keyPair, true));
    }

    public static X509Certificate leaf(String commonName, KeyPair keyPair, Authority issuer) throws Exception {
        return issue(
                issuer.certificate().getSubjectX500Principal(),
                issuer.keyPair(),
                new X500Principal("CN=" + commonName),
                keyPair,
                false);
    }

    public static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static X509Certificate issue(
            X500Principal issuer,
            KeyPair issuerKeyPair,
            X500Principal subject,
            KeyPair subjectKeyPair,
            boolean authority) throws Exception {
        Instant now = Instant.now();
        return issue(issuer, issuerKeyPair, subject, subjectKeyPair, authority,
                now.minus(1, ChronoUnit.DAYS), now.plus(30, ChronoUnit.DAYS));
    }

    private static X509Certificate issue(X500Principal issuer, KeyPair issuerKeyPair,
            X500Principal subject, KeyPair subjectKeyPair, boolean authority, Instant before, Instant after)
            throws Exception {
        X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                issuer,
                BigInteger.valueOf(SERIAL.getAndIncrement()),
                Date.from(before),
                Date.from(after),
                subject,
                subjectKeyPair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(authority));
        builder.addExtension(
                Extension.keyUsage,
                true,
                new KeyUsage(authority
                        ? KeyUsage.keyCertSign | KeyUsage.cRLSign
                        : KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                .build(issuerKeyPair.getPrivate());
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(builder.build(signer));
        certificate.verify(issuerKeyPair.getPublic());
        return certificate;
    }

    public static SSLContext context(Authority ca, String identity) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("ca", ca.certificate());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        if (identity != null) {
            KeyPair pair = keyPair();
            X509Certificate leaf = leaf(identity, pair, ca);
            store.setKeyEntry(identity, pair.getPrivate(), new char[0],
                    new X509Certificate[]{leaf, ca.certificate()});
        }
        keys.init(store, new char[0]);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return tls;
    }

    public record Authority(KeyPair keyPair, X509Certificate certificate) {
    }
}
