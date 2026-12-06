# Module review: core/bootstrap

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
