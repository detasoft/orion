# Module review: core/acl

## 7. System invitation acknowledgement can miss an already active edit

An unrelated follow-up commit can preserve a newly saved invitation or account but replace its exact
revision before updateSystem observes it. The wait then reports failure after the mutation was published.

**Sources.** [OrganizationAccounts.java](src/main/java/pro/deta/orion/acl/OrganizationAccounts.java#L169),
[OrionAdminInvitationsRoute.java](../../net/http-core/src/main/java/pro/deta/orion/transport/http/OrionAdminInvitationsRoute.java),
[OrionOidcRoute.java](../../net/http-core/src/main/java/pro/deta/orion/transport/http/OrionOidcRoute.java),
[OrionOidcOnboardingTest.java](../../net/http-core/src/test/java/pro/deta/orion/transport/http/OrionOidcOnboardingTest.java),
[OrionAccessControlServiceImplTest.java](src/test/java/pro/deta/orion/acl/OrionAccessControlServiceImplTest.java),
[administration.md](../../docs/administration.md).

**Contract and evidence.** Creation acknowledges a usable invitation link. Acceptance creates the account
and consumes the invitation together. The onboarding test covers delayed activation. The root-reset
regression already covers a successor revision preserving the requested change.

**Minimal repair and alternatives.** Wait for the identity and outcome of the specific mutation in the
active document. Test successor revisions for both creation and acceptance. Removing the wait allows
premature acknowledgement; globally serializing publication would couple independent operations.

**Priority and confidence.** Medium importance and effort. High confidence from the predicate and
analogous root-reset test; the scheduling window was not exercised in this audit.
