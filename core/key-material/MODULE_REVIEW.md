# Module review: core/key-material

## 3. Client trust-store entries lose the configured certificate version

During certificate rotation, two configured client trust anchors may share a logical alias while
referring to different versions. TLS context creation writes both entries under that alias. The later
entry replaces the earlier certificate and legitimate clients depending on it lose access.

**Sources.** [TlsMaterialConfiguration.java](src/main/java/pro/deta/orion/keymaterial/TlsMaterialConfiguration.java#L24),
[OrionKeyMaterial.java](src/main/java/pro/deta/orion/keymaterial/OrionKeyMaterial.java#L508),
[JettyHTTPServer.java](../../net/http-core/src/main/java/pro/deta/orion/transport/http/JettyHTTPServer.java#L359),
[KeyMaterialOperationsTest.java](src/test/java/pro/deta/orion/keymaterial/KeyMaterialOperationsTest.java),
[key-material-backup-and-restore.md](../../docs/key-material-backup-and-restore.md).

**Contract and evidence.** Configuration uses versioned KeyMaterialId values and rejects duplicate IDs.
The runtime trust store should preserve every configured distinct anchor regardless of list order.

**Minimal repair and alternatives.** Use a distinct entry name for each versioned ID in the ephemeral
trust store. Test mutual TLS with clients from both configured roots in either order. Rejecting
same-alias versions would unnecessarily preclude a rotation overlap.

**Priority and confidence.** High availability impact for affected mutual-TLS deployments, small local
repair. High confidence from the trust store insertion and configuration paths; no live handshake run.
