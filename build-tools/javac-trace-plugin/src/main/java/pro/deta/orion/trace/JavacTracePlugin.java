package pro.deta.orion.trace;

import com.sun.source.util.JavacTask;
import com.sun.source.util.Plugin;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import net.bytebuddy.build.Plugin.Engine;
import net.bytebuddy.build.Plugin.Factory;
import net.bytebuddy.dynamic.ClassFileLocator;

public final class JavacTracePlugin implements Plugin {
    @Override
    public String getName() {
        return "OrionTrace";
    }

    @Override
    public void init(JavacTask task, String... arguments) {
        if (arguments.length < 2) {
            throw new IllegalArgumentException("OrionTrace requires an output directory URI, a rules URI or -, "
                    + "and any compile classpath URIs");
        }
        File output = Path.of(URI.create(arguments[0])).toFile();
        String rules = arguments[1].equals("-") ? "" : Path.of(URI.create(arguments[1])).toString();

        task.addTaskListener(new TaskListener() {
            private boolean generated;

            @Override
            public void finished(TaskEvent event) {
                if (event.getKind() == TaskEvent.Kind.GENERATE) {
                    generated = true;
                }
                if (generated && event.getKind() == TaskEvent.Kind.COMPILATION) {
                    weave(output, rules, arguments);
                }
            }
        });
    }

    private static void weave(File output, String rules, String[] arguments) {
        try {
            URL[] classpath = new URL[arguments.length - 2];
            for (int index = 0; index < classpath.length; index++) {
                classpath[index] = URI.create(arguments[index + 2]).toURL();
            }
            try (URLClassLoader loader = new URLClassLoader(classpath, ClassLoader.getPlatformClassLoader())) {
                new Engine.Default()
                        .with(Engine.TypeStrategy.Default.REDEFINE)
                        .with(Engine.PoolStrategy.Default.EXTENDED)
                        .with(ClassFileLocator.ForClassLoader.of(loader))
                        .apply(new Engine.Source.ForFolder(output), new Engine.Target.ForFolder(output),
                                List.of(new Factory.Simple(new TraceWeaver(rules))));
            }
        } catch (IOException error) {
            throw new UncheckedIOException("Could not weave trace classes in " + output, error);
        }
    }
}
