# Module review: core/parent-reference/reference

## 2. Independent reference evaluations share a mutable YAML parser

Overlapping YAML document lookups use one static SnakeYAML instance, even on different resolvers.
SnakeYAML 2.5 documents Yaml as not thread-safe. Its load path installs a composer on the shared
constructor before reading the document.

**Sources.** [ResourceReferenceResolver.java](src/main/java/pro/deta/orion/resource/reference/ResourceReferenceResolver.java#L35),
[pom.xml](pom.xml#L27),
[KeyMaterialResourceResolver.java](../../bootstrap/src/main/java/pro/deta/orion/KeyMaterialResourceResolver.java#L147),
[ResourceReferenceResolverTest.java](src/test/java/pro/deta/orion/resource/reference/ResourceReferenceResolverTest.java),
[README.md](../README.md).

**Contract and evidence.** The resolver creates an Evaluator per call. YAML lookup should select data
from the supplied source. The sequential YAML tests cover selection; no concurrency guarantee or
concurrent bootstrap failure was found.

**Minimal repair and alternatives.** Construct the safe parser at the YAML parse site. Keep
SafeConstructor and LoaderOptions. A global lock would serialize unrelated resolvers and a per-resolver
field would still share state across calls on one instance.

**Priority and confidence.** Moderate potential correctness impact, small scoped repair. High confidence
in unsafe parser sharing from the pinned dependency source. Production overlap and failure frequency are
unverified.
