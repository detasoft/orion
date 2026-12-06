# Git client review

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
