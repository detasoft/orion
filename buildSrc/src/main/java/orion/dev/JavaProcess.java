package orion.dev;

import org.apache.tools.ant.types.Commandline;
import org.gradle.api.Project;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.ListProperty;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.jvm.toolchain.JavaToolchainService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

abstract class JavaProcess extends DevProcess {
    protected final ListProperty<String> jvmArgs;
    private final String mainClass;

    JavaProcess(Project owner, String module, String service, String mainClass) {
        super(owner, module, service);
        this.mainClass = mainClass;
        jvmArgs = project.getObjects().listProperty(String.class);
        run.configure(task -> task.dependsOn(runtime()));
    }

    private FileCollection runtime() {
        return project.getExtensions().getByType(JavaPluginExtension.class)
                .getSourceSets().getByName("main").getRuntimeClasspath();
    }

    protected List<String> arguments() {
        String variable = "ORION_" + serviceName.toUpperCase(java.util.Locale.ROOT) + "_ARGS";
        String raw = project.getProviders().environmentVariable(variable).getOrElse("");
        return new ArrayList<>(List.of(Commandline.translateCommandline(raw)));
    }

    @Override
    protected ProcessBuilder command() throws IOException {
        JavaPluginExtension java = project.getExtensions().getByType(JavaPluginExtension.class);
        JavaLauncher launcher = project.getExtensions().getByType(JavaToolchainService.class)
                .launcherFor(java.getToolchain()).get();
        List<String> command = new ArrayList<>();
        command.add(launcher.getExecutablePath().getAsFile().getAbsolutePath());
        command.add("--enable-native-access=ALL-UNNAMED");
        command.addAll(jvmArgs.get());
        command.addAll(List.of("-cp", runtime().getAsPath(), mainClass));
        command.addAll(arguments());
        return new ProcessBuilder(command).directory(project.getRootDir());
    }
}
