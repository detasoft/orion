# Module review: core/configuration

## 1. Unrelated file changes can leave the active revision unusable for edits

A commit changing only the material file advances the branch head without activating a new configuration
snapshot. Revision-based editing compares that head with the active revision before asking storage to
save. Reloading the ACME view gives the caller the same unusable revision.

**Sources.** [OrionConfigurationEditor.java](src/main/java/pro/deta/orion/config/OrionConfigurationEditor.java#L138),
[GitFileEvents.java](../../git/git-native-storage/src/main/java/pro/deta/orion/git/fileapi/GitFileEvents.java#L50),
[GitFile.java](../../git/git-native-storage/src/main/java/pro/deta/orion/git/fileapi/GitFile.java#L83),
[OrganizationAccounts.java](../acl/src/main/java/pro/deta/orion/acl/OrganizationAccounts.java#L171),
[AcmeCertificateService.java](../../net/http-core/src/main/java/pro/deta/orion/acme/AcmeCertificateService.java#L92),
[GitBlobStorageTest.java](../bootstrap/src/test/java/pro/deta/orion/GitBlobStorageTest.java#L152).

**Contract and evidence.** GitFile allows unrelated files to change and checks the configuration blob
before writing. The Git-backed test covers that storage contract, but misses the editor overload used by
the account and ACME callers.

**Minimal repair and alternatives.** Build the edit from the requested stored snapshot, retaining the
actual file-level conflict check at save and explicit handling for an absent revision. Test an unrelated
commit followed by a successful edit and a real configuration change followed by a conflict. Reloading
configuration for every branch change would discard the file-specific event contract.

**Priority and confidence.** High importance for configuration availability, moderate repair effort. High
confidence from the reader, event filter and edit paths.

## 2. OrionDocumentCodec adds a second entry point to schema XML serialization

Both methods forward the same arguments, results and exceptions directly to OrionXml. Storage and the
HTTP admin route each allocate this wrapper.

**Sources.** [OrionDocumentCodec.java](src/main/java/pro/deta/orion/config/OrionDocumentCodec.java),
[OrionXml.java](../schema/src/main/java/pro/deta/orion/schema/orion/OrionXml.java),
[BlobOrionConfigurationStorage.java](src/main/java/pro/deta/orion/config/BlobOrionConfigurationStorage.java),
[OrionAdminAccessControlRoute.java](../../net/http-core/src/main/java/pro/deta/orion/transport/http/OrionAdminAccessControlRoute.java),
[BlobOrionConfigurationStorageTest.java](src/test/java/pro/deta/orion/config/BlobOrionConfigurationStorageTest.java).

**Contract and evidence.** No separate configuration-layer serialization or substitution contract was
found. The schema module owns the persisted format and validation.

**Minimal repair and alternatives.** Call OrionXml directly in the two production consumers and the
storage test, then remove the wrapper. An injectable codec interface would add an unused substitution
point.

**Priority and confidence.** Low importance, small repair. High confidence for repository callers;
external use of the public class was not established.
