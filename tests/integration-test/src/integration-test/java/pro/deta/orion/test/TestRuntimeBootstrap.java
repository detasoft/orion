package pro.deta.orion.test;

import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RepositoryAddress;
import java.util.List;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.ConfigurationBootstrap;
import pro.deta.orion.KeyMaterialBootstrap;

import pro.deta.orion.component.DaggerOrionComponent;
import pro.deta.orion.component.OrionComponent;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.proxy.GitBootstrapSources;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.acl.RootPasswordReset;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.VcRevision;


final class TestRuntimeBootstrap {
    private TestRuntimeBootstrap() {
    }

    static OrionDocument withProject(OrionDocument document, String name, String branch) {
        RepositoryAddress address = RepositoryAddress.parse(name);
        OrionDocument.Repository repository = new OrionDocument.Repository(address.repositoryId(), "",
                "refs/heads/" + branch, List.of(), List.of(), List.of(), List.of(), java.util.Optional.empty());
        OrionDocument.Team team = new OrionDocument.Team(
                address.teamId(), "", List.of(), List.of(), List.of(repository));
        OrionDocument.Organization organization = new OrionDocument.Organization(address.organizationId(), "",
                List.of(), List.of(), List.of(), List.of(team), List.of(), List.of(), List.of(), List.of());
        return new OrionDocument(document.system(), List.of(organization));
    }

    static byte[] configurationXml(pro.deta.orion.config.OrionConfigurationEditor editor) throws java.io.IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        pro.deta.orion.schema.orion.OrionDocumentCodec.write(editor.current().result()
                .valueOrFailure("Cannot read configuration document"), output);
        return output.toByteArray();
    }

    static <T> T withAccess(pro.deta.orion.config.OrionConfigurationEditor editor,
            pro.deta.orion.internal.ChangeMetadata metadata,
            java.util.function.Function<pro.deta.orion.acl.AccessControlAccess, T> operation) {
        pro.deta.orion.config.OrionConfigurationModification modification =
                editor.edit(editor.current().revision(), metadata);
        pro.deta.orion.acl.AccessControlAccess access = new pro.deta.orion.acl.AccessControlAccess(
                modification, new pro.deta.orion.crypto.OrionPasswordHashingService());
        try {
            T result = operation.apply(access);
            awaitConfiguration(editor, modification.revision());
            return result;
        } finally {
            access.discard();
        }
    }

    static void awaitConfiguration(pro.deta.orion.config.OrionConfigurationEditor editor,
            VcRevision revision) {
        if (!pro.deta.orion.util.OrionUtils.waitForCondition(
                () -> editor.current().revision().equals(revision))) {
            throw new IllegalStateException("Configuration revision was not activated");
        }
    }

    static void updateConfiguration(OrionComponent component, VcRevision revision,
            pro.deta.orion.internal.ChangeMetadata metadata,
            java.util.function.UnaryOperator<pro.deta.orion.schema.orion.v2.OrionDocument> update) {
        pro.deta.orion.config.OrionConfigurationModification modification =
                component.configurationEditor().edit(revision, metadata);
        try {
            modification.update(update).apply();
            awaitConfiguration(component.configurationEditor(), modification.revision());
        } finally {
            modification.discard();
        }
    }

    static OrionComponent.Builder componentBuilder(
            BootstrapConfiguration configuration,
            OrionKeyMaterial material,
            KeyPairProvider sshHostKeys) {
        return componentBuilder(configuration, material, sshHostKeys, new RootPasswordReset(false));
    }

    static OrionComponent.Builder componentBuilder(
            BootstrapConfiguration configuration,
            OrionKeyMaterial material,
            KeyPairProvider sshHostKeys,
            RootPasswordReset rootPasswordReset) {
        pro.deta.orion.event.OrionEventManager events = new pro.deta.orion.event.OrionEventManager();
        GitStorage backend = GitStorage.file(
                new ConfigurationContext(configuration).getFileGitStoragePath(), events);
        GitRepositories repositories = new GitRepositories();
        GitBootstrapSources sources = new GitBootstrapSources(repositories, backend, System.getenv());
        GitFile file = sources.resolveBootstrap(
                GitBootstrapSources.CONFIGURATION_SOURCE,
                configuration.getBootstrap().getConfiguration(),
                true).orElseThrow();
        return DaggerOrionComponent.builder()
                .bootstrapConfiguration(configuration)
                .configurationStorage(ConfigurationBootstrap.storage(file))
                .rootPasswordReset(rootPasswordReset)
                .keyMaterial(material.selectSigningKeys(
                        KeyMaterialBootstrap.signingKeys(configuration.getBootstrap().getKeyMaterial())))
                .eventManager(events)
                .sshHostKeyProvider(sshHostKeys)
                .gitBootstrapSources(sources)
                .gitRepositories(repositories)
                .defaultStorage(backend)
                .s3Transport(new S3Transport());
    }
}
