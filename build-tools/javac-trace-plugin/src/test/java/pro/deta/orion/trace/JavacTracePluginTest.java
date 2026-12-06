package pro.deta.orion.trace;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavacTracePluginTest {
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

    private String compileAndRun(Path source, Path dependencies, Path rules, String name) throws Exception {
        Path classes = Files.createDirectories(temporary.resolve("fresh classes").resolve(name));
        Path journal = temporary.resolve(name);
        String pluginClasspath = System.getProperty("orion.javac.plugin.testClasspath",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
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
