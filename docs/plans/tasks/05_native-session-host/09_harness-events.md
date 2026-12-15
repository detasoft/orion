# Add Ordered Harness Event Ingress

Status: todo
Depends on: completed contracts and build, completed journal core,
completed Unix process host

Allow trusted local harness producers to append structured events only through
the session host.

## Scope

- Add a generic typed-event control/API command with explicit namespace,
  payload-schema version, payload length, and size limits.
- Assign event IDs inside the same single-writer path used by PTY and process
  events.
- Reserve forward-compatible types for messages, status, tool calls/results,
  prompts, artifacts, and checkpoints without requiring all schemas in MVP.
- Reject invalid or unauthorized namespace use without corrupting or stalling
  the terminal stream.
- Test interleaving with PTY output and resize, unknown structured types,
  reconnects, invalid payloads, and concurrent producers.

## Synchronous hooks and server decisions

Before launching agents, let an operator run `session-host install` for
Claude Code, Codex and Antigravity. Register `session-host hook <harness>`
using a stable executable path. Repeated installation must preserve unrelated
settings and avoid duplicate handlers. Report required client trust steps.
Support inspecting registrations with `status` and removing only Orion's
entries with `uninstall`. Hooks outside Orion sessions should exit quietly.

Use the existing session control endpoint, ORCT framing and ordered journal.
AgentD relays opaque journal records and delivers ordinary server commands.
The Orion server interprets harness events, applies policy, requests user
confirmation when needed and formats the client-specific reply.

## Implementation plan and dependencies

1. Extend the [native protocol](../../../../agent/session-host/protocol/README.md)
   and shared fixtures. Implement the reserved `APPEND_EVENT` ingress for
   typed events. Define a versioned `HARNESS_EVENT` payload for synchronous
   hooks. Keep existing admission receipts distinct from final hook replies.
   Use the existing header and payload bounds. Preserve the producer UUID
   semantics and use the host-assigned journal EventId for reply correlation
   within the session incarnation.
2. Pass the session endpoint to hosted children. Restrict hook connections
   to event submission. Authenticate the controller independently of the
   child before accepting replies or other privileged commands. A role
   field, session ID or `CLAIM_SERVER_CONTROL` fence alone proves no identity.
3. For each synchronous hook, register a bounded waiter before the event
   becomes visible. Include harness, original event name, expiry and bounded
   JSON data in the journal payload. Limit sensitive fields before persistence.
   Keep the hook connection open without occupying the session command queue
   or holding the journal lock. Only the invoking tool call waits.
4. Use existing AgentD replication and established-session command delivery.
   Server adapters extract common activity fields where available, including
   session, turn, tool call, operation, phase, resources and outcome. Distinguish
   requested access from observed effects. Return an empty reply, context or a
   decision immediately, or ask the user about the exact pending operation.
   The hook client never selects which operations need human approval.
5. Add `HARNESS_REPLY` as a server command carrying the operation sequence,
   target event ID, exit code and bounded output. Preserve server fencing,
   replay protection and `COMMAND_RESULT`. Deliver at most one answer to the
   matching live hook. Journal acknowledgement only permits retention.
   It cannot authorize execution.
6. Retain pending calls in the live host across AgentD restarts. Reconcile
   server-side pending decisions using durable session history, including
   after local journal cleanup. Cancel waits on disconnect, expiry or session
   exit. Reject stale replies. Set a local deadline before the client timeout
   and return an explicit client-specific denial for protected operations on
   failure. Document where a client can continue after a hook crash or timeout.
   Hooks alone cannot guarantee filesystem isolation.

## Acceptance

- Exercise installation, repeated setup, removal and unhosted launches for
  all three clients. Verify event and reply formats against real client fixtures.
- Verify immediate replies and delayed approval or denial of a simulated
  sensitive file read. The operation must wait for the matching decision.
  Measure the ordinary round trip including replication under PTY traffic.
- Resolve concurrent calls out of order while terminal input, resize and
  termination remain available. Reject forged, duplicate and expired replies.
- Restart AgentD during approval and verify one delivery before expiry.
  Test offline expiry, hook disconnect and journal failure without granting
  permission or leaving a pending call behind.
