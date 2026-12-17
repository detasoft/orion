package pro.deta.orion.trace;

import com.sun.source.util.JavacTask;
import com.sun.source.util.Plugin;
import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavacTracePluginTest {
    private final String pluginClasspath = System.getProperty("orion.javac.plugin.testClasspath",
            System.getProperty("java.class.path"));

    @TempDir
    Path temporary;

    @Test
    void compilesWithoutAnAgentAndAppliesChangedRules() throws Exception {
        Path parent = temporary.resolve("Parent.java");
        Files.writeString(parent, "package fixture; public class Parent {}");
        Path dependencies = Files.createDirectory(temporary.resolve("compile dependencies"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", dependencies.toString(), parent.toString()));

        Path source = temporary.resolve("Main.java");
        Files.writeString(source, """
                package fixture;
                public class Main extends Parent {
                    public static void main(String[] args) {
                        run("left", "right");
                    }
                    static void run(String first, String second) {}
                }
                """);
        Path rules = temporary.resolve("trace rules.txt");
        Files.writeString(rules, "fixture.Main#run = first\n");
        String initial = compileAndRun(source, dependencies, rules, "initial");
        assertTrue(initial.contains("fixture.Main.run\tfirst=left"), initial);
        assertFalse(initial.contains("second=right"), initial);

        Files.writeString(rules, "fixture.Main#run = second\n");
        String changed = compileAndRun(source, dependencies, rules, "changed");
        assertTrue(changed.contains("fixture.Main.run\tsecond=right"), changed);
        assertFalse(changed.contains("first=left"), changed);
    }

    @Test
    void closingCompilerLeavesOtherAgentJarReadersOpen() throws Exception {
        String[] paths = pluginClasspath.split(File.pathSeparator);
        URL[] urls = new URL[paths.length];
        for (int i = 0; i < paths.length; i++) urls[i] = Path.of(paths[i]).toUri().toURL();
        Path source = Files.writeString(temporary.resolve("Sample.java"),
                "package pro.deta.orion; class Sample {}");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        String advice = "pro/deta/orion/trace/TraceWeaver$AttributedEntry.class";
        try (URLClassLoader peer = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
             InputStream input = peer.getResourceAsStream(advice)) {
            assertTrue(input.read() >= 0);
            try (URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
                 StandardJavaFileManager files = compiler.getStandardFileManager(null, null, null)) {
                JavacTask task = (JavacTask) compiler.getTask(null, files, null,
                        List.of("-d", temporary.toString()), null, files.getJavaFileObjects(source));
                Plugin plugin = ServiceLoader.load(Plugin.class, loader).findFirst().orElseThrow();
                plugin.init(task, temporary.toUri().toString(), "-");
                assertTrue(task.call());
            }
            assertTrue(input.readAllBytes().length > 0);
        }
    }

    private String compileAndRun(Path source, Path dependencies, Path rules, String name) throws Exception {
        Path classes = Files.createDirectories(temporary.resolve("fresh classes").resolve(name));
        Path journal = temporary.resolve(name);
        String plugin = "-Xplugin:OrionTrace " + classes.toUri() + " " + rules.toUri()
                + " " + dependencies.toUri();
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-parameters",
                "-classpath", dependencies.toString(), "-processorpath", pluginClasspath,
                "-d", classes.toString(), plugin, source.toString()));
        String runtimeClasspath = classes + File.pathSeparator + dependencies + File.pathSeparator + pluginClasspath;
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dorion.trace.directory=" + journal, "-cp", runtimeClasspath, "fixture.Main")
                .redirectErrorStream(true)
                .start();
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, child.waitFor(), output);
        return Files.readString(journal.resolve("spans.tsv"));
    }
}
