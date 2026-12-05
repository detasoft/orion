package pro.deta.orion.trace;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

final class ObjectIds {
    private static final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private static final Map<Key, Long> ids = new HashMap<>();
    private static long next;

    static synchronized long id(Object object) {
        Reference<?> expired;
        while ((expired = collected.poll()) != null) ids.remove(expired);
        Key key = new Key(object);
        try {
            return ids.computeIfAbsent(key, unused -> ++next);
        } finally {
            Reference.reachabilityFence(object);
        }
    }

    private static final class Key extends WeakReference<Object> {
        private final int hash;

        Key(Object object) {
            super(object, collected);
            hash = System.identityHashCode(object);
        }

        @Override
        public int hashCode() { return hash; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            Object object = get();
            return object != null && other instanceof Key key && key.refersTo(object);
        }
    }
}
