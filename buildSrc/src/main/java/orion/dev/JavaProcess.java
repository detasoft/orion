package orion.dev;

import org.apache.tools.ant.types.Commandline;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Internal;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.jvm.toolchain.JavaToolchainService;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public abstract class JavaProcess extends DevProcess {
    private final File workingDirectory = getProject().getRootDir();
    private final FileCollection runtime;
    private final Provider<JavaLauncher> launcher;
    private final String mainClass;

    @Internal public abstract ListProperty<String> getJvmArgs();
    @Internal public abstract ListProperty<String> getArguments();

    protected JavaProcess(String mainClass) {
        this.mainClass = mainClass;
        JavaPluginExtension java = getProject().getExtensions().getByType(JavaPluginExtension.class);
        runtime = java.getSourceSets().getByName("main").getRuntimeClasspath();
        dependsOn(runtime);
        launcher = getProject().getExtensions().getByType(JavaToolchainService.class).launcherFor(java.getToolchain());
    }

    public void argsFromEnv(String variable) {
        getArguments().addAll(getProject().getProviders().environmentVariable(variable).orElse("")
                .map(value -> List.of(Commandline.translateCommandline(value))));
    }

    protected abstract void addArguments(List<String> command);

    @Override
    protected ProcessBuilder command() throws IOException {
        List<String> command = new ArrayList<>();
        command.add(launcher.get().getExecutablePath().getAsFile().getAbsolutePath());
        command.add("--enable-native-access=ALL-UNNAMED");
        command.addAll(getJvmArgs().get());
        command.addAll(List.of("-cp", runtime.getAsPath(), mainClass));
        addArguments(command);
        return new ProcessBuilder(command).directory(workingDirectory);
    }
}
