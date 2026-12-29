package pro.deta.orion.keymaterial;

import pro.deta.orion.keymaterial.KeyMaterialTestRuntime.TestBlobStorage;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;

import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.revision;

import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.storage.InMemoryBlobStorage;

import org.junit.jupiter.api.Test;

import java.security.GeneralSecurityException;
import java.security.KeyStore;
import javax.crypto.KeyGenerator;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyMaterialVersionTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final KeyMaterialTestRuntime runtime = new KeyMaterialTestRuntime();

    @Test
    void retainsExactCertificateVersionsAcrossReloadAndBlocksDeletedHistory() throws Exception {
        InMemoryBlobStorage source = new TestBlobStorage(runtime.events);
        KeyMaterialId root = new KeyMaterialId("root", 1);
        X509Certificate first = TestCertificateChain.root("First").certificate();
        X509Certificate second = TestCertificateChain.root("Second").certificate();
        KeyMaterialId firstId;
        KeyMaterialId secondId;
        try (OrionKeyMaterial material = open(source)) {
            firstId = material.add("root", Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA,
                    first);
            String revision = material.revision();
            secondId = material.rotate(root, second);
            assertThat(firstId).isEqualTo(new KeyMaterialId("root", 1));
            assertThat(secondId).isEqualTo(new KeyMaterialId("root", 2));
            assertThat(material.revision()).isNotEqualTo(revision);
            assertThat(material.inventory()).containsExactly(secondId);
            assertThat(material.read(firstId).trustedCertificate()).isEqualTo(first);
            assertThat(material.read(secondId).trustedCertificate()).isEqualTo(second);
        }
        try (OrionKeyMaterial material = open(source)) {
            assertThat(material.read(firstId).trustedCertificate()).isEqualTo(first);
            assertThat(material.read(secondId).trustedCertificate()).isEqualTo(second);
            material.delete(root.alias());
            assertThatThrownBy(() -> material.read(firstId)).isInstanceOf(GeneralSecurityException.class);
            assertThatThrownBy(() -> material.read(secondId)).isInstanceOf(GeneralSecurityException.class);
        }
    }

    @Test
    void rotatesOneSigningAliasWithoutChangingOtherEntryIds() throws Exception {
        KeyMaterialId signing = new KeyMaterialId("signing", 1);
        KeyMaterialId other = new KeyMaterialId("other", 1);
        InMemoryBlobStorage source = new TestBlobStorage(runtime.events);
        byte[] payload = new byte[]{1, 2, 3};
        byte[] oldSignature;
        KeyMaterialId next;
        try (OrionKeyMaterial material = open(source)) {
            KeySpec spec = KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING, KeyMaterialPurpose.SSH_HOST),
                    KeyMaterialAlgorithm.RSA, 2048);
            material.prepare(List.of(new KeyRequest(signing, spec), new KeyRequest(other, spec)));
            oldSignature = material.sign(signing, payload);
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            next = material.rotate(signing, generator.generateKeyPair());
            KeyMaterialId active = material.read(next).id();
            assertThat(next).isEqualTo(new KeyMaterialId("signing", 2));
            assertThat(material.read(next).purposes()).isEqualTo(Set.of(KeyMaterialPurpose.SERVER_SIGNING, KeyMaterialPurpose.SSH_HOST));
            assertThat(material.read(other).id()).isEqualTo(other);
            assertThat(material.verify(signing, payload, oldSignature)).isTrue();
            assertThat(material.verify(active, payload, oldSignature)).isFalse();
        }
        try (OrionKeyMaterial material = open(source)) {
            assertThat(material.read(next).purposes()).isEqualTo(Set.of(KeyMaterialPurpose.SERVER_SIGNING, KeyMaterialPurpose.SSH_HOST));
            assertThat(material.inventory()).containsExactlyInAnyOrder(next, other);
            assertThat(material.verify(signing, payload, oldSignature)).isTrue();
            assertThat(material.verify(material.read(next).id(), payload, oldSignature)).isFalse();
        }
    }

    @Test
    void rotationFillsAMissingSizeAndRefusesAParameterItCannotRepeat() throws Exception {
        Set<KeyMaterialPurpose> host = Set.of(KeyMaterialPurpose.SSH_HOST);
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        try (OrionKeyMaterial material = open(new TestBlobStorage(runtime.events))) {
            KeyMaterialId imported = material.add("host", host, KeyMaterialAlgorithm.EC, ec.generateKeyPair());
            assertThatThrownBy(() -> material.rotate(imported))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("size is unknown");
            KeyMaterialId rotated = material.rotate(imported, 256);
            assertThat(KeySpec.builder(material.read(rotated)).build())
                    .isEqualTo(KeySpec.of(host, KeyMaterialAlgorithm.EC, 256));
            assertThatThrownBy(() -> material.rotate(rotated,
                    KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.EC, 256)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("use a new alias");

            KeyStore.PrivateKeyEntry current = (KeyStore.PrivateKeyEntry) material.read(rotated).content();
            Set<KeyStore.Entry.Attribute> attributes = new java.util.HashSet<>();
            for (KeyStore.Entry.Attribute attribute : current.getAttributes()) {
                if (!KeyMaterialRepository.DESCRIPTOR_ATTRIBUTE_OID.equals(attribute.getName())) {
                    attributes.add(attribute);
                }
            }
            attributes.add(new java.security.PKCS12Attribute(KeyMaterialRepository.DESCRIPTOR_ATTRIBUTE_OID,
                    "SSH_HOST;EC;curve=secp256r1;size=256"));
            KeyMaterialId curved = material.write(change -> change.add("host", new KeyStore.PrivateKeyEntry(
                    current.getPrivateKey(), current.getCertificateChain(), attributes)));
            String revision = material.revision();
            assertThat(material.read(curved).purposes()).isEqualTo(host);
            assertThatThrownBy(() -> material.rotate(curved, 256))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("curve");
            assertThatThrownBy(() -> KeySpec.builder(material.read(curved)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("curve");
            assertThat(material.revision()).isEqualTo(revision);
        }
    }

    @Test
    void deletingAnAliasHidesEveryVersionThatDiffersOnlyByCase() throws Exception {
        try (OrionKeyMaterial material = open(new TestBlobStorage(runtime.events))) {
            material.generate("\u03c3", KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                    KeyMaterialAlgorithm.AES, 256));
            KeyMaterialId replaced = material.rotate(new KeyMaterialId("\u03c2", 1),
                    javax.crypto.KeyGenerator.getInstance("AES").generateKey());
            material.delete(replaced.alias());
            assertThat(material.inventory()).isEmpty();
        }
    }

    @Test
    void deletesOneVersionAndKeepsTheOthersAcrossReload() throws Exception {
        InMemoryBlobStorage source = new TestBlobStorage(runtime.events);
        KeyMaterialId first = new KeyMaterialId("a", 1);
        KeyMaterialId second = new KeyMaterialId("a", 2);
        KeyMaterialId third = new KeyMaterialId("a", 3);
        try (OrionKeyMaterial material = open(source)) {
            material.generate("a", KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                    KeyMaterialAlgorithm.AES, 256));
            material.rotate(first, KeyGenerator.getInstance("AES").generateKey());
            material.rotate(second, KeyGenerator.getInstance("AES").generateKey());
            material.delete(second);
            KeyMaterialId rotated = material.write(change -> {
                change.delete(third);
                return change.rotate(first, KeyGenerator.getInstance("AES").generateKey());
            });
            assertThat(rotated).isEqualTo(new KeyMaterialId("a", 4));
        }
        try (OrionKeyMaterial reloaded = open(source)) {
            assertThat(reloaded.inventory()).containsExactly(new KeyMaterialId("a", 4));
            assertThat(reloaded.contains(first)).isTrue();
            assertThatThrownBy(() -> reloaded.read(second))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("deleted");
            assertThatThrownBy(() -> reloaded.read(third))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("deleted");
        }
    }

    @Test
    void doesNotGenerateADeletedAliasAgain() throws Exception {
        try (OrionKeyMaterial material = open(new TestBlobStorage(runtime.events))) {
            assertThatThrownBy(() -> material.write(change -> {
                change.generate("a", KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                        KeyMaterialAlgorithm.AES, 256));
                change.delete("a");
                return change.generate("a", KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                        KeyMaterialAlgorithm.AES, 256));
            })).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already exists");
            assertThat(material.inventory()).isEmpty();
        }
    }

    @Test
    void rejectsADeletionMarkerForAVersionThatWasNeverIssued() throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             KeyMaterialRepository repository = new KeyMaterialRepository(
                     new TestBlobStorage(runtime.events), new KeyMaterialCodec(options), runtime.events)) {
            KeyMaterialId first = repository.change().generate("a",
                    KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER), KeyMaterialAlgorithm.AES, 256));
            KeyStore snapshot = KeyStore.getInstance("PKCS12");
            snapshot.load(null, null);
            KeyStore.Entry key = new KeyStore.SecretKeyEntry(KeyGenerator.getInstance("AES").generateKey());
            repository.append(snapshot, new KeyMaterialRepository.Entry("a", key, first.version(), false));
            repository.append(snapshot, new KeyMaterialRepository.Entry("a", key, 2, true));
            assertThatThrownBy(() -> repository.view(snapshot, List.of()).find("a"))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("a:2");
        }
    }

    private OrionKeyMaterial open(BlobStorage source) throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password())) {
            return OrionKeyMaterial.open(new KeyMaterialRepository(source,
                    new KeyMaterialCodec(options), runtime.events));
        }
    }
}
