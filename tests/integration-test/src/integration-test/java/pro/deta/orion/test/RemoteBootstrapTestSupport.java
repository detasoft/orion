package pro.deta.orion.test;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;

import pro.deta.orion.keymaterial.KeyMaterialOperation;

import pro.deta.orion.KeyMaterialBootstrap;

import java.security.KeyPair;
import pro.deta.orion.internal.UserEmail;

import org.apache.sshd.common.config.keys.PublicKeyEntry;
import pro.deta.orion.BootstrapContext;
import pro.deta.orion.auth.SshCredentialListResult;
import pro.deta.orion.auth.SshCredentialUpdateResult;
import pro.deta.orion.component.DaggerOrionComponent;
import pro.deta.orion.component.OrionComponent;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.keymaterial.KeyMaterialConstants;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.acl.RootPasswordReset;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Native upstream authentication, material and runtime wiring shared by remote bootstrap scenarios. */
final class RemoteBootstrapTestSupport {
    static String cacheName(BootstrapContext context, String name) {
        return context.repositoryProvider().find(name).valueOrFailure(name).repositoryId().name();
    }

    static NativeGitRepository registerInputs(RuntimeHttpTestSupport.StartedOrion upstream) {
        GitRepositoryFactory factory = upstream.component().gitProjects().factory();
        NativeGitRepository repository = factory.create(
                RepositoryName.parse("bootstrap-inputs"), factory.defaultStorage())
                .valueOrFailure("create bootstrap inputs");
        upstream.repositoryProvider().register(repository.name(), repository);
        return repository;
    }

    static final String PASSWORD_ENV = "BOOTSTRAP_TEST_PASSWORD";

    private RemoteBootstrapTestSupport() {
    }

    static OrionComponent runtimeComponent(
            BootstrapConfiguration configuration, BootstrapContext context,
            pro.deta.orion.event.OrionEventManager events) throws java.io.IOException, java.security.GeneralSecurityException {
        return runtimeComponent(configuration, context, events, false);
    }

    static OrionComponent runtimeComponent(
            BootstrapConfiguration configuration, BootstrapContext context,
            pro.deta.orion.event.OrionEventManager events, boolean createIfMissing)
            throws java.io.IOException, java.security.GeneralSecurityException {
        return DaggerOrionComponent.builder()
                .bootstrapConfiguration(configuration)
                .createIfMissing(createIfMissing)
                .configurationStorage(context.configurationStorage())
                .rootPasswordReset(new RootPasswordReset(false))
                .keyMaterial(context.keyMaterial())
                .eventManager(events)
                .sshHostKeyProvider(context.sshHostKeys(List.of()))
                .gitRepositoryFactory(context.gitRepositoryFactory())
                .gitRepositories(context.repositoryProvider())
                .s3Transport(context.s3Transport())
                .build();
    }

    static Map<String, String> configureSources(
            Path directory,
            BootstrapConfiguration configuration,
            RuntimeHttpTestSupport.StartedOrion upstream,
            String transport) throws Exception {
        String location;
        String credential;
        Path credentialFile = directory.toRealPath().resolve("upstream-credential");
        String credentialReference = credentialFile.toUri().toString();
        Map<String, String> authentication;
        if ("http".equals(transport)) {
            credential = TestBearerTokens.issueRootToken(upstream.accessControlService(),
                    upstream.component().configurationEditor(), 600);
            location = "git+" + upstream.httpUrl("/r/bootstrap-inputs.git");
            authentication = Map.of("credentialKind", "token", "credential", credentialReference);
        } else {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            var key = generator.generateKeyPair();
            SshCredentialListResult listed = upstream.accessControlService().listSshCredentials("root");
            assertThat(listed).isInstanceOf(SshCredentialListResult.Success.class);
            if (((SshCredentialListResult.Success) listed).credentials().isEmpty()) {
                TestBearerTokens.enrollRootKey(upstream.accessControlService(), upstream.component().configurationEditor(), key);
            } else {
                TestRuntimeBootstrap.withAccess(upstream.component().configurationEditor(),
                    new pro.deta.orion.internal.ChangeMetadata(UserEmail.EMPTY, "add root test key"), edit -> {
                    assertThat(edit
                        .addSshCredentials("root", List.of(PublicKeyEntry.toString(key.getPublic()))))
                            .isInstanceOf(SshCredentialUpdateResult.Success.class);
                    edit.apply();
                    return null;
                });
            }
            credential = "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(key.getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n";
            int port = upstream.sshPort();
            StringBuilder hosts = new StringBuilder();
            for (KeyPair hostKey : upstream.identity().sshHostKeys().loadKeys(null)) {
                hosts.append(PublicKeyEntry.toString(hostKey.getPublic())).append('\n');
            }
            location = "git+ssh://root@localhost:" + port + "/bootstrap-inputs.git";
            authentication = Map.of("credentialKind", "private-key", "credential", credentialReference,
                    "knownHosts", hosts.toString());
        }
        Files.writeString(credentialFile, credential);
        if (Files.getFileStore(credentialFile).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(credentialFile, PosixFilePermissions.fromString("rw-------"));
        }
        for (BootstrapSourceConfig source : List.of(configuration.getBootstrap().getConfiguration(),
                configuration.getBootstrap().getKeyMaterial())) {
            source.setLocation(location);
            source.setAuth(authentication);
        }
        return Map.of(PASSWORD_ENV, "bootstrap-test-password");
    }

    static byte[] materialBytes(BootstrapConfiguration configuration, Map<String, String> environment)
            throws Exception {
        try (pro.deta.orion.test.util.OrionTestRuntime runtime =
                new pro.deta.orion.test.util.OrionTestRuntime()) {
            char[] password =
                    pro.deta.orion.KeyMaterialResourceResolver.standard(environment)
                            .resolvePassword(
                                    configuration.getBootstrap().getKeyMaterial().getPassword());
            InMemoryBlobStorage store = runtime.pkcs12Store(password);
            java.util.Arrays.fill(password, (char) 0);
        try (OrionKeyMaterial material = TestServerIdentityMaterial.openMaterial(
                configuration, environment, store)) {
            try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                modification.generateKey(KeyMaterialBootstrap.signingKeys(
                        configuration.getBootstrap().getKeyMaterial()).getFirst()
                                    .alias(),
                            java.util.Set.of(
                                    pro.deta.orion.keymaterial.KeyMaterialPurpose.SERVER_SIGNING),
                            pro.deta.orion.keymaterial.KeyMaterialAlgorithm.RSA,
                        KeyMaterialConstants.RSA_KEY_SIZE_BITS);
                modification.commit(VcChangeDescription.EMPTY);
            }
            TestServerIdentityMaterial.hostKeys(material);
        }
        return store.readBytes(new VcRevision.Latest());
    }

}

}
