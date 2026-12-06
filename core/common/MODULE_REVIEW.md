# Module review: core/common

## 10. ByteBufferUtil remains after removal of its last caller

The common artifact still builds and exposes a public buffer hex-dump utility. A repository-wide symbol
search finds only its definition; the experimental OpenSSH parser that used it was removed in d1732bbd6.

**Sources.** [ByteBufferUtil.java](src/main/java/pro/deta/orion/util/ByteBufferUtil.java),
[pom.xml](pom.xml).

**Contract and evidence.** No current production caller, test, service registration or documented output
contract was found. The preceding parser review preserved this utility but did not establish a separate
consumer.

**Minimal repair and alternatives.** Remove the utility. Replacing it with another formatter or adding
coverage would preserve a public surface without a known requirement.

**Priority and confidence.** Low importance, very easy repair. High confidence for repository consumers;
usage by external consumers of the public class is unknown.
