# Module review: core/configuration

## 1. OrionDocumentCodec adds a second entry point to schema XML serialization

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
