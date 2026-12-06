package pro.deta.orion.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledOnOs({OS.LINUX, OS.MAC})
class DevProcessRecordTest {
    @TempDir
    Path directory;

    @Test
    void appendsMatchingStartAndStopRecordsOnce() throws Exception {
        Path journal = directory.resolve("records/processes.tsv");
        Path home = directory.resolve("home with spaces");

        Runnable stop = DevProcessRecord.started(journal, "server", home, "8000,8022");
        try {
            assertThat(Files.readAllLines(journal)).hasSize(1);
            String[] fields = Files.readString(journal).stripTrailing().split("\t", -1);
            assertThat(fields).hasSize(6);
            assertThat(fields[0]).isEqualTo("start");
            assertThat(fields[1]).isEqualTo("server");
            assertThat(fields[2]).isEqualTo(Long.toString(ProcessHandle.current().pid()));
            assertThat(fields[3]).isNotBlank();
            assertThat(fields[4]).isEqualTo("8000,8022");
            assertThat(fields[5]).isEqualTo(home.toString());
        } finally {
            stop.run();
        }

        stop.run();
        String start = Files.readAllLines(journal).getFirst();
        assertThat(Files.readAllLines(journal)).containsExactly(start, "stop" + start.substring(5));
    }
}
