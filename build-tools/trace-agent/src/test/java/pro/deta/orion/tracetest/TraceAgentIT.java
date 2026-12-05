package pro.deta.orion.tracetest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import pro.deta.orion.trace.TraceAgent;
import pro.deta.orion.trace.TraceRulesControl;
import java.util.ServiceLoader;
import java.nio.charset.StandardCharsets;
import pro.deta.orion.trace.TraceWeaver;
import pro.deta.orion.trace.Spans;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.trace.TraceOperation;

import static org.junit.jupiter.api.Assertions.*;

class TraceAgentIT {
    @Test
    void reloadsRulesForLoadedClasses(@TempDir Path directory) throws Exception {
        Path rules = directory.resolve("live.trace");
        Files.writeString(rules, "");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-javaagent:" + System.getProperty("orion.fixture.agent") + "=" + directory,
                "-Dorion.trace.rules=" + rules, "-cp", System.getProperty("java.class.path"),
                ReloadFixture.class.getName(), rules.toString())
                .redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue(), Files.readString(directory.resolve("child.log")));
        } finally {
            child.destroyForcibly();
        }
        List<String> calls = new ArrayList<>();
        for (String line : Files.readAllLines(directory.resolve("spans.tsv"))) {
            if (line.startsWith("S\t") && line.contains("ReloadFixture.operation")) {
                calls.add(line.substring(line.indexOf("ReloadFixture.operation") + "ReloadFixture.operation".length()));
            }
        }
        String journal = Files.readString(directory.resolve("spans.tsv"));
        assertTrue(journal.contains("Later.mark\tvalue=loadedAfterReload"), Files.readString(directory.resolve("child.log")));
        assertEquals(List.of("\tref=first", "\tref=second\tattempt=2", "\tref=afterFailure\tattempt=3"), calls);
    }

    public static class ReloadFixture {
        public static void main(String[] args) throws Exception {
            Path rules = Path.of(args[0]);
            String rule = ReloadFixture.class.getName() + "#operation = ";
            operation("before", 0);
            String futureRule = "\n" + ReloadFixture.class.getName() + "$Later#mark = value";
            Files.writeString(rules, rule + "ref" + futureRule);
            assertTrue(TraceAgent.reload() >= 1);
            operation("first", 1);
            Later.mark("loadedAfterReload");
            TraceRulesControl control = ServiceLoader.load(TraceRulesControl.class).findFirst().orElseThrow();
            String uploaded = rule + "*" + futureRule;
            assertEquals(1, control.uploadRules(uploaded.getBytes(StandardCharsets.UTF_8)));
            assertEquals(uploaded, Files.readString(rules));
            assertEquals(0, control.reloadRules());
            operation("second", 2);
            assertThrows(IllegalArgumentException.class, () ->
                    control.uploadRules((rule + "missing" + futureRule).getBytes(StandardCharsets.UTF_8)));
            assertEquals(uploaded, Files.readString(rules));
            operation("afterFailure", 3);
            Files.writeString(rules, "");
            assertEquals(2, TraceAgent.reload());
            operation("removed", 4);
        }

        private static void operation(String ref, int attempt) {}

        private static class Later {
            static void mark(String value) {}
        }
    }

    @Test
    void tracesOverlappingRootsAcrossPlatformAndVirtualWorkers(@TempDir Path temporary) throws Exception {
        Path output = Path.of(System.getProperty("orion.trace.testOutput", temporary.toString()));
        Files.createDirectories(output);
        Path jar = Path.of(System.getProperty("orion.fixture.agent"));
        Path woven = temporary.resolve("woven");
        Path rules = temporary.resolve("trace.rules");
        String fixture = Fixture.class.getName();
        Files.writeString(rules, fixture + "#branch = *\n" + fixture + "#late = attempt\n");
        TraceWeaver plugin = new TraceWeaver(rules.toString());
        TypeDescription type = new TypeDescription.ForLoadedType(Fixture.class);
        if (plugin.matches(type)) {
            plugin.apply(new ByteBuddy().redefine(Fixture.class), type,
                    ClassFileLocator.ForClassLoader.of(Fixture.class.getClassLoader())).make().saveIn(woven.toFile());
        } else {
            assertTrue(Fixture.class.isAnnotationPresent(TraceOperation.Woven.class));
        }
        String cp = System.getProperty("java.class.path");
        Path gate = temporary.resolve("release");
        Path journal = output.resolve("spans.tsv");
        Files.writeString(journal, "interrupted previous append");
        List<Process> children = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                String option = i == 0 ? "-javaagent:" + jar + "=" + output : "-Dorion.trace.directory=" + output;
                String path = i == 0 ? cp : woven + java.io.File.pathSeparator + cp;
                children.add(new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        option, "-Dorion.trace.rules=" + (i == 0 ? rules : temporary.resolve("absent")),
                        "-Dtrace.marker=two words\t=", "-cp", path, Fixture.class.getName(), gate.toString())
                        .redirectErrorStream(true).redirectOutput(output.resolve("jvm" + i + ".log").toFile()).start());
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (Files.readAllLines(journal).stream().filter(line -> line.contains(".branch\t")).count() < 4
                    && System.nanoTime() < deadline && children.stream().allMatch(Process::isAlive)) {
                Thread.sleep(25);
            }
            assertEquals(4, Files.readAllLines(journal).stream().filter(line -> line.contains(".branch\t")).count(),
                    Files.readString(output.resolve("jvm0.log")) + Files.readString(output.resolve("jvm1.log")));
            Files.createFile(gate);
            for (int i = 0; i < children.size(); i++) {
                Process child = children.get(i);
                assertTrue(child.waitFor(30, TimeUnit.SECONDS));
                Path log = output.resolve("jvm" + i + ".log");
                assertEquals(0, child.exitValue(), Files.readString(log));
                assertEquals(1, Files.readAllLines(log).stream()
                        .filter(("Span journal: " + journal.toAbsolutePath().normalize())::equals).count());
            }
        } finally {
            for (Process child : children) child.destroyForcibly();
        }
        Map<String, String[]> starts = new HashMap<>();
        Set<String> ended = new HashSet<>();
        Map<String, String> buffersByBranch = new HashMap<>();
        Set<String> contexts = new HashSet<>();
        int virtualLeaves = 0;
        String contents = Files.readString(journal);
        assertTrue(contents.startsWith("interrupted previous append\n"));
        assertTrue(contents.endsWith("\r\n"));
        for (String line : contents.split("\n")) {
            if (line.isEmpty() || line.equals("interrupted previous append")) continue;
            assertTrue(line.endsWith("\r"), line);
            String[] row = line.substring(0, line.length() - 1).split("\t", -1);
            String key = row[1] + "/" + row[2];
            if (row[0].equals("S")) {
                assertNull(starts.put(key, row), key);
                if (row[7].equals("JVM")) {
                    assertEquals("0", row[2]);
                    assertEquals("-", row[3]);
                    boolean foundMarker = false;
                    for (int field = 8; field < row.length; field++) {
                        String prefix = "jvm.arg." + (field - 8) + "=";
                        assertTrue(row[field].startsWith(prefix));
                        if (row[field].equals(prefix + "-Dtrace.marker%3Dtwo words%09%3D")) foundMarker = true;
                    }
                    assertTrue(foundMarker, "Missing JVM launch argument");
                    continue;
                }
                String parent = starts.get(row[1] + "/" + row[3])[7];
                if (row[7].endsWith(".scenario")) {
                    assertEquals("JVM", parent);
                    assertEquals(8, row.length);
                } else if (row[7].endsWith(".branch")) {
                    assertTrue(parent.endsWith(".scenario"));
                    assertEquals(11, row.length);
                    assertTrue(row[8].matches("platform=.+@[0-9]+"), row[8]);
                    assertTrue(row[9].matches("virtual=.+@[0-9]+"), row[9]);
                    assertEquals("remote=origin", row[10]);
                } else if (row[7].endsWith(".orphan")) {
                    assertEquals("status=done", row[8]);
                    assertEquals("JVM", parent);
                } else if (row[7].endsWith(".late")) {
                    assertTrue(parent.endsWith(".scenario"));
                    assertEquals(List.of("ref=main", "attempt=2"), List.of(row).subList(8, row.length));
                    assertTrue(ended.contains(row[1] + "/" + row[3]));
                } else {
                    assertTrue(row[7].endsWith(".leaf"));
                    assertTrue(parent.endsWith(".branch"));
                    assertEquals("ref=refs/heads/main", row[9]);
                    assertEquals("attempt=2", row[8]);
                    assertTrue(row[10].matches("buffer=byte\\[\\]@[0-9]+"), row[10]);
                    assertTrue(row[11].matches("context=.*Opaque@[0-9]+"), row[11]);
                    String buffer = buffersByBranch.putIfAbsent(row[1] + "/" + row[3], row[10]);
                    if (buffer != null) assertEquals(buffer, row[10]);
                    assertTrue(contexts.add(row[1] + "/" + row[11]), "Different instances must have distinct IDs");
                    assertEquals("label=" + "a".repeat(126) + "…", row[12]);
                    assertEquals(13, row.length);
                    if (row[6].equals("true")) virtualLeaves++;
                }
            } else {
                assertEquals("E", row[0]);
                assertTrue(ended.add(key));
                String[] start = starts.get(key);
                assertTrue(Long.parseLong(row[4]) >= Long.parseLong(start[4]));
                if (start[7].endsWith(".leaf")) {
                    assertEquals("java.lang.IllegalStateException", row[7]);
                    assertEquals("cache.hit=true", row[8]);
                } else {
                    assertEquals("", row[7]);
                }
            }
        }
        assertEquals(28, starts.size());
        assertEquals(starts.keySet(), ended);
        assertEquals(4, virtualLeaves);
    }

    public static class Opaque extends HashMap<String, String> {
        @Override
        public String toString() { throw new AssertionError("Tracing invoked toString()"); }
    }

    public static class Fixture {
        private static final CountDownLatch FINISHED = new CountDownLatch(1);
        private static final ConcurrentLinkedQueue<Future<Void>> pending = new ConcurrentLinkedQueue<>();
        private static Path gate;
        private static final CyclicBarrier OVERLAP = new CyclicBarrier(2);

        public static void main(String[] args) throws Exception {
            gate = Path.of(args[0]);
            try (ExecutorService roots = Executors.newFixedThreadPool(2);
                 ExecutorService platform = Executors.newSingleThreadExecutor();
                 ExecutorService virtual = Executors.newVirtualThreadPerTaskExecutor()) {
                Callable<Void> task = () -> {
                    new Fixture().scenario(platform, virtual);
                    orphan("done");
                    return null;
                };
                Future<Void> first = roots.submit(task);
                Future<Void> second = roots.submit(task);
                first.get();
                second.get();
                FINISHED.countDown();
                for (Future<Void> future : pending) future.get();
                platform.submit(() -> orphan("done")).get();
            }
        }

        @Test
        void scenario(ExecutorService platform, ExecutorService virtual) throws Exception {
            OVERLAP.await(5, TimeUnit.SECONDS);
            branch(platform, virtual, "origin");
            pending.add(virtual.submit(() -> {
                FINISHED.await();
                late("main", 2);
                return null;
            }));
        }

        private void branch(ExecutorService platform, ExecutorService virtual, String remote) throws Exception {
            while (!Files.exists(gate)) Thread.sleep(20);
            byte[] buffer = new byte[8];
            Runnable task = () -> assertThrows(IllegalStateException.class, () ->
                    leaf("abc123", 2, "refs/heads/main", buffer, new Opaque(), "a".repeat(126) + "😀end"));
            platform.submit(task).get();
            virtual.submit(task).get();
        }

        @TraceOperation
        private static void leaf(String oid, @TraceOperation int attempt, @TraceOperation String ref,
                @TraceOperation byte[] buffer, @TraceOperation Object context, @TraceOperation String label) {
            Spans.attribute("cache.hit", "true");
            throw new IllegalStateException();
        }

        @TraceOperation("*")
        private static void orphan(String status) {}

        @TraceOperation("ref")
        private static void late(String ref, int attempt) {}
    }
}
