package pro.deta.orion;

import pro.deta.orion.keymaterial.KeyMaterialOperation;

import pro.deta.orion.util.VcChangeDescription;


import pro.deta.orion.git.fileapi.GitBlobStorage;
import pro.deta.orion.git.fileapi.GitFile;

import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.bootstrap.config.KeyMaterialConfig;
import pro.deta.orion.bootstrap.config.ServerSigningConfig;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.proxy.GitRepositoryFactory.BootstrapSource;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialConstants;
import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.util.ResourceScheme;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Resolves KMS bootstrap settings and initializes missing material through a committed operation. */
public final class KeyMaterialBootstrap {
    private KeyMaterialBootstrap() {
    }

    static OrionKeyMaterial open(
            BootstrapConfiguration configuration,
            String signingAlias,
            Map<String, String> environment,
            GitRepositoryFactory factory,
            GitRepositories repositories,
            boolean createIfMissing,
            OrionEventManager events) throws IOException, GeneralSecurityException {
        if (configuration == null) {
            throw new IllegalArgumentException("Orion configuration must not be null");
        }
        KeyMaterialConfig material = configuration.getBootstrap().getKeyMaterial();
        Path baseDirectory = ConfigurationContext.baseDirectory(configuration, environment);
        KeyMaterialResourceResolver resolver = KeyMaterialResourceResolver.standard(environment);
        String password = resolveAgainstBaseDirectory(material.getPassword(), baseDirectory, "password");
        try (KeyMaterialOptions options = resolver.pkcs12Options(password)) {
            Optional<GitFile> gitSource = createIfMissing
                    ? factory.initializeBootstrap(BootstrapSource.MATERIAL, material, repositories)
                    : factory.openBootstrap(BootstrapSource.MATERIAL, material, repositories);
            BlobStorage store = gitSource.isPresent()
                    ? new GitBlobStorage(gitSource.orElseThrow())
                    : resolver.resolveSource(resolveAgainstBaseDirectory(
                            material.getLocation(), baseDirectory, "location"), events);
            KeyMaterialRepository repository = new KeyMaterialRepository(
                    store, new KeyMaterialCodec(options), events);
            OrionKeyMaterial keys = OrionKeyMaterial.open(repository);
            try {
                Optional<KeyMaterialOperation> creation = repository.openIfMissing();
                if (creation.isPresent()) {
                    try (KeyMaterialOperation modification = creation.orElseThrow()) {
                        if (!createIfMissing) {
                            throw new GeneralSecurityException(
                                    "Key material store is missing and creation was not requested");
                        }
                        modification.material(signingAlias,
                                Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA)
                                .generate(KeyMaterialConstants.RSA_KEY_SIZE_BITS);
                        modification.commit(VcChangeDescription.EMPTY);
                    }
                }
                KeyMaterialId activeKey = keys.resolve(new KeyMaterialId(signingAlias, 0));
                keys.require(activeKey, Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA);
                return keys;
            } catch (IOException | GeneralSecurityException | RuntimeException failure) {
                keys.close();
                throw failure;
            }
        }
    }

    public static String signingAlias(KeyMaterialConfig material) {
        requireMaterialConfig(material);
        ServerSigningConfig signing = material.getServerSigning();
        if (signing == null) {
            throw new IllegalArgumentException("Server signing configuration must not be null");
        }
        KeyMaterialAlgorithm algorithm;
        try {
            algorithm = KeyMaterialAlgorithm.valueOf(required(signing.getAlgorithm(), "algorithm")
                    .toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Unsupported server signing algorithm", failure);
        }

        if (algorithm != KeyMaterialAlgorithm.RSA) {
            throw new IllegalArgumentException("JWT server signing material must use RSA");
        }
        return required(signing.getAlias(), "signing alias").trim();
    }

    private static String resolveAgainstBaseDirectory(
            String reference,
            Path baseDirectory,
            String label) {
        ResourceLocation location = ResourceLocation.parse(
                required(reference, "key material " + label), "Key material " + label);
        return switch (location.scheme()) {
            case ResourceScheme.Empty ignored -> baseDirectory.resolve(location.raw()).normalize().toString();
            case ResourceScheme.File ignored -> {
                String value = location.pathOrSchemeSpecificPart(
                        "Key material " + label + " file reference must include a path");
                Path path = Path.of(value);
                yield path.isAbsolute()
                        ? "file:" + path.normalize()
                        : "file:" + baseDirectory.resolve(path).normalize();
            }
            default -> location.raw();
        };
    }

    private static void requireMaterialConfig(KeyMaterialConfig material) {
        if (material == null) {
            throw new IllegalArgumentException("Key material configuration must not be null");
        }
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Orion key material " + label + " must not be empty");
        }
        return value;
    }
}
