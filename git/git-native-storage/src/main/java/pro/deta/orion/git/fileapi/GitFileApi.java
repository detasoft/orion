package pro.deta.orion.git.fileapi;

import pro.deta.orion.util.CheckedFunction;
import pro.deta.orion.util.VcRevision;

import java.util.Objects;

/**
 * Opens an independent file operation per call. Stored pins an exact ID, Absent starts empty,
 * and Latest resolves HEAD through the index at open time without binding the result to a ref.
 */
public interface GitFileApi {
    GitFileAccess openFiles(VcRevision.ReadTarget target);

    default <T, E extends Exception> T readFiles(VcRevision.ReadTarget target,
            CheckedFunction<? super GitFileAccess, ? extends T, E> action) throws E {
        Objects.requireNonNull(action, "action");
        try (GitFileAccess files = openFiles(target)) {
            return action.apply(files);
        }
    }
}
