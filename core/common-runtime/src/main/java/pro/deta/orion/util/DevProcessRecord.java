package pro.deta.orion.util;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
public final class DevProcessRecord {
    private DevProcessRecord() {
    }

    public static Runnable started(String service, Path home, String ports) {
        String location = System.getenv("ORION_DEV_PROCESS_LOG");
        if (location == null || location.isBlank()) return () -> {};
        return started(Path.of(location).toAbsolutePath(), service, home, ports);
    }

    static Runnable started(Path journal, String service, Path home, String ports) {
        try {
            long pid = ProcessHandle.current().pid();
            ProcessBuilder command = new ProcessBuilder("ps", "-p", Long.toString(pid), "-o", "lstart=");
            command.environment().put("LC_ALL", "C");
            command.environment().put("TZ", "UTC");
            Process ps = command.start();
            String started;
            try (InputStream stdout = ps.getInputStream()) {
                started = new String(stdout.readNBytes(128), StandardCharsets.US_ASCII).strip().replaceAll(" +", " ");
            }
            if (ps.waitFor() != 0 || started.isBlank()) throw new IOException("Cannot read process start time");
            String directory = home.toAbsolutePath().normalize().toString();
            if (directory.indexOf('\t') >= 0 || directory.indexOf('\n') >= 0 || directory.indexOf('\r') >= 0) {
                throw new IOException("Development process directory contains a line separator");
            }
            Files.createDirectories(journal.getParent());
            String record = String.join("\t", service, Long.toString(pid), started, ports, directory) + "\n";
            append(journal, "start\t" + record);
            AtomicBoolean recorded = new AtomicBoolean();
            Runnable stop = () -> {
                if (!recorded.compareAndSet(false, true)) return;
                try {
                    append(journal, "stop\t" + record);
                } catch (IOException failure) {
                    log.warn("Cannot record {} shutdown", service, failure);
                }
            };
            Thread hook = new Thread(stop, "orion-dev-process-record");
            Runtime.getRuntime().addShutdownHook(hook);
            return () -> {
                stop.run();
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException shuttingDown) {
                    // The stop entry is already recorded.
                }
            };
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while recording {} startup", service, failure);
        } catch (IOException failure) {
            log.warn("Cannot record {} startup", service, failure);
        }
        return () -> {};
    }

    private static void append(Path journal, String line) throws IOException {
        Files.writeString(journal, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
