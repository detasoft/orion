package pro.deta.orion.keymaterial;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/** Issues the self-signed certificate that PKCS12 needs to store a private key without an issued chain. */
final class StorageCertificate {
    private static final String ORGANIZATION = "Orion Storage";
    private static final Duration VALIDITY = Duration.ofDays(3650);
    private static final Duration NOT_BEFORE_SKEW = Duration.ofMinutes(1);
    private static final int SERIAL_BITS = 159;
    private static final SecureRandom RANDOM = new SecureRandom();

    private StorageCertificate() {
    }

    static X509Certificate issue(String alias, KeyMaterialDescriptor descriptor, KeyPair keyPair)
            throws GeneralSecurityException {
        Instant now = Instant.now();
        X500Name subject = subject(alias, descriptor.formatPurposes());
        X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject,
                serialNumber(),
                Date.from(now.minus(NOT_BEFORE_SKEW)),
                Date.from(now.plus(VALIDITY)),
                subject,
                keyPair.getPublic());
        try {
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
            ContentSigner signer = new JcaContentSignerBuilder(
                    descriptor.algorithm().requireSignatureAlgorithm()).build(keyPair.getPrivate());
            X509Certificate certificate = new JcaX509CertificateConverter()
                    .getCertificate(builder.build(signer));
            certificate.verify(keyPair.getPublic());
            return certificate;
        } catch (CertIOException e) {
            throw new GeneralSecurityException("Cannot add storage certificate extensions", e);
        } catch (OperatorCreationException e) {
            throw new GeneralSecurityException("Cannot create storage certificate signer", e);
        } catch (CertificateException e) {
            throw new GeneralSecurityException("Cannot convert storage certificate", e);
        }
    }

    /** Returns whether the chain is only the certificate that {@link #issue} creates for storage. */
    static boolean matches(List<X509Certificate> chain) {
        if (chain.size() != 1) return false;
        X509Certificate certificate = chain.getFirst();
        return certificate.getBasicConstraints() < 0
                && certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())
                && certificate.getSubjectX500Principal().getName().contains("O=" + ORGANIZATION);
    }

    private static X500Name subject(String alias, String purpose) {
        return new X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.CN, alias)
                .addRDN(BCStyle.OU, purpose)
                .addRDN(BCStyle.O, ORGANIZATION)
                .build();
    }

    private static BigInteger serialNumber() {
        return new BigInteger(SERIAL_BITS, RANDOM).add(BigInteger.ONE);
    }
}
