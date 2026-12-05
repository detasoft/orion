package pro.deta.orion.trace;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TraceTreeTest {
    @Test
    void selectsOneJvmAndKeepsLateChildrenAndOpenSpans() throws Exception {
        String journal = "interrupted append\nS\ta\t0\t-\t0\t1\tfalse\tJVM\r\n"
                + "S\tb\t0\t-\t0\t1\tfalse\tJVM\r\nS\ta\t1\t0\t1000\t1\tfalse\tread\r\n"
                + "E\ta\t1\t-\t2001000\t1\tfalse\t\r\nS\ta\t2\t1\t3000000\t2\ttrue\tchild\r\n"
                + "E\ta\t2\t-\t4000000\t2\ttrue\t";
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(result, true, StandardCharsets.UTF_8)) {
            assertTrue(TraceTree.render(new BufferedReader(new StringReader(journal)), "a/1", out));
            assertFalse(TraceTree.render(new BufferedReader(new StringReader(journal)), "missing", out));
        }
        assertEquals("a/1  read  2.000 ms\n  a/2  child  open\n",
                result.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }
}
