package pro.deta.orion.trace;

import java.io.IOException;
import java.lang.instrument.UnmodifiableClassException;

/** Administrative access to the rules file selected when the load-time agent started. */
public interface TraceRulesControl {
    int reloadRules() throws IOException, UnmodifiableClassException;
    int uploadRules(byte[] contents) throws IOException, UnmodifiableClassException;
}
