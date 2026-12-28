package pro.deta.orion.keymaterial;

import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.storage.BlobStorage.BlobStorageOperations;
import pro.deta.orion.storage.BlobStorageConflictException;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcModificationException;
import pro.deta.orion.util.VcResourceModified;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.util.Subscription;
import pro.deta.orion.util.VcResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PKCS12Attribute;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.security.Key;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Owns decoded material, revisions, persistence, and source-change handling without retaining serialized bytes.
 * Source notifications during a commit are deferred until its state is published. Persistence and event
 * publication do not hold the state monitor, so readers can use the last committed state during a write.
 * Failed writes invalidate this owner.
 * The addition attribute stores logical aliases, per-alias entry versions and deletion markers.
 * The content source alone supplies the whole-store revision; it is not stored in individual entries.
 */
public final class KeyMaterialRepository extends VcResource<KeyMaterialOperation> implements AutoCloseable {
    private static final String LOCAL_KEY_ID_ATTRIBUTE_OID = "1.2.840.113549.1.9.21";
    private static final String ADDITION_ATTRIBUTE_OID = "2.25.260349814076539099691640886169327826429";
    static final String DESCRIPTOR_ATTRIBUTE_OID = "2.25.260349814076539099691640886169327825428";
    private boolean writing;
    private final BlobStorage source;
    private final KeyMaterialCodec codec;
    private final KeyMaterialStorageCertificateFactory storageCertificateFactory;
    private Subscription subscription;
    private KeyStore keyStore;
    private VcRevision sourceRevision;
    private boolean sourceMissing;
    private boolean sourceChangePending;

    public KeyMaterialRepository(BlobStorage source, KeyMaterialCodec codec,
            OrionEventManager events) throws IOException, GeneralSecurityException {
        this(source, codec, events, new KeyMaterialStorageCertificateFactory());
    }

    KeyMaterialRepository(BlobStorage source, KeyMaterialCodec codec, OrionEventManager events,
            KeyMaterialStorageCertificateFactory storageCertificateFactory)
            throws IOException, GeneralSecurityException {
        super(events);
        this.source = Objects.requireNonNull(source, "source");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.storageCertificateFactory = Objects.requireNonNull(storageCertificateFactory,
                "storageCertificateFactory");
        try {
            try (BlobStorageOperations initial = source.open(new VcRevision.Latest())) {
                sourceRevision = initial.revision();
                byte[] bytes = readAvailableBytes(initial);
                try {
                    keyStore = bytes == null ? codec.create() : codec.decode(bytes);
                    sourceMissing = bytes == null;
                } finally {
                    if (bytes != null) Arrays.fill(bytes, (byte) 0);
                }
            }
            for (String physical : physicalAliases(keyStore)) entryVersion(keyStore, physical);
            subscription = events.subscribe(VcResourceModified.class, this::accept);
            try {
                reload(new VcRevision.Latest(), null);
            } catch (IOException | GeneralSecurityException | RuntimeException failure) {
                System.getLogger(KeyMaterialRepository.class.getName()).log(System.Logger.Level.WARNING,
                        "Cannot reload key material; retaining the last valid state", failure);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            if (subscription != null) subscription.close();
            codec.close();
            try {
                closeSource();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void accept(VcResourceModified event) {
        if (!source.id().equals(event.resourceId())) return;
        synchronized (this) {
            if (writing) {
                sourceChangePending = true;
                return;
            }
        }
        try {
            reload(new VcRevision.Latest(), event);
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            System.getLogger(KeyMaterialRepository.class.getName()).log(System.Logger.Level.WARNING,
                    "Cannot reload key material; retaining the last valid state", failure);
        }
    }

    record Entry(String alias, KeyStore.Entry entry, long version, boolean deleted) {}

    synchronized Optional<Entry> find(String alias) throws GeneralSecurityException {
        requireOpen();
        return find(keyStore, List.of(), alias);
    }

    /** The highest live version of the alias; empty when the alias is unknown or every version is deleted. */
    Optional<Entry> find(KeyStore snapshot, List<Entry> pending, String alias) throws GeneralSecurityException {
        requireAlias(alias);
        EntryVersion latest = versions(snapshot, pending, alias).latest();
        return latest == null ? Optional.empty() : Optional.of(entry(snapshot, latest));
    }

    synchronized Optional<Entry> find(KeyMaterialId id) throws GeneralSecurityException {
        requireOpen();
        return find(keyStore, id);
    }

    Optional<Entry> find(KeyStore snapshot, KeyMaterialId id) throws GeneralSecurityException {
        Objects.requireNonNull(id, "id");
        EntryVersion exact = versions(snapshot, id.alias()).live().get(id.version());
        return exact == null ? Optional.empty() : Optional.of(entry(snapshot, exact));
    }

    /** Returns the requested live version, failing differently for a deleted and a missing version. */
    Entry require(KeyStore snapshot, List<Entry> pending, KeyMaterialId id) throws GeneralSecurityException {
        Objects.requireNonNull(id, "id");
        Versions versions = versions(snapshot, pending, id.alias());
        EntryVersion exact = versions.live().get(id.version());
        if (exact != null) return entry(snapshot, exact);
        if (versions.highest() > 0 && versions.live().isEmpty()) {
            throw new GeneralSecurityException("Key material is deleted: " + id.alias());
        }
        if (id.version() >= 1 && id.version() <= versions.highest()) {
            throw new GeneralSecurityException("Key material is deleted: " + id);
        }
        throw new GeneralSecurityException("Key material version not found: " + id);
    }

    /** The next version number of an alias; deleted numbers are never issued again. */
    long nextVersion(KeyStore snapshot, List<Entry> pending, String alias) throws GeneralSecurityException {
        return Math.incrementExact(versions(snapshot, pending, alias).highest());
    }

    /** True once the alias has any history, even if every version is deleted. */
    boolean known(KeyStore snapshot, List<Entry> pending, String alias) throws GeneralSecurityException {
        return versions(snapshot, pending, alias).highest() > 0;
    }

    /**
     * Live versions of one alias and the highest version ever issued.
     * A deletion marker names the version it deletes and is never a version itself.
     */
    private record Versions(NavigableMap<Long, EntryVersion> live, long highest) {
        EntryVersion latest() {
            return live.isEmpty() ? null : live.lastEntry().getValue();
        }
    }

    private static Versions versions(KeyStore snapshot, String alias) throws GeneralSecurityException {
        return versions(snapshot, List.of(), alias);
    }

    /** Versions of the stored snapshot followed by additions not yet written to it. */
    private static Versions versions(KeyStore snapshot, List<Entry> pending, String alias)
            throws GeneralSecurityException {
        List<EntryVersion> all = new ArrayList<>();
        for (String physical : physicalAliases(snapshot)) all.add(entryVersion(snapshot, physical));
        for (Entry addition : pending) {
            all.add(new EntryVersion(null, addition.alias(), addition.version(), addition.deleted(),
                    addition.entry()));
        }
        NavigableMap<Long, EntryVersion> live = new TreeMap<>();
        Set<Long> deleted = new HashSet<>();
        for (EntryVersion version : all) {
            if (!version.alias().equalsIgnoreCase(alias)) continue;
            if (version.deleted()) deleted.add(version.version());
            else live.putIfAbsent(version.version(), version);
        }
        long highest = live.isEmpty() ? 0 : live.lastKey();
        for (long version : deleted) {
            if (!live.containsKey(version)) {
                throw new GeneralSecurityException(
                        "Key material deletion names no version: " + alias + ":" + version);
            }
        }
        live.keySet().removeAll(deleted);
        return new Versions(live, highest);
    }

    private Entry entry(KeyStore snapshot, EntryVersion version) throws GeneralSecurityException {
        KeyStore.Entry content = version.pending() != null
                ? version.pending() : readEntry(snapshot, version.physicalAlias());
        return new Entry(version.alias(), content, version.version(), version.deleted());
    }

    private synchronized List<Entry> entries() throws GeneralSecurityException {
        requireOpen();
        Set<String> aliases = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String physical : physicalAliases(keyStore)) aliases.add(entryVersion(keyStore, physical).alias());
        List<EntryVersion> selected = new ArrayList<>();
        for (String alias : aliases) {
            EntryVersion latest = versions(keyStore, alias).latest();
            if (latest != null) selected.add(latest);
        }
        selected.sort(java.util.Comparator.comparing(EntryVersion::alias));
        List<Entry> result = new ArrayList<>();
        for (EntryVersion version : selected) result.add(entry(keyStore, version));
        return List.copyOf(result);
    }

    KeyMaterialStorageCertificateFactory storageCertificateFactory() {
        return storageCertificateFactory;
    }

    synchronized long latestVersion(String alias) throws GeneralSecurityException {
        return find(alias).orElseThrow(
                () -> new GeneralSecurityException("Key material alias not found: " + alias)).version();
    }

    synchronized boolean containsAlias(String alias, Set<KeyMaterialPurpose> requiredPurposes)
            throws GeneralSecurityException {
        requireOpen();
        requireAlias(alias);
        Set<KeyMaterialPurpose> requested = Set.copyOf(requiredPurposes);
        Entry latest = find(alias).orElse(null);
        if (latest == null) return false;
        if (requested.isEmpty()) return true;
        String[] fields = descriptorFields(alias, latest.entry());
        try {
            return parsePurposes(fields[0]).containsAll(requested);
        } catch (IllegalArgumentException failure) {
            throw new GeneralSecurityException("Invalid key material purposes: " + alias, failure);
        }
    }

    synchronized void validateExisting(KeyMaterialId id, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm) throws GeneralSecurityException {
        requireMatches(id.alias(), read(id), purposes, algorithm);
    }

    synchronized List<KeyMaterialId> inventory() throws GeneralSecurityException {
        return describeAll().stream().map(KeyMaterialEntry::id).toList();
    }

    /** Describes every live entry of one snapshot. */
    synchronized List<KeyMaterialEntry> describeAll() throws GeneralSecurityException {
        requireOpen();
        List<KeyMaterialEntry> result = new ArrayList<>();
        for (Entry stored : entries()) result.add(describe(stored));
        return List.copyOf(result);
    }

    /** False when the version or the whole alias is absent or deleted; fails for a version never issued. */
    synchronized boolean contains(KeyMaterialId id) throws GeneralSecurityException {
        requireOpen();
        Objects.requireNonNull(id, "id");
        Versions versions = versions(keyStore, id.alias());
        if (versions.live().containsKey(id.version())) return true;
        if (versions.live().isEmpty() || id.version() >= 1 && id.version() <= versions.highest()) return false;
        throw new GeneralSecurityException("Key material version not found: " + id);
    }

    synchronized KeyMaterialEntry read(KeyMaterialId id) throws GeneralSecurityException {
        requireOpen();
        KeyMaterialEntry entry = describe(require(keyStore, List.of(), id));
        return new KeyMaterialEntry(id, entry.purposes(), entry.algorithm(), entry.content());
    }

    /** Parses the descriptor once and checks that the stored key matches it. */
    KeyMaterialEntry describe(Entry stored) throws GeneralSecurityException {
        String[] fields = descriptorFields(stored.alias(), stored.entry());
        try {
            Set<KeyMaterialPurpose> purposes = parsePurposes(fields[0]);
            KeyMaterialAlgorithm algorithm = KeyMaterialAlgorithm.valueOf(fields[1]);
            KeyMaterialEntry.validateMetadata(purposes, algorithm);
            requireMaterial(stored.alias(), purposes, algorithm);
            requireEntryType(stored.alias(), stored.entry(), purposes, algorithm);
            return new KeyMaterialEntry(new KeyMaterialId(stored.alias(), stored.version()),
                    purposes, algorithm, stored.entry());
        } catch (IllegalArgumentException failure) {
            throw new GeneralSecurityException("Invalid key material metadata: " + stored.alias(), failure);
        }
    }

    /** Checks a described entry against what a caller requires of it. */
    void requireMatches(String alias, KeyMaterialEntry entry, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm) throws GeneralSecurityException {
        requireOpen();
        requireMaterial(alias, purposes, algorithm);
        requireEntryType(alias, entry.content(), purposes, algorithm);
        if (!entry.purposes().containsAll(purposes)) throw metadataFailure(alias, "purpose");
        requireMetadataField(alias, "algorithm", algorithm.name(), entry.algorithm().name());
    }

    private static void requireEntryType(String alias, KeyStore.Entry entry, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm) throws GeneralSecurityException {
        if (purposes.contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
            if (!(entry instanceof KeyStore.TrustedCertificateEntry trusted)) {
                throw new GeneralSecurityException("Key material entry type does not match purpose");
            }
            requireAlgorithm(alias, algorithm, trusted.getTrustedCertificate().getPublicKey().getAlgorithm());
        } else if (purposes.contains(KeyMaterialPurpose.CONFIGURATION_CIPHER)) {
            if (!(entry instanceof KeyStore.SecretKeyEntry secret)) {
                throw new GeneralSecurityException("Key material entry type does not match purpose");
            }
            requireAlgorithm(alias, algorithm, secret.getSecretKey().getAlgorithm());
        } else {
            if (!(entry instanceof KeyStore.PrivateKeyEntry key)) {
                throw new GeneralSecurityException("Key material entry type does not match purpose");
            }
            requireAlgorithm(alias, algorithm, key.getPrivateKey().getAlgorithm());
        }
    }

    private static String[] descriptorFields(String alias, KeyStore.Entry entry) throws GeneralSecurityException {
        String metadata = attribute(entry.getAttributes(), DESCRIPTOR_ATTRIBUTE_OID);
        if (metadata == null) throw new GeneralSecurityException("Typed key material metadata is missing: " + alias);
        String[] fields = metadata.split(";", -1);
        if (fields.length != 2) throw metadataFailure(alias, "format");
        return fields;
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

    private static void requireMetadataField(
            String alias,
            String field,
            String expected,
            String actual) throws GeneralSecurityException {
        if (!expected.equals(actual)) {
            throw metadataFailure(alias, field);
        }
    }

    private static GeneralSecurityException metadataFailure(String alias, String field) {
        return new GeneralSecurityException("Key material " + field + " does not match alias: " + alias);
    }

    static void requireAlgorithm(String alias, KeyMaterialAlgorithm algorithm, String actual)
            throws GeneralSecurityException {
        if (!algorithm.acceptsKeyAlgorithm(actual)) {
            throw new GeneralSecurityException(
                    "Key material algorithm does not match alias " + alias
                            + ": expected " + algorithm.keyAlgorithm() + ", found " + actual);
        }
    }

    static void requireMaterial(String alias, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm) {
        requireAlias(alias);
        KeyMaterialEntry.validateMetadata(purposes, algorithm);
    }

    void append(KeyStore target, Entry addition) throws GeneralSecurityException {
        String alias = addition.alias().toLowerCase(Locale.ROOT);
        String physical = target.containsAlias(alias)
                ? "__orion_kms_" + HexFormat.of().formatHex(alias.getBytes(StandardCharsets.UTF_8))
                        + (addition.deleted() ? "_d" : "_v") + addition.version()
                : alias;
        if (target.containsAlias(physical)) {
            throw new GeneralSecurityException("Key material version already exists: " + alias);
        }
        Set<KeyStore.Entry.Attribute> attributes = new HashSet<>();
        for (KeyStore.Entry.Attribute existing : addition.entry().getAttributes()) {
            if (!ADDITION_ATTRIBUTE_OID.equals(existing.getName())) attributes.add(existing);
        }
        String metadata = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(alias.getBytes(StandardCharsets.UTF_8))
                + ";" + addition.version() + ";" + addition.deleted();
        attributes.add(new PKCS12Attribute(ADDITION_ATTRIBUTE_OID, metadata));
        KeyStore.Entry entry = withAttributes(addition.entry(), attributes);
        char[] password = codec.password();
        try {
            KeyStore.ProtectionParameter protection = entry instanceof KeyStore.TrustedCertificateEntry
                    ? null : new KeyStore.PasswordProtection(password);
            target.setEntry(physical, entry, protection);
        } finally {
            clear(password);
        }
    }

    static KeyStore.Entry withAttributes(KeyStore.Entry entry, Set<KeyStore.Entry.Attribute> attributes)
            throws GeneralSecurityException {
        return switch (entry) {
            case KeyStore.PrivateKeyEntry key -> new KeyStore.PrivateKeyEntry(
                    key.getPrivateKey(), key.getCertificateChain(), attributes);
            case KeyStore.SecretKeyEntry secret -> new KeyStore.SecretKeyEntry(secret.getSecretKey(),
                    attributes);
            case KeyStore.TrustedCertificateEntry trusted -> new KeyStore.TrustedCertificateEntry(
                    trusted.getTrustedCertificate(), attributes);
            default -> throw new GeneralSecurityException("Unknown key material entry type");
        };
    }

    private static List<String> physicalAliases(KeyStore source) throws GeneralSecurityException {
        List<String> aliases = new ArrayList<>();
        source.aliases().asIterator().forEachRemaining(aliases::add);
        return aliases;
    }

    private static EntryVersion entryVersion(KeyStore source, String physical) throws GeneralSecurityException {
        String metadata = attribute(source.getAttributes(physical), ADDITION_ATTRIBUTE_OID);
        if (metadata == null) return new EntryVersion(physical, physical, 1, false, null);
        try {
            String[] fields = metadata.split(";", -1);
            if (fields.length != 3 || (!fields[2].equals("true") && !fields[2].equals("false"))) {
                throw new IllegalArgumentException();
            }
            String alias = new String(Base64.getUrlDecoder().decode(fields[0]), StandardCharsets.UTF_8);
            long entryVersion = Long.parseLong(fields[1]);
            if (alias.isBlank() || entryVersion < 1) throw new IllegalArgumentException();
            return new EntryVersion(physical, alias, entryVersion, Boolean.parseBoolean(fields[2]), null);
        } catch (IllegalArgumentException failure) {
            throw new GeneralSecurityException("Invalid key material addition: " + physical, failure);
        }
    }

    private static String attribute(Set<KeyStore.Entry.Attribute> attributes, String oid) {
        for (KeyStore.Entry.Attribute attribute : attributes) {
            if (oid.equals(attribute.getName())) return attribute.getValue();
        }
        return null;
    }

    /** A stored entry has a physical alias; an addition not yet stored carries its content instead. */
    private record EntryVersion(String physicalAlias, String alias, long version, boolean deleted,
            KeyStore.Entry pending) {}

    public synchronized String revision() {
        requireOpen();
        return sourceRevision instanceof VcRevision.Stored stored ? stored.value() : null;
    }

    @Override
    protected KeyMaterialOperation createOperation(VcRevision.ReadTarget target) {
        byte[] bytes = null;
        try {
            synchronized (this) {
                requireOpen();
                if (isAccepted(target)) return new KeyMaterialOperation(this, sourceRevision, keyStore);
            }
            try (BlobStorageOperations operation = source.open(target)) {
                bytes = readAvailableBytes(operation);
                KeyStore snapshot = bytes == null ? codec.create() : codec.decode(bytes);
                return new KeyMaterialOperation(this, operation.revision(), snapshot);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot decode key material", failure);
        } finally {
            if (bytes != null) Arrays.fill(bytes, (byte) 0);
        }
    }

    /** Starts the store when the accepted revision has no file; a file without keys is not missing. */
    public synchronized Optional<KeyMaterialOperation> openIfMissing()
            throws IOException, GeneralSecurityException {
        requireOpen();
        if (!sourceMissing) return Optional.empty();
        return Optional.of(new KeyMaterialOperation(this, sourceRevision, keyStore));
    }

    /** Latest and the accepted revision read the accepted store; it is replaced, never changed in place. */
    private boolean isAccepted(VcRevision.ReadTarget target) {
        return target instanceof VcRevision.Latest || sourceRevision.equals(target);
    }

    /** Appends the additions to the accepted store when it is still at the base revision, then saves it. */
    VcRevision.Stored commit(VcRevision base, List<Entry> additions, VcChangeDescription description)
            throws IOException {
        try {
            Set<String> resources = new HashSet<>();
            VcRevision.Stored committed = applyState(base, additions, description, resources);
            if (!resources.isEmpty()) publishChanged(resources, null);
            return committed;
        } finally {
            processPendingSourceChange();
        }
    }

    private void processPendingSourceChange() {
        synchronized (this) {
            if (keyStore == null) {
                sourceChangePending = false;
                return;
            }
            if (writing || !sourceChangePending) return;
            sourceChangePending = false;
        }
        try {
            reload(new VcRevision.Latest(), null);
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            System.getLogger(KeyMaterialRepository.class.getName()).log(System.Logger.Level.WARNING,
                    "Cannot refresh material source after save; retaining the committed state", failure);
        }
    }

    private VcRevision.Stored applyState(VcRevision expectedRevision, List<Entry> additions,
            VcChangeDescription description, Set<String> resources) throws IOException {
        Set<String> changedAliases = new HashSet<>();
        for (Entry addition : additions) changedAliases.add(addition.alias());
        synchronized (this) {
            writing = true;
        }
        try {
            byte[] serialized;
            KeyStore publication;
            synchronized (this) {
                requireOpen();
                if (!Objects.equals(sourceRevision, expectedRevision)) {
                    throw new BlobStorageConflictException("Key material changed before apply");
                }
                if (changedAliases.isEmpty() && expectedRevision instanceof VcRevision.Stored stored) {
                    return stored;
                }
                try {
                    byte[] accepted = codec.encode(keyStore);
                    KeyStore snapshot;
                    try {
                        snapshot = codec.decode(accepted);
                    } finally {
                        Arrays.fill(accepted, (byte) 0);
                    }
                    for (Entry addition : additions) append(snapshot, addition);
                    serialized = codec.encode(snapshot);
                    try {
                        publication = codec.decode(serialized);
                    } catch (IOException | GeneralSecurityException | RuntimeException failure) {
                        Arrays.fill(serialized, (byte) 0);
                        throw failure;
                    }
                } catch (GeneralSecurityException failure) {
                    close();
                    throw new IOException("Cannot prepare key material", failure);
                } catch (IOException | RuntimeException failure) {
                    close();
                    throw failure;
                }
            }
            try {
                VcRevision.Stored saved;
                try (BlobStorageOperations operation = openForWrite(expectedRevision)) {
                    operation.write(serialized);
                    saved = operation.commit(description);
                } catch (VcModificationException conflict) {
                    throw new BlobStorageConflictException("Key material changed before apply", conflict);
                } catch (UncheckedIOException failure) {
                    throw failure.getCause();
                } finally {
                    Arrays.fill(serialized, (byte) 0);
                }
                synchronized (this) {
                    requireOpen();
                    if (Objects.equals(sourceRevision, expectedRevision)) {
                        keyStore = publication;
                        resources.addAll(changedAliases);
                        sourceRevision = saved;
                        sourceMissing = false;
                    } else {
                        for (String physical : physicalAliases(publication)) {
                            if (!keyStore.containsAlias(physical)
                                    || !sameEntry(readEntry(keyStore, physical), readEntry(publication,
                                            physical))) {
                                throw new GeneralSecurityException("Reloaded material does not contain saved history");
                            }
                        }
                    }
                }
                return saved;
            } catch (BlobStorageConflictException conflict) {
                throw conflict;
            } catch (GeneralSecurityException failure) {
                close();
                throw new IOException("Cannot save key material", failure);
            } catch (IOException | RuntimeException failure) {
                close();
                throw failure;
            }
        } finally {
            synchronized (this) {
                writing = false;
            }
        }
    }

    /** A local file replaced or removed since the base revision cannot be reopened; that is a conflict too. */
    private BlobStorageOperations openForWrite(VcRevision base) throws BlobStorageConflictException {
        VcRevision.ReadTarget target = switch (base) {
            case VcRevision.Stored stored -> stored;
            case VcRevision.Absent absent -> absent;
        };
        try {
            return source.open(target);
        } catch (IllegalArgumentException unavailable) {
            throw new BlobStorageConflictException("Key material changed before apply", unavailable);
        } catch (UncheckedIOException failure) {
            if (!(failure.getCause() instanceof NoSuchFileException)) throw failure;
            throw new BlobStorageConflictException("Key material changed before apply", failure);
        }
    }

    public void reload(String requestedRevision) throws IOException, GeneralSecurityException {
        synchronized (this) {
            requireOpen();
            Objects.requireNonNull(requestedRevision, "revision");
            if (Objects.equals(sourceRevision, new VcRevision.Stored(requestedRevision))) return;
        }
        reload(new VcRevision.Stored(requestedRevision), null);
    }

    private void reload(VcRevision.ReadTarget revision, VcResourceModified parent)
            throws IOException, GeneralSecurityException {
        Set<String> resources;
        try (BlobStorageOperations operation = source.open(revision)) {
            resources = reloadState(operation);
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        if (!resources.isEmpty()) publishChanged(resources, parent);
    }

    private synchronized Set<String> reloadState(BlobStorageOperations content)
            throws IOException, GeneralSecurityException {
        KeyStore incoming;
        byte[] bytes = readAvailableBytes(content);
        boolean missing = bytes == null;
        try {
            requireOpen();
            if (Objects.equals(sourceRevision, content.revision())) return Set.of();
            incoming = bytes == null ? codec.create() : codec.decode(bytes);
        } finally {
            if (bytes != null) Arrays.fill(bytes, (byte) 0);
        }
        for (String physical : physicalAliases(keyStore)) {
            if (!incoming.containsAlias(physical)
                    || !sameEntry(readEntry(keyStore, physical), readEntry(incoming, physical))) {
                throw new GeneralSecurityException("Key material history was replaced or removed: " + physical);
            }
        }
        Set<String> resources = new HashSet<>();
        Set<String> entryVersions = new HashSet<>();
        for (String physical : physicalAliases(incoming)) {
            EntryVersion entry = entryVersion(incoming, physical);
            if (!entryVersions.add(entry.alias() + ":" + entry.version() + ":" + entry.deleted())) {
                throw new GeneralSecurityException("Duplicate key material version: " + entry.alias());
            }
            if (keyStore.containsAlias(physical)) continue;
            if (!entry.deleted() && entry.version() <= versions(keyStore, entry.alias()).highest()) {
                throw new GeneralSecurityException("Key material revision does not extend active history");
            }
            readEntry(incoming, physical);
            resources.add(entry.alias());
        }
        for (String alias : resources) versions(incoming, alias);
        keyStore = incoming;
        sourceRevision = content.revision();
        sourceMissing = missing;
        return Set.copyOf(resources);
    }

    private byte[] readAvailableBytes(BlobStorageOperations operation) {
        try {
            return operation.readContent();
        } catch (UncheckedIOException failure) {
            if (failure.getCause() instanceof FileNotFoundException) return null;
            throw failure;
        }
    }

    private void closeSource() {
        if (source instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("Cannot close key material source", failure);
            }
        }
    }

    private KeyStore.Entry readEntry(KeyStore source, String physical) throws GeneralSecurityException {
        char[] password = codec.password();
        try {
            boolean trusted = source.entryInstanceOf(physical, KeyStore.TrustedCertificateEntry.class);
            KeyStore.ProtectionParameter protection = trusted ? null : new KeyStore.PasswordProtection(password);
            return source.getEntry(physical, protection);
        } finally {
            clear(password);
        }
    }

    private static boolean sameEntry(KeyStore.Entry first, KeyStore.Entry second) {
        if (!stableAttributes(first).equals(stableAttributes(second))) return false;
        return switch (first) {
            case KeyStore.PrivateKeyEntry key -> second instanceof KeyStore.PrivateKeyEntry other
                    && sameKey(key.getPrivateKey(), other.getPrivateKey())
                    && Arrays.equals(key.getCertificateChain(), other.getCertificateChain());
            case KeyStore.SecretKeyEntry key -> second instanceof KeyStore.SecretKeyEntry other
                    && sameKey(key.getSecretKey(), other.getSecretKey());
            case KeyStore.TrustedCertificateEntry trusted -> second instanceof KeyStore.TrustedCertificateEntry other
                    && trusted.getTrustedCertificate().equals(other.getTrustedCertificate());
            default -> false;
        };
    }

    private static Set<KeyStore.Entry.Attribute> stableAttributes(KeyStore.Entry entry) {
        Set<KeyStore.Entry.Attribute> attributes = new HashSet<>();
        for (KeyStore.Entry.Attribute attribute : entry.getAttributes()) {
            if (!LOCAL_KEY_ID_ATTRIBUTE_OID.equals(attribute.getName())) attributes.add(attribute);
        }
        return attributes;
    }

    private static boolean sameKey(Key first, Key second) {
        byte[] firstEncoded = first.getEncoded();
        byte[] secondEncoded = second.getEncoded();
        try {
            return firstEncoded != null && secondEncoded != null
                    && MessageDigest.isEqual(firstEncoded, secondEncoded);
        } finally {
            if (firstEncoded != null) Arrays.fill(firstEncoded, (byte) 0);
            if (secondEncoded != null) Arrays.fill(secondEncoded, (byte) 0);
        }
    }

    private void publishChanged(Set<String> resources, VcResourceModified parent) {
        try {
            KeyMaterialChanged change = new KeyMaterialChanged(Set.copyOf(resources));
            if (parent != null) parent.publish(change);
            else if (events.isRunning()) events.publish(source.id(), change);
        } catch (RuntimeException failure) {
            System.getLogger(KeyMaterialRepository.class.getName()).log(System.Logger.Level.WARNING,
                    "Could not publish key material change event", failure);
        }
    }

    private static void requireAlias(String alias) {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("Key material alias must not be empty");
        }
    }

    private static void clear(char[] value) {
        Arrays.fill(value, '\0');
    }

    synchronized void requireOpen() {
        if (keyStore == null) {
            throw new IllegalStateException("Key material store is closed");
        }
    }

    @Override
    public synchronized void close() {
        if (keyStore == null) return;
        keyStore = null;
        try {
            subscription.close();
        } finally {
            try {
                codec.close();
            } finally {
                closeSource();
            }
        }
    }
}
