package pro.deta.orion.trace;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TraceArgumentTest {
    @TraceOperation
    private static void publish(@TraceOperation List<?> updates) {}

    @Test
    void formatsTraceableElementsAndHandlesSharedAndCyclicCollections() throws Exception {
        Method method = TraceArgumentTest.class.getDeclaredMethod("publish", List.class);
        Traceable ref = () -> "refs/heads/main";
        List<?> batch = List.of(ref, "a=b");
        List<Object> updates = new ArrayList<>();
        updates.add(batch);
        updates.add(batch);
        updates.add(updates);
        updates.add(null);
        assertEquals("\tupdates=[[refs/heads/main, a%3Db], [refs/heads/main, a%3Db], (this Collection), null]",
                Spans.inputAttributes(method, new Object[]{updates}, ""));
        assertEquals("\tupdates=[]", Spans.inputAttributes(method, new Object[]{List.of()}, ""));
    }
}
