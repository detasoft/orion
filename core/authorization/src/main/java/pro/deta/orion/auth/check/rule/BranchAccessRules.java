package pro.deta.orion.auth.check.rule;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.auth.check.AccessDecision;
import pro.deta.orion.auth.check.AccessRule;
import pro.deta.orion.auth.check.GrantMatcher;
import pro.deta.orion.auth.check.resource.BranchResource;
import pro.deta.orion.auth.check.resource.RepositoryResource;

import java.util.List;
import java.util.Objects;

import static pro.deta.orion.auth.check.MatcherUtils.filterGrants;

/**
 * Rules for branch-level access. A branch is evaluated through its parent repository first, so a matching
 * branch expression cannot bypass the repository expression in the same ACL grant.
 * Branch restrictions come only from grants authorizing that operation.
 */
public final class BranchAccessRules {
    private static final AccessRule<BranchResource> FETCH =
            new NamedAccessRule<>("branch fetch", BranchAccessRules::evaluateFetch);
    private static final AccessRule<BranchResource> PUSH =
            new NamedAccessRule<>("branch push", BranchAccessRules::evaluatePush);
    private static final AccessRule<BranchResource> FORCE =
            new NamedAccessRule<>("branch force", BranchAccessRules::evaluateForce);

    private BranchAccessRules() {
    }

    public static AccessRule<BranchResource> fetch() {
        return FETCH;
    }

    public static AccessRule<BranchResource> push() {
        return PUSH;
    }

    public static AccessRule<BranchResource> force() {
        return FORCE;
    }

    private static AccessDecision evaluateFetch(SecurityContext securityContext, BranchResource resource) {
        return evaluateBranchAccess(
                securityContext,
                resource,
                RepositoryAccessRules.read(),
                GrantKey.READ,
                "parent repository read denied");
    }

    private static AccessDecision evaluatePush(SecurityContext securityContext, BranchResource resource) {
        return evaluateBranchAccess(
                securityContext,
                resource,
                RepositoryAccessRules.write(),
                GrantKey.READ_WRITE,
                "parent repository write denied");
    }

    private static AccessDecision evaluateForce(SecurityContext securityContext, BranchResource resource) {
        return evaluateBranchAccess(
                securityContext,
                resource,
                RepositoryAccessRules.force(),
                GrantKey.FORCE,
                "parent repository force denied");
    }

    private static AccessDecision evaluateBranchAccess(
            SecurityContext securityContext,
            BranchResource resource,
            AccessRule<RepositoryResource> parentRule,
            GrantKey action,
            String parentDeniedReason) {
        RepositoryResource repository = resource.parentResource();
        if (RepositoryName.isBootstrap(repository.repositoryName())) {
            return parentRule.evaluate(securityContext, repository);
        }
        if (securityContext.getUserIdentity().getOrganizationId().isPresent()) {
            return GrantAccess.scopedRepositoryAccess(securityContext.getUserIdentity(), repository,
                    action, resource.branchName(), false);
        }
        AccessDecision parentDecision = parentRule.evaluate(securityContext, repository);
        if (!parentDecision.allowed()) {
            return AccessDecision.deny(parentDeniedReason + ": " + parentDecision.reason());
        }

        List<Grant> branchGrants = GrantAccess.branchRestrictedRepositoryGrants(
                securityContext.getUserIdentity(),
                repository.repositoryName(), action);
        if (branchGrants.isEmpty()) {
            return AccessDecision.allow("parent repository grant has no branch restriction");
        }
        if (hasWildcardBranchGrant(branchGrants)) {
            return AccessDecision.allow("wildcard branch grant matched");
        }
        if (isBranchAllowed(branchGrants, resource.branchName())) {
            return AccessDecision.allow("branch grant matched");
        }
        return AccessDecision.deny("missing branch grant for " + resource.branchName());
    }

    private static boolean hasWildcardBranchGrant(List<Grant> branchGrants) {
        return !filterGrants(branchGrants, GrantMatcher.of(GrantKey.BRANCH, "*"::equalsIgnoreCase)).isEmpty();
    }

    private static boolean isBranchAllowed(List<Grant> branchGrants, String branchName) {
        return !filterGrants(
                branchGrants,
                GrantMatcher.of(GrantKey.BRANCH, grantBranchName -> Objects.equals(grantBranchName, branchName)))
                .isEmpty();
    }
}
