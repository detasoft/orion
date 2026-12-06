package pro.deta.orion;

import lombok.extern.slf4j.Slf4j;
import pro.deta.orion.component.DaggerOrionComponent;
import pro.deta.orion.component.OrionComponent;
import pro.deta.orion.event.OrionEventManager;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import pro.deta.orion.bootstrap.config.SshHostKeyReferenceConfig;
import pro.deta.orion.bootstrap.config.location.BootstrapConfigurationReader;
import pro.deta.orion.lifecycle.OrionApplicationLifecycle;
import pro.deta.orion.lifecycle.state.StateMachineDefinition;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.DevProcessRecord;

import java.io.IOException;
import java.io.PrintStream;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.security.GeneralSecurityException;
import java.util.function.Supplier;

import static pro.deta.orion.lifecycle.state.StandardStateDefinition.RUNNING;

@Slf4j
public class App {
    public static void main(String[] args) throws IOException {
        int exitCode = runCommand(
                args,
                System.out,
                System.err,
                ReleaseVerifier.systemDefault(),
                OrionServiceManager::systemDefault);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    static int runCommand(
            String[] args,
            PrintStream output,
            PrintStream errors,
            ReleaseVerifier verifier,
            Supplier<OrionServiceManager> serviceManagerSupplier
    ) throws IOException {
        AppOptions options;
        try {
            options = AppOptions.parse(args);
        } catch (IllegalArgumentException e) {
            errors.println(e.getMessage());
            errors.print(usageFor(args));
            return 2;
        }

        if (options.helpRequested()) {
            output.print(options.command() == AppOptions.Command.VERIFY
                    ? AppOptions.verifyUsage()
                    : AppOptions.usage());
            return 0;
        }

        if (options.command() == AppOptions.Command.VERIFY) {
            return verifier.verify(options, output, errors);
        }

        return switch (options.command()) {
            case RUN -> runApplication(options);
            case START -> serviceManagerSupplier.get().start(options.applicationArguments(), output, errors);
            case STOP -> serviceManagerSupplier.get().stop(output, errors);
            case STATUS -> serviceManagerSupplier.get().status(output, errors);
            case RESTART -> serviceManagerSupplier.get().restart(options.applicationArguments(), output, errors);
            case VERIFY -> throw new IllegalStateException("Verify command should be handled earlier");
        };
    }

    private static int runApplication(AppOptions options) {
        BootstrapConfigurationReader reader = options.configurationLocation() == null
                ? new BootstrapConfigurationReader()
                : new BootstrapConfigurationReader(options.configurationLocation());
        try {
            BootstrapConfiguration configuration = reader.readConfiguration();
            OrionApplicationLifecycle.BOOTSTRAP.getLogInitializer().configureScopedLogs(
                    new ConfigurationContext(configuration).getLogDir());
            OrionEventManager events = new OrionEventManager();
            try (BootstrapContext bootstrap = BootstrapContext.open(
                    configuration, Map.copyOf(System.getenv()), options.keyMaterialCreation(), events)) {
                KeyPairProvider sshHostKeys = bootstrap.sshHostKeys(sshHostKeyAliases(configuration));
                OrionComponent orionComponent = DaggerOrionComponent.builder()
                        .bootstrapConfiguration(configuration)
                        .rootPasswordReset(options.rootPasswordReset())
                        .signingMaterial(bootstrap.signingMaterial())
                        .keyMaterial(bootstrap.keyMaterial())
                        .sshHostKeyProvider(sshHostKeys)
                        .nativeGitRepositoryProvider(bootstrap.repositoryFactory())
                        .configuredRepositoryFactory(bootstrap.storageFactory())
                        .s3Transport(bootstrap.s3Transport())
                        .eventManager(events)
                        .build();
                return run(orionComponent.orionApplicationLifecycle(), true,
                        () -> recordDevelopmentServer(orionComponent, configuration));
            }
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            log.error("Cannot bootstrap Orion runtime", failure);
            return 1;
        }
    }

    private static List<String> sshHostKeyAliases(BootstrapConfiguration configuration) {
        if (configuration.getTransport().getSsh().getHostKeys() == null) {
            throw new IllegalArgumentException("SSH host key references must not be null");
        }
        List<String> references = new ArrayList<>();
        for (SshHostKeyReferenceConfig configured : configuration.getTransport().getSsh().getHostKeys()) {
            if (configured == null) {
                throw new IllegalArgumentException("SSH host key reference must not be null");
            }
            if (configured.getAlias() == null || configured.getAlias().isBlank()) {
                throw new IllegalArgumentException("SSH host key alias must not be empty");
            }
            references.add(configured.getAlias());
        }
        return List.copyOf(references);
    }

    private static String usageFor(String[] args) {
        if (args.length > 0 && "verify".equals(args[0])) {
            return AppOptions.verifyUsage();
        }
        return AppOptions.usage();
    }

    static int run(OrionApplicationLifecycle lifecycle, boolean installShutdownHook) {
        return run(lifecycle, installShutdownHook, () -> () -> {});
    }

    private static Runnable recordDevelopmentServer(OrionComponent component, BootstrapConfiguration configuration) {
        if (System.getenv("ORION_DEV_PROCESS_LOG") == null) return () -> {};
        int[] ports = {component.httpTransport().boundHttpPort(), component.httpTransport().boundHttpsPort(),
                component.sshTransport().boundPort(), component.nativeGitTransport().boundPort()};
        List<String> listeners = new ArrayList<>();
        for (int port : ports) {
            if (port > 0) listeners.add(Integer.toString(port));
        }
        return DevProcessRecord.started("server", new ConfigurationContext(configuration).getBaseDir(),
                listeners.isEmpty() ? "-" : String.join(",", listeners));
    }

    private static int run(OrionApplicationLifecycle lifecycle, boolean installShutdownHook,
                           Supplier<Runnable> recordStartup) {
        StateMachineDefinition.State state = lifecycle.runApplication();
        if (!RUNNING.equals(state)) {
            log.error("Orion startup failed with state {}", state);
            lifecycle.shutdownApplication();
            return 1;
        }

        Thread shutdownHook = null;
        if (installShutdownHook) {
            shutdownHook = new Thread(() -> shutdown(lifecycle), "orion-shutdown-hook");
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        }

        try {
            Runnable recordStop = recordStartup.get();
            try {
                lifecycle.waitForShutdown();
                return 0;
            } finally {
                recordStop.run();
            }
        } finally {
            removeShutdownHook(shutdownHook);
        }
    }

    private static void shutdown(OrionApplicationLifecycle lifecycle) {
        try {
            lifecycle.shutdownApplication();
        } catch (RuntimeException e) {
            log.error("Orion shutdown hook failed", e);
        }
    }

    private static void removeShutdownHook(Thread shutdownHook) {
        if (shutdownHook == null) {
            return;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM shutdown is already in progress.
        }
    }
}
