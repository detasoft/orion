# Git client review

## 7. Receive-pack discovery rejects Git's alternate-object advertisement

**Problem.** When a stock Git receive-pack advertises a `.have` object hint,
the client rejects the advertisement and cannot discover or push to the repository.

**Sources.** [`GitBlockingClientWire.parseAdvertisement`](src/main/java/pro/deta/orion/git/client/GitBlockingClientWire.java)
passes the hint name through [normal ref validation](src/main/java/pro/deta/orion/git/client/GitClientValidation.java).
The receive-pack client uses the same parser for discovery and push.
[Smart HTTP tests](src/test/java/pro/deta/orion/git/client/GitSmartHttpClientTransportTest.java)
exercise ordinary receive-pack advertisements.

**Documented behavior and contract.** [Git receive-pack](https://github.com/git/git/blob/v2.52.0/builtin/receive-pack.c)
emits the hint for alternate refs and namespace boundaries. The [Git client](https://raw.githubusercontent.com/git/git/v2.52.0/connect.c)
uses it as optional pack optimization metadata. It must not be exposed as an actual ref.

**Minimal repair.** Recognize and validate the specific receive-pack hint, then skip it
when constructing the ref list. Preserve capability parsing even when a hint is the
first record, and retain strict validation for real refs.

**Alternatives and consequences.** Retaining hints in a separate collection could reduce
pack transfers, but would add model state with no current consumer. Accepting arbitrary
non-ref names would weaken validation.

**Confidence.** High from the client parser and upstream implementation. The interoperability
case was inspected statically.

**Priority signals.** Moderate importance because affected remotes reject all pushes
before negotiation. Easy repair at the advertisement boundary.

## 8. Native TCP sends URI escapes as literal repository path bytes

**Problem.** A repository path containing URI escapes is sent without decoding. A stock
Git server receives the escaped name instead of the repository selected by the URI.

**Sources.** [`GitTcpClientTransport.validate` and `sendServiceRequest`](src/main/java/pro/deta/orion/git/client/GitTcpClientTransport.java)
pass the raw path to the service request used by the TCP transport.
[The raw pack interoperability test](../../tests/git-engine-orion-adapters/src/test/java/pro/deta/orion/git/workflow/orion/RawPackInteroperabilityTest.java)
exercises the native TCP transport with the fixture's plain repository path.

**Documented behavior and contract.** The [stock Git URL parser](https://raw.githubusercontent.com/git/git/v2.52.0/connect.c)
decodes the URL before putting its path into the native Git request. Orion's TCP client
must preserve normal URI path semantics and validate the decoded path at the wire boundary.

**Minimal repair.** Decode the path once in the existing TCP URI validation and keep
service request validation at that boundary. Add a compatibility case with an ordinary
escaped repository name and verify the wire path.

**Alternatives and consequences.** Decoding at a higher shared layer would also affect
Smart HTTP, where the path is still part of an HTTP URI.

**Confidence.** High for stock Git. Orion's own server path handling may mask the
mismatch for some names.

**Priority signals.** Moderate importance because encoded paths fail on native TCP.
Easy repair confined to transport-specific validation.

## 9. Flushing a Smart HTTP pack source ends the request

**Problem.** A caller that flushes between pack writes closes the Smart HTTP request
body; the subsequent write fails even when the pack otherwise fits the configured limit.

**Sources.** [`GitBlockingClientWire.writeReceiveRequest`](src/main/java/pro/deta/orion/git/client/GitBlockingClientWire.java)
passes the request output to [`GitPackSource`](src/main/java/pro/deta/orion/git/client/GitPackSource.java).
[`FinishingOutput.flush`](src/main/java/pro/deta/orion/git/client/GitSmartHttpClientTransport.java)
closes the POST pipe. The existing
[Smart HTTP push test](src/test/java/pro/deta/orion/git/client/GitSmartHttpClientTransportTest.java)
writes the pack without an intermediate flush.

**Documented behavior and contract.** The [exchange-phase plan](../../docs/plans/tasks/11_git/02_client-architecture-simplification/02_phase-aware-transport-exchange.md)
requires ordinary flush semantics on both streaming and request-response transports.
Only the operation owner knows when the request is complete.

**Minimal repair.** Complete the request explicitly at the protocol boundary.
Keep flushing writable until that point and verify that both pack segments reach
the server with an intermediate flush.

**Alternatives and consequences.** Hiding flush from pack producers leaves the transport
overloading the ordinary output contract. Buffering the whole pack would remove request
streaming and backpressure.

**Confidence.** High for the public producer API. Current in-repository production writers
usually flush only when the pack is complete.

**Priority signals.** Moderate importance at the transport API, with limited impact on the
current writers. Moderate repair effort because request completion crosses wire and transport.
