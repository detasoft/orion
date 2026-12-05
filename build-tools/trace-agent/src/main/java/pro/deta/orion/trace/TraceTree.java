package pro.deta.orion.trace;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class TraceTree {
    private static final class Span {
        final String key;
        final String name;
        final long start;
        final List<Span> children = new ArrayList<>();
        Long elapsed;
        String outcome = "";

        Span(String key, String name, long start) {
            this.key = key;
            this.name = name;
            this.start = start;
        }
    }

    public static void main(String[] args) throws IOException {
        try (BufferedReader input = Files.newBufferedReader(Path.of(args[0]))) {
            if (!render(input, args[1], System.out)) {
                System.err.println("No matching spans in " + args[0]);
                System.exit(1);
            }
        }
    }

    static boolean render(BufferedReader input, String selector, PrintStream out) throws IOException {
        Map<String, Span> spans = new HashMap<>();
        List<Span> roots = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (int c; (c = input.read()) != -1;) {
            if (c != '\n') {
                line.append((char) c);
                continue;
            }
            int size = line.length();
            if (size > 0 && line.charAt(size - 1) == '\r') {
                readEvent(line.substring(0, size - 1), spans, roots);
            }
            line.setLength(0);
        }
        boolean localId = !selector.isEmpty() && selector.chars().allMatch(Character::isDigit);
        boolean found = false;
        for (Span root : roots) {
            if (print(root, selector, localId, false, 0, out)) found = true;
        }
        return found;
    }

    private static void readEvent(String line, Map<String, Span> spans, List<Span> roots) throws IOException {
        String[] fields = line.split("\t", 9);
        if (fields.length < 8) throw new IOException("Incomplete columns in a terminated trace record");
        String prefix = fields[1] + "/";
        String key = prefix + fields[2];
        long time = Long.parseLong(fields[4]);
        if (fields[0].equals("S")) {
            Span node = new Span(key, fields[7], time);
            if (spans.putIfAbsent(key, node) != null) throw new IOException("Duplicate start for " + key);
            if (fields[3].equals("-")) {
                roots.add(node);
            } else {
                Span parent = spans.get(prefix + fields[3]);
                if (parent == null) throw new IOException("Missing parent for " + key);
                parent.children.add(node);
            }
        } else if (fields[0].equals("E")) {
            Span node = spans.get(key);
            if (node == null || node.elapsed != null) throw new IOException("Unexpected end for " + key);
            node.elapsed = time - node.start;
            node.outcome = fields[7];
        } else {
            throw new IOException("Unknown trace event " + fields[0]);
        }
    }

    private static boolean print(Span node, String selector, boolean localId, boolean parentSelected,
                                 int depth, PrintStream out) {
        boolean selected = parentSelected || selector.isEmpty() || node.key.equals(selector)
                || (localId ? node.key.endsWith("/" + selector) : node.name.contains(selector));
        if (selected) {
            String elapsed = node.elapsed == null ? "open" : String.format(Locale.ROOT, "%.3f ms", node.elapsed / 1e6);
            out.printf("%s%s  %s  %s%s%n", "  ".repeat(depth), node.key, node.name, elapsed,
                    node.outcome.isEmpty() ? "" : "  " + node.outcome);
        }
        boolean found = selected;
        for (Span child : node.children) {
            if (print(child, selector, localId, selected, selected ? depth + 1 : depth, out)) found = true;
        }
        return found;
    }
}
