package pro.deta.orion.keymaterial;

import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PKCS12Attribute;
import java.util.EnumSet;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * The descriptor attribute of one entry: {@code purposes;algorithm} followed by zero or more
 * {@code name=value} generation parameters. Parameters this version does not know are kept as read.
 */
record KeyMaterialDescriptor(Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
        Map<String, String> parameters) {
    static final String SIZE = "size";

    KeyMaterialDescriptor {
        purposes = Set.copyOf(purposes);
        parameters = new TreeMap<>(parameters);
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            requireToken(parameter.getKey());
            requireToken(parameter.getValue());
        }
    }

    static KeyMaterialDescriptor of(KeySpec spec) {
        return new KeyMaterialDescriptor(spec.purposes(), spec.algorithm(),
                Map.of(SIZE, Integer.toString(spec.size())));
    }

    /** Material imported here, or stored before parameters were recorded: its generation is unknown. */
    static KeyMaterialDescriptor imported(Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm) {
        return new KeyMaterialDescriptor(purposes, algorithm, Map.of());
    }

    static KeyMaterialDescriptor read(String alias, KeyStore.Entry entry) throws GeneralSecurityException {
        String value = null;
        for (KeyStore.Entry.Attribute attribute : entry.getAttributes()) {
            if (KeyMaterialRepository.DESCRIPTOR_ATTRIBUTE_OID.equals(attribute.getName())) {
                value = attribute.getValue();
            }
        }
        if (value == null) {
            throw new GeneralSecurityException("Typed key material metadata is missing: " + alias);
        }
        String[] fields = value.split(";", -1);
        if (fields.length < 2) {
            throw new GeneralSecurityException("Key material format does not match alias: " + alias);
        }
        try {
            Map<String, String> parameters = new TreeMap<>();
            for (int index = 2; index < fields.length; index++) {
                int separator = fields[index].indexOf('=');
                if (separator < 0) throw new IllegalArgumentException("Key material parameter has no value");
                String name = fields[index].substring(0, separator);
                if (parameters.put(name, fields[index].substring(separator + 1)) != null) {
                    throw new IllegalArgumentException("Duplicate key material parameter: " + name);
                }
            }
            return new KeyMaterialDescriptor(parsePurposes(fields[0]), KeyMaterialAlgorithm.valueOf(fields[1]),
                    parameters);
        } catch (IllegalArgumentException failure) {
            throw new GeneralSecurityException("Invalid key material metadata: " + alias, failure);
        }
    }

    String formatPurposes() {
        StringJoiner encoded = new StringJoiner(",");
        for (KeyMaterialPurpose purpose : KeyMaterialPurpose.values()) {
            if (purposes.contains(purpose)) encoded.add(purpose.name());
        }
        return encoded.toString();
    }

    KeyStore.Entry.Attribute attribute() {
        StringBuilder value = new StringBuilder(formatPurposes()).append(';').append(algorithm.name());
        parameters.forEach((name, parameter) -> value.append(';').append(name).append('=').append(parameter));
        return new PKCS12Attribute(KeyMaterialRepository.DESCRIPTOR_ATTRIBUTE_OID, value.toString());
    }

    /**
     * The requested size, empty when this version was not generated with a recorded size.
     * Fails naming a parameter this version cannot repeat, so a new version never silently drops it.
     */
    OptionalInt size() {
        for (String name : parameters.keySet()) {
            if (!SIZE.equals(name)) {
                throw new IllegalArgumentException("Unsupported generation parameter: " + name);
            }
        }
        String size = parameters.get(SIZE);
        return size == null ? OptionalInt.empty() : OptionalInt.of(Integer.parseInt(size));
    }

    /** The spec that generated this version, with the size replaced when one is given. */
    KeySpec spec(OptionalInt size) {
        OptionalInt stored = size();
        OptionalInt selected = size.isPresent() ? size : stored;
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("Generation parameter size is unknown, pass it explicitly");
        }
        return new KeySpec(purposes, algorithm, selected.getAsInt());
    }

    private static Set<KeyMaterialPurpose> parsePurposes(String encoded) {
        EnumSet<KeyMaterialPurpose> purposes = EnumSet.noneOf(KeyMaterialPurpose.class);
        for (String value : encoded.split(",", -1)) {
            if (!purposes.add(KeyMaterialPurpose.valueOf(value))) {
                throw new IllegalArgumentException("Duplicate key material purpose");
            }
        }
        return purposes;
    }

    private static void requireToken(String value) {
        if (value.isEmpty() || value.indexOf(';') >= 0 || value.indexOf('=') >= 0) {
            throw new IllegalArgumentException("Invalid key material parameter: " + value);
        }
    }
}
