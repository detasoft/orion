package pro.deta.orion.storage;

import com.sun.security.auth.module.NTSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ProtectedTemporaryFilesTest {
    @TempDir
    Path parent;

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void createsUniqueOwnerOnlyDirectoriesAndFiles() throws Exception {
        Path first = ProtectedFiles.createTempDirectory(parent, "private-");
        Path second = ProtectedFiles.createTempDirectory(parent, "private-");
        Path file = ProtectedFiles.createTempFile(first, "pack-", ".data");

        assertThat(first).isNotEqualTo(second);
        assertThat(Files.getPosixFilePermissions(first))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertThat(Files.getPosixFilePermissions(file))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));
        Files.writeString(file, "pack");
        assertThat(Files.readString(file)).isEqualTo("pack");
    }

    @Test
    void rejectsFileSystemsWithoutPrivatePermissionsWithoutCreatingAnEntry() throws Exception {
        try (FileSystem zip = FileSystems.newFileSystem(parent.resolve("test.zip"), Map.of("create", "true"))) {
            Path root = zip.getPath("/");
            assertThatThrownBy(() -> ProtectedFiles.createTempDirectory(root, "private-"))
                    .isInstanceOf(IOException.class).hasMessageContaining("private temporary");
            assertThatThrownBy(() -> ProtectedFiles.createTempFile(root, "private-", ".data"))
                    .isInstanceOf(IOException.class).hasMessageContaining("private temporary");
            try (Stream<Path> entries = Files.list(root)) {
                assertThat(entries.toList()).isEmpty();
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void createsPrivateWindowsDirectoriesAndFilesWithInheritableOwnerAccess() throws Exception {
        UserPrincipal owner = windowsUser();
        AclFileAttributeView parentAcl = Files.getFileAttributeView(parent, AclFileAttributeView.class);
        parentAcl.setAcl(List.of(ownerAccess(owner)));
        Path directory = ProtectedFiles.createTempDirectory(parent, "private-");
        Path file = ProtectedFiles.createTempFile(directory, "pack-", ".data");
        Path inherited = Files.writeString(directory.resolve("child.txt"), "child");

        for (Path path : List.of(directory, file, inherited)) {
            List<AclEntry> acl = Files.getFileAttributeView(path, AclFileAttributeView.class).getAcl();
            assertThat(acl).filteredOn(entry -> entry.type() == AclEntryType.ALLOW)
                    .isNotEmpty().allSatisfy(entry -> assertThat(entry.principal()).isEqualTo(owner));
        }
        Files.writeString(file, "pack");
        assertThat(Files.readString(file)).isEqualTo("pack");
        assertThat(Files.readString(inherited)).isEqualTo("child");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void rejectsWindowsParentGrantingAccessToAnotherPrincipalBeforeCreatingAnything() throws Exception {
        UserPrincipal owner = windowsUser();
        AclFileAttributeView parentAcl = Files.getFileAttributeView(parent, AclFileAttributeView.class);
        UserPrincipal other = null;
        for (AclEntry entry : parentAcl.getAcl()) {
            if (entry.type() == AclEntryType.ALLOW && !entry.principal().equals(owner)) {
                other = entry.principal();
                break;
            }
        }
        assumeTrue(other != null, "The Windows fixture needs an existing non-owner ACL principal");
        List<AclEntry> original = parentAcl.getAcl();
        try {
            parentAcl.setAcl(List.of(ownerAccess(owner), ownerAccess(other)));
            assertThatThrownBy(() -> ProtectedFiles.createTempDirectory(parent, "private-"))
                    .isInstanceOf(IOException.class).hasMessageContaining("another principal");
            assertThatThrownBy(() -> ProtectedFiles.createTempFile(parent, "private-", ".data"))
                    .isInstanceOf(IOException.class).hasMessageContaining("another principal");
            try (Stream<Path> entries = Files.list(parent)) {
                assertThat(entries.toList()).isEmpty();
            }
        } finally {
            parentAcl.setAcl(original);
        }
    }

    private UserPrincipal windowsUser() throws IOException {
        NTSystem identity = new NTSystem();
        String domain = identity.getDomain();
        String account = domain == null || domain.isBlank()
                ? identity.getName() : domain + "\\" + identity.getName();
        return parent.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
    }

    private static AclEntry ownerAccess(UserPrincipal owner) {
        return AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT).build();
    }
}
