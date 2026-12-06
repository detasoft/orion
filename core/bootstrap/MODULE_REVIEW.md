# Module review: core/bootstrap

## 6. Service commands identify a running instance only by PID

After an unclean exit the OS can reuse the recorded PID. Status then reports an unrelated process as
Orion, and stop or restart can signal it.

**Sources.** [OrionServiceManager.java](src/main/java/pro/deta/orion/OrionServiceManager.java#L52),
[OrionServiceManagerTest.java](src/test/java/pro/deta/orion/OrionServiceManagerTest.java),
[releasing.md](../../docs/releasing.md).

**Contract and evidence.** The documented service commands manage the launched Orion instance. Existing
stop and escalation tests exercise liveness, but do not distinguish two generations of the same PID.

**Minimal repair and alternatives.** Persist a process identity such as PID plus start instant and verify
it before signalling. Handle unverifiable legacy records without signalling. Command-line matching alone
also matches another launch of the same service.

**Priority and confidence.** High impact for a privileged service, medium repair effort. High confidence
from the launch and lookup paths. Platform support for identity metadata needs testing.

## 7. One failed child stop skips the remaining shutdown hooks

The root stops children in reverse order. An exception from the first hook exits the loop. ACME can throw
on a cancellation timeout, leaving transports and the executor without a stop attempt.

**Sources.** [OrionRuntimeStateMachine.java](src/main/java/pro/deta/orion/component/OrionRuntimeStateMachine.java#L129),
[AcmeCertificateService.java](../../net/http-core/src/main/java/pro/deta/orion/acme/AcmeCertificateService.java#L373),
[OrionRuntimeStateMachineTest.java](src/test/java/pro/deta/orion/component/OrionRuntimeStateMachineTest.java).

**Contract and evidence.** The root's class-level rule requires explicit reverse shutdown order with the
executor last. The startup-failure cleanup test exercises successful stop hooks.

**Minimal repair and alternatives.** Continue through the remaining hooks, preserve and report failures
through the existing transition result, and check ordering with a failing child. Ignoring errors would
make incomplete shutdown look successful.

**Priority and confidence.** High impact during failed shutdown, medium effort. High confidence in the
skipped hooks. Safe teardown when a child is still active requires lifecycle tests.
