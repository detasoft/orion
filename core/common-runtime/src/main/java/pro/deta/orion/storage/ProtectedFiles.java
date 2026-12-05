package pro.deta.orion.storage;

import com.sun.security.auth.module.NTSystem;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Protected local file operations. Temporary objects are created with explicit owner-only permissions.
 * ACL-based temporary storage requires a parent that grants no access to other principals, including
 * inherited grants; unsupported or permissive locations fail closed. Callers own temporary cleanup.
 */
public final class ProtectedFiles {
    private static final Set<PosixFilePermission> OWNER_FILE_PERMISSIONS =
            PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> OWNER_DIRECTORY_PERMISSIONS =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> NON_OWNER_PERMISSIONS = EnumSet.of(
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_WRITE,
            PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_WRITE,
            PosixFilePermission.OTHERS_EXECUTE);
    private static final Set<PosixFilePermission> NON_OWNER_WRITE_PERMISSIONS = EnumSet.of(
            PosixFilePermission.GROUP_WRITE,
            PosixFilePermission.OTHERS_WRITE);

    private ProtectedFiles() {
    }

    public static Path createTempDirectory(String prefix) throws IOException {
        return createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), prefix);
    }

    public static Path createTempDirectory(Path parent, String prefix) throws IOException {
        return createTemporary(parent, prefix, null, true);
    }

    public static Path createTempFile(String prefix, String suffix) throws IOException {
        return createTempFile(Path.of(System.getProperty("java.io.tmpdir")), prefix, suffix);
    }

    public static Path createTempFile(Path parent, String prefix, String suffix) throws IOException {
        return createTemporary(parent, prefix, suffix, false);
    }

    private static Path createTemporary(Path parent, String prefix, String suffix, boolean directory)
            throws IOException {
        Path location = parent.toRealPath();
        FileStore store = Files.getFileStore(location);
        FileAttribute<?> permissions;
        UserPrincipal owner = null;
        if (store.supportsFileAttributeView(PosixFileAttributeView.class)) {
            permissions = PosixFilePermissions.asFileAttribute(
                    directory ? OWNER_DIRECTORY_PERMISSIONS : OWNER_FILE_PERMISSIONS);
        } else if (store.supportsFileAttributeView(AclFileAttributeView.class)
                && System.getProperty("os.name").startsWith("Windows")) {
            NTSystem identity = new NTSystem();
            String domain = identity.getDomain();
            String account = domain == null || domain.isBlank()
                    ? identity.getName() : domain + "\\" + identity.getName();
            owner = location.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
            validateTemporaryAcl(location, owner);
            AclEntry.Builder access = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (directory) {
                access.setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT);
            }
            List<AclEntry> acl = List.of(access.build());
            permissions = new FileAttribute<List<AclEntry>>() {
                @Override
                public String name() { return "acl:acl"; }

                @Override
                public List<AclEntry> value() { return acl; }
            };
        } else {
            throw new IOException("File system cannot enforce private temporary storage: " + location);
        }
        Path created;
        try {
            created = directory ? Files.createTempDirectory(location, prefix, permissions)
                    : Files.createTempFile(location, prefix, suffix, permissions);
        } catch (UnsupportedOperationException failure) {
            throw new IOException("File system cannot atomically create private temporary storage: " + location,
                    failure);
        }
        try {
            if (owner != null) {
                validateTemporaryAcl(created, owner);
            }
            return created;
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.delete(created);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void validateTemporaryAcl(Path path, UserPrincipal owner) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(
                path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("File system cannot inspect private temporary storage: " + path);
        }
        if (!view.getOwner().equals(owner)) {
            throw new IOException("Private temporary storage belongs to another principal: " + path);
        }
        for (AclEntry entry : view.getAcl()) {
            if (entry.type() == AclEntryType.ALLOW && !entry.permissions().isEmpty()
                    && !entry.principal().equals(owner)) {
                throw new IOException("Private temporary storage grants access to another principal: " + path);
            }
        }
    }

    public static byte[] readProtectedFile(Path location, String description) throws IOException {
        Path path = normalizeLocation(location);
        validatePublicationDirectory(path.getParent());
        return readOwnerOnlyFile(path, description);
    }

    static Path normalizeLocation(Path location) {
        Path absolute = location.toAbsolutePath().normalize();
        Path fileName = absolute.getFileName();
        Path parent = absolute.getParent();
        if (fileName == null || parent == null) {
            return absolute;
        }
        Path existing = nearestExistingPath(parent);
        if (existing == null) {
            return absolute;
        }
        try {
            Path realParent = existing.toRealPath().resolve(existing.relativize(parent));
            return realParent.resolve(fileName).normalize();
        } catch (IOException e) {
            throw new IllegalArgumentException("Protected file parent location cannot be resolved: " + parent,
                    e);
        }
    }

    static void createDirectories(Path directory) throws IOException {
        if (directory == null) {
            return;
        }
        Path existing = nearestExistingPath(directory);
        if (existing != null && supportsPosix(existing)) {
            Files.createDirectories(
                    directory,
                    PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY_PERMISSIONS));
        } else {
            Files.createDirectories(directory);
        }
        validatePublicationDirectory(directory);
    }

    static void validatePublicationDirectory(Path directory) throws IOException {
        validateNoSymbolicLinks(directory);
        BasicFileAttributes attributes = Files.readAttributes(
                directory,
                BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) {
            throw new IOException("Protected file parent location is not a directory: " + directory);
        }
        if (supportsPosix(directory)) {
            Set<PosixFilePermission> permissions = Files.readAttributes(
                    directory,
                    PosixFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).permissions();
            if (!disjoint(permissions, NON_OWNER_WRITE_PERMISSIONS)) {
                throw new IOException(
                        "Protected file parent directory is writable by another user: " + directory);
            }
        }
    }

    static void validateOwnerOnlyRegularFile(Path path, String description) throws IOException {
        validateNoSymbolicLinks(path);
        BasicFileAttributes attributes = Files.readAttributes(
                path,
                BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw new IOException(description + " is not a regular file: " + path);
        }
        if (supportsPosix(path)) {
            Set<PosixFilePermission> permissions = Files.readAttributes(
                    path,
                    PosixFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).permissions();
            if (!permissions.contains(PosixFilePermission.OWNER_READ)
                    || !disjoint(permissions, NON_OWNER_PERMISSIONS)) {
                throw new IOException(description + " must be readable only by its owner: " + path);
            }
        }
    }

    static byte[] readOwnerOnlyFile(Path path, String description) throws IOException {
        validateOwnerOnlyRegularFile(path, description);
        try (FileChannel channel = FileChannel.open(
                path,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            if (size > Integer.MAX_VALUE) {
                throw new IOException(description + " is too large: " + path);
            }
            byte[] bytes = new byte[(int) size];
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer);
                if (read < 0) {
                    byte[] truncated = Arrays.copyOf(bytes, buffer.position());
                    Arrays.fill(bytes, (byte) 0);
                    return truncated;
                }
            }
            byte[] trailingByte = new byte[1];
            int trailingBytesRead = channel.read(ByteBuffer.wrap(trailingByte));
            Arrays.fill(trailingByte, (byte) 0);
            if (trailingBytesRead > 0) {
                Arrays.fill(bytes, (byte) 0);
                throw new IOException(description + " changed while it was being read: " + path);
            }
            return bytes;
        }
    }

    static FileAttribute<?>[] ownerOnlyFileAttributes(Path parent) throws IOException {
        if (supportsPosix(parent)) {
            return new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMISSIONS)};
        }
        return new FileAttribute<?>[0];
    }

    static boolean supportsPosix(Path path) throws IOException {
        FileStore fileStore = Files.getFileStore(path);
        return fileStore.supportsFileAttributeView(PosixFileAttributeView.class);
    }

    private static Path nearestExistingPath(Path path) {
        Path current = path.toAbsolutePath().normalize();
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            current = current.getParent();
        }
        return current;
    }

    private static void validateNoSymbolicLinks(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        for (Path component : absolute) {
            current = current == null ? component : current.resolve(component);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IOException("Protected file path must not contain symbolic links: " + path);
            }
        }
    }

    private static boolean disjoint(Set<PosixFilePermission> first, Set<PosixFilePermission> second) {
        for (PosixFilePermission permission : first) {
            if (second.contains(permission)) {
                return false;
            }
        }
        return true;
    }
}
