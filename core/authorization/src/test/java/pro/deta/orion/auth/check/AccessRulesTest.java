package pro.deta.orion.auth.check;

import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.TeamId;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantExpression;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.auth.DefaultAccessControl;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.auth.check.resource.ApplicationAdminResource;
import pro.deta.orion.auth.check.resource.ApplicationShutdownResource;
import pro.deta.orion.auth.check.resource.BranchResource;
import pro.deta.orion.auth.check.resource.ClientConnectionResource;
import pro.deta.orion.auth.check.resource.RepositoryResource;
import pro.deta.orion.auth.check.rule.ApplicationAccessRules;
import pro.deta.orion.auth.check.rule.BranchAccessRules;
import pro.deta.orion.auth.check.rule.ConnectionAccessRules;
import pro.deta.orion.auth.check.rule.RepositoryAccessRules;
import pro.deta.orion.auth.check.rule.SubjectAccessRules;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static pro.deta.orion.auth.check.AccessEnforcer.accessEnforcer;
import static pro.deta.orion.auth.check.MatcherUtils.matchExpressionValue;

public class AccessRulesTest {
    @Test
    void onlySystemAdminsCanReadAndWriteBootstrapRepositories() {
        Grant all = repositoryGrantDraft("*").addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.FORCE, "true").toAccessControl();
        SecurityContext writer = securityContext(new InternalUserImpl("writer", List.of(all)));
        Grant adminGrant = grantDraft("admin").addKey(GrantKey.ADMIN, "true").toAccessControl();
        SecurityContext admin = securityContext(new InternalUserImpl("admin", List.of(adminGrant)));
        RepositoryResource project = RepositoryResource.of("project");
        assertThat(RepositoryAccessRules.write().evaluate(writer, project).allowed()).isTrue();
        for (String name : List.of("bootstrap-config", "bootstrap-material-set", "bootstrap%2Dconfig")) {
            RepositoryResource repository = RepositoryResource.of(name);
            BranchResource branch = BranchResource.of(repository, "main");
            for (AccessRule<RepositoryResource> rule : List.of(RepositoryAccessRules.read(),
                    RepositoryAccessRules.write(), RepositoryAccessRules.force(),
                    RepositoryAccessRules.readUnrestricted(), RepositoryAccessRules.writeUnrestricted(),
                    RepositoryAccessRules.forceUnrestricted())) {
                assertThat(rule.evaluate(writer, repository).allowed()).isFalse();
                assertThat(rule.evaluate(admin, repository).allowed()).isTrue();
            }
            assertThat(RepositoryAccessRules.create().evaluate(admin, repository).allowed()).isFalse();
            for (AccessRule<BranchResource> rule : List.of(BranchAccessRules.fetch(), BranchAccessRules.push(),
                    BranchAccessRules.force())) {
                assertThat(rule.evaluate(writer, branch).allowed()).isFalse();
                assertThat(rule.evaluate(admin, branch).allowed()).isTrue();
            }
        }
    }

    @Test
    void organizationMembershipDoesNotReplaceRepositoryGrants() {
        SecurityContext scoped = organizationContext("reader", List.of());
        assertThat(RepositoryAccessRules.read()
                .evaluate(scoped, RepositoryResource.of("acme/team/repo")).allowed()).isFalse();
        assertThat(RepositoryAccessRules.create()
                .evaluate(scoped, RepositoryResource.of("acme/team/repo")).allowed()).isFalse();
    }

    @Test
    void confinesOrganizationUsersEvenWithWildcardAndSystemGrants() {
        AccessControl acl = DefaultAccessControl.create("unused");
        SecurityContext scoped = organizationContext("root", acl.grants());
        for (AccessRule<RepositoryResource> rule : List.of(RepositoryAccessRules.read(),
                RepositoryAccessRules.write(), RepositoryAccessRules.create(), RepositoryAccessRules.force())) {
            assertThat(rule.evaluate(scoped, RepositoryResource.of("acme/team/repo")).allowed()).isTrue();
            for (String name : List.of("other/team/repo", "acme-other/team/repo", "acme/repo", "orion")) {
                assertThat(rule.evaluate(scoped, RepositoryResource.of(name)).allowed()).as(name).isFalse();
            }
        }
        assertThat(BranchAccessRules.fetch().evaluate(scoped,
                BranchResource.of(RepositoryResource.of("other/team/repo"), "main")).allowed()).isFalse();
        assertThat(ApplicationAccessRules.admin().evaluate(scoped,
                ApplicationAdminResource.applicationAdmin()).allowed()).isFalse();
        assertThat(ApplicationAccessRules.shutdown().evaluate(scoped,
                ApplicationShutdownResource.applicationShutdown()).allowed()).isFalse();
    }

    private static SecurityContext organizationContext(String userId, List<Grant> grants) {
        User user = new User(userId, null, null, null, List.of(), List.of(), grants);
        OrionDocument.Repository repository = new OrionDocument.Repository("repo", "",
                OrionDocument.Repository.DEFAULT_BRANCH,
                List.of(), List.of(), List.of(), List.of(), java.util.Optional.empty());
        OrionDocument.Team team = new OrionDocument.Team(new TeamId("team"), "", List.of(), List.of(),
                List.of(repository));
        OrionDocument.Organization organization = new OrionDocument.Organization(new OrganizationId("acme"),
                "", List.of(user), List.of(), List.of(), List.of(team), List.of(), List.of(), List.of(), List.of());
        OrionDocument document = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl()),
                List.of(organization));
        return securityContext(new InternalUserImpl(userId, organization.id(), () -> document));
    }

    @Test
    public void matchInternalAsteriskSyntax() {
        // '*/orion', 'orion/*', '*/*', 'pre*/some'
        Assertions.assertTrue(matchExpressionValue("orion", "orion"));
        Assertions.assertTrue(matchExpressionValue("or*on", "orion"));
        Assertions.assertTrue(matchExpressionValue("*", "http-read-only-project"));
        Assertions.assertTrue(matchExpressionValue("team/*", "team/service-api"));
        Assertions.assertFalse(matchExpressionValue("team/*", "team/service/api"));
    }

    @Test
    void defaultAclStillAllowsNestedRepositoriesAndBranches() {
        AccessControl acl = DefaultAccessControl.create("unused-test-hash");
        SecurityContext root = securityContext(new InternalUserImpl("root", acl.grants()));
        assertThatCode(() -> requireRepositoryRead(root, "team/sub/api")).doesNotThrowAnyException();
        assertThatCode(() -> requireRepositoryWrite(root, "team/sub/api")).doesNotThrowAnyException();
        assertThatCode(() -> requireBranchFetch(root, "team/sub/api", "feature/nested"))
                .doesNotThrowAnyException();
        assertThatCode(() -> requireBranchPush(root, "team/sub/api", "feature/nested"))
                .doesNotThrowAnyException();
    }

    @Test
    void repositoryStarDoesNotGrantAccessAcrossPathSegments() {
        SecurityContext prefix = securityContext(
                new InternalUserImpl("reader", List.of(repositoryGrant("team*"))));
        SecurityContext child = securityContext(
                new InternalUserImpl("reader", List.of(repositoryGrant("team/*"))));
        assertThatCode(() -> requireRepositoryRead(prefix, "teamone")).doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryRead(prefix, "team/one"))
                .isInstanceOf(OrionSecurityException.class);
        assertThatCode(() -> requireRepositoryRead(child, "team/one")).doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryRead(child, "team/one/api"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void repositoryGrantPreservesLiteralDots() {
        SecurityContext reader = securityContext(
                new InternalUserImpl("reader", List.of(repositoryGrant("team/api.v1"))));

        assertThatCode(() -> requireRepositoryRead(reader, "team/api.v1"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryRead(reader, "team/api_v1"))
                .isInstanceOf(OrionSecurityException.class);
        assertThatThrownBy(() -> requireRepositoryRead(reader, "team/apixv1"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void repositoryWildcardIncludesNestedPathsWithoutBypassingOtherGrants() {
        SecurityContext reader = securityContext(
                new InternalUserImpl("reader", List.of(repositoryGrant("team/**", "main"))));

        assertThatCode(() -> requireRepositoryRead(reader, "team/sub/api.v1"))
                .doesNotThrowAnyException();
        assertThatCode(() -> requireBranchFetch(reader, "team/sub/api.v1", "main"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryRead(reader, "other/team/sub/api.v1"))
                .isInstanceOf(OrionSecurityException.class);
        assertThatThrownBy(() -> requireRepositoryWrite(reader, "team/sub/api.v1"))
                .isInstanceOf(OrionSecurityException.class);
        assertThatThrownBy(() -> requireBranchFetch(reader, "team/sub/api.v1", "private"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void wildcardPreservesLiteralPartsAndMatchesZeroOrMoreCharacters() {
        assertThat(matchExpressionValue("**", "team/sub/api.v1")).isTrue();
        assertThat(matchExpressionValue("team/**/api.*", "team/sub/nested/api.v1")).isTrue();
        assertThat(matchExpressionValue("team/api*", "team/api")).isTrue();
        assertThat(matchExpressionValue("team/*/api.v1", "team/sub/api_v1")).isFalse();
        assertThat(matchExpressionValue("team/api[1]", "team/api[1]")).isTrue();
        assertThat(matchExpressionValue("team/api[1]", "team/api1")).isFalse();
    }

    @Test
    public void readAccessRequiresRepositoryGrant() {
        SecurityContext anonymous = SecurityContext.createContext();
        assertThatThrownBy(() -> requireRepositoryRead(anonymous, "project"))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("repository read");

        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("project"))));

        assertThatCode(() -> requireRepositoryRead(reader, "project"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryRead(reader, "other"))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("repository read");
    }

    @Test
    public void readAccessAllowsRepositoryPatternGrant() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("team/*"))));

        assertThatCode(() -> requireRepositoryRead(reader, "team/project"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryRead(reader, "other/project"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    public void createAccessRequiresRepositoryCreateGrant() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("project"))));
        assertThatThrownBy(() -> requireRepositoryCreate(reader, "project"))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("repository create");

        Grant createGrant = repositoryGrantDraft("project")
                .addKey(GrantKey.CREATE, "true")
                .toAccessControl();
        SecurityContext creator = securityContext(new InternalUserImpl("creator", List.of(createGrant)));

        assertThatCode(() -> requireRepositoryCreate(creator, "project"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryCreate(creator, "other"))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("repository create");
    }

    @Test
    public void createAccessAllowsRepositoryPatternGrant() {
        Grant createGrant = repositoryGrantDraft("team/*")
                .addKey(GrantKey.CREATE, "true")
                .toAccessControl();
        SecurityContext creator = securityContext(new InternalUserImpl("creator", List.of(createGrant)));

        assertThatCode(() -> requireRepositoryCreate(creator, "team/project"))
                .doesNotThrowAnyException();
    }

    @Test
    public void writeAccessRequiresRepositoryWriteGrant() {
        Grant repositoryGrant = grantDraft("repository-only")
                .addKey(GrantKey.REPOSITORY, "project")
                .toAccessControl();
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant)));
        assertThatThrownBy(() -> requireRepositoryWrite(reader, "project"))
                .isInstanceOf(OrionSecurityException.class);

        Grant writeGrant = grantDraft("write")
                .addKey(GrantKey.REPOSITORY, "project")
                .addKey(GrantKey.READ_WRITE, "true")
                .toAccessControl();
        SecurityContext writer = securityContext(new InternalUserImpl("writer", List.of(writeGrant)));

        assertThatCode(() -> requireRepositoryWrite(writer, "project"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryWrite(writer, "other"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void operationGrantsRequireCanonicalTrueValue() {
        for (String value : List.of("false", "enabled")) {
            Grant writeGrant = grantDraft("write")
                    .addKey(GrantKey.REPOSITORY, "project")
                    .addKey(GrantKey.READ_WRITE, value)
                    .toAccessControl();
            SecurityContext writer = securityContext(new InternalUserImpl("writer", List.of(writeGrant)));
            assertThat(RepositoryAccessRules.write().evaluate(writer, RepositoryResource.of("project")).allowed())
                    .as("READ_WRITE=%s", value).isFalse();

            Grant adminGrant = grantDraft("admin").addKey(GrantKey.ADMIN, value).toAccessControl();
            SecurityContext admin = securityContext(new InternalUserImpl("admin", List.of(adminGrant)));
            assertThat(ApplicationAccessRules.admin().evaluate(admin,
                    ApplicationAdminResource.applicationAdmin()).allowed()).as("ADMIN=%s", value).isFalse();
        }
    }

    @Test
    public void forceAccessRequiresRepositoryForceGrant() {
        Grant writeGrant = grantDraft("write")
                .addKey(GrantKey.REPOSITORY, "project")
                .addKey(GrantKey.READ_WRITE, "true")
                .toAccessControl();
        SecurityContext writer = securityContext(new InternalUserImpl("writer", List.of(writeGrant)));
        assertThatThrownBy(() -> requireRepositoryForce(writer, "project"))
                .isInstanceOf(OrionSecurityException.class);

        Grant forceGrant = grantDraft("force")
                .addKey(GrantKey.REPOSITORY, "project")
                .addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.FORCE, "true")
                .toAccessControl();
        SecurityContext forceWriter = securityContext(new InternalUserImpl("force-writer", List.of(forceGrant)));

        assertThatCode(() -> requireRepositoryForce(forceWriter, "project"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireRepositoryForce(forceWriter, "other"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    public void shutdownRequiresShutdownGrant() {
        SecurityContext regular = securityContext(new InternalUserImpl("regular", List.of()));
        assertThatThrownBy(() -> requireApplicationShutdown(regular))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("application shutdown");

        Grant shutdownGrant = grantDraft("shutdown")
                .addKey(GrantKey.SHUTDOWN, "true")
                .toAccessControl();
        SecurityContext operator = securityContext(new InternalUserImpl("operator", List.of(shutdownGrant)));

        assertThatCode(() -> requireApplicationShutdown(operator))
                .doesNotThrowAnyException();
    }

    @Test
    public void adminRequiresAdminGrant() {
        SecurityContext regular = securityContext(new InternalUserImpl("regular", List.of()));
        assertThatThrownBy(() -> requireApplicationAdmin(regular))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("application admin");

        Grant adminGrant = grantDraft("admin")
                .addKey(GrantKey.ADMIN, "true")
                .toAccessControl();
        SecurityContext admin = securityContext(new InternalUserImpl("admin", List.of(adminGrant)));

        assertThatCode(() -> requireApplicationAdmin(admin))
                .doesNotThrowAnyException();
    }

    @Test
    void authenticatedUserCheckDeniesAnonymousContext() {
        assertThatThrownBy(() -> requireAuthenticatedUser(SecurityContext.createContext()))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("authenticated user");
    }

    @Test
    void authenticatedUserCheckDeniesAnonymousInternalUser() {
        SecurityContext context = securityContext(new InternalUserImpl(null, List.of()));

        assertThatThrownBy(() -> requireAuthenticatedUser(context))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("authenticated user");
    }

    @Test
    void authenticatedUserCheckAllowsNamedUserWithoutGrants() {
        SecurityContext context = securityContext(new InternalUserImpl("reader", List.of()));

        assertThatCode(() -> requireAuthenticatedUser(context))
                .doesNotThrowAnyException();
    }

    @Test
    void localConnectionCheckAllowsLoopbackAddresses() {
        SecurityContext context = SecurityContext.createContext();

        assertThatCode(() -> requireLocalConnection(context, new InetSocketAddress("127.0.0.1", 22)))
                .doesNotThrowAnyException();
        assertThatCode(() -> requireLocalConnection(context, new InetSocketAddress("::1", 22)))
                .doesNotThrowAnyException();
    }

    @Test
    void localConnectionCheckDeniesRemoteUnresolvedAndNonInetAddresses() {
        SecurityContext context = SecurityContext.createContext();

        assertThatThrownBy(() -> requireLocalConnection(context, new InetSocketAddress("8.8.8.8", 22)))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("local connection");
        assertThatThrownBy(() -> requireLocalConnection(context, InetSocketAddress.createUnresolved("localhost", 22)))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("local connection");
        assertThatThrownBy(() -> requireLocalConnection(context, new TestSocketAddress()))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("local connection");
        assertThatThrownBy(() -> requireLocalConnection(context, null))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("local connection");
    }

    @Test
    void resourceHierarchySeparatesRootResourcesFromNestedResources() {
        RepositoryResource repository = RepositoryResource.of("project");
        BranchResource branchResource = BranchResource.of(repository, "master");

        assertThat(repository)
                .isInstanceOf(RootResource.class)
                .isNotInstanceOf(NestedResource.class);
        assertThat(ApplicationShutdownResource.applicationShutdown())
                .isInstanceOf(RootResource.class)
                .isNotInstanceOf(NestedResource.class);
        assertThat(ApplicationAdminResource.applicationAdmin())
                .isInstanceOf(RootResource.class)
                .isNotInstanceOf(NestedResource.class);
        assertThat(ClientConnectionResource.of(new TestSocketAddress()))
                .isInstanceOf(RootResource.class)
                .isNotInstanceOf(NestedResource.class);
        assertThat(branchResource)
                .isInstanceOf(NestedResource.class)
                .isNotInstanceOf(RootResource.class);
        assertThat(branchResource.parentResource()).isEqualTo(repository);
    }

    @Test
    void forceUsesItsOwnBranchGrantsWithoutBorrowingReadOrWriteBranches() {
        Grant write = repositoryGrantDraft("project").addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.BRANCH, "*").toAccessControl();
        Grant force = repositoryGrantDraft("project").addKey(GrantKey.FORCE, "true")
                .addKey(GrantKey.BRANCH, "dev").toAccessControl();
        SecurityContext user = securityContext(new InternalUserImpl("writer",
                List.of(write, force, repositoryGrant("project", "main"))));
        RepositoryResource repository = RepositoryResource.of("project");

        assertThat(BranchAccessRules.force().evaluate(user, BranchResource.of(repository, "dev")).allowed())
                .isTrue();
        assertThat(BranchAccessRules.force().evaluate(user, BranchResource.of(repository, "main")).allowed())
                .isFalse();
        assertThat(BranchAccessRules.force().evaluate(user,
                BranchResource.of(RepositoryResource.of("other"), "dev")).allowed()).isFalse();
        assertThatCode(() -> requireBranchPush(user, "project", "main")).doesNotThrowAnyException();
        SecurityContext withoutForce = securityContext(new InternalUserImpl("writer", List.of(write)));
        assertThat(BranchAccessRules.force().evaluate(withoutForce, BranchResource.of(repository, "dev"))
                .allowed()).isFalse();
    }

    @Test
    void unqualifiedAndWildcardForceGrantsPermitEveryBranch() {
        Grant write = repositoryGrantDraft("project").addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.BRANCH, "dev").toAccessControl();
        for (String branch : List.of("", "*")) {
            GrantFixture force = repositoryGrantDraft("project").addKey(GrantKey.FORCE, "true");
            if (!branch.isEmpty()) force.addKey(GrantKey.BRANCH, branch);
            SecurityContext user = securityContext(new InternalUserImpl("writer",
                    List.of(write, force.toAccessControl())));
            assertThat(BranchAccessRules.force().evaluate(user,
                    BranchResource.of(RepositoryResource.of("project"), "main")).allowed()).isTrue();
        }
    }

    @Test
    void unrestrictedReadRejectsBranchRestrictionsEvenAlongsideAnUnqualifiedGrant() {
        RepositoryResource repository = RepositoryResource.of("project");
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(
                repositoryGrant("project"), repositoryGrant("project", "main"))));

        assertThat(RepositoryAccessRules.read().evaluate(reader, repository).allowed()).isTrue();
        assertThat(RepositoryAccessRules.readUnrestricted().evaluate(reader, repository).allowed()).isFalse();
        assertThat(RepositoryAccessRules.readUnrestricted()
                .evaluate(SecurityContext.createContext(), repository).allowed()).isFalse();
    }

    @Test
    void unrestrictedReadPreservesUnqualifiedAndWildcardReadAccess() {
        RepositoryResource repository = RepositoryResource.of("project");
        for (List<Grant> grants : List.of(
                List.of(repositoryGrant("project")),
                List.of(repositoryGrant("project", "*"), repositoryGrant("project", "main")),
                List.of(repositoryGrant("project"), repositoryGrant("other", "main")))) {
            SecurityContext reader = securityContext(new InternalUserImpl("reader", grants));
            assertThat(RepositoryAccessRules.readUnrestricted().evaluate(reader, repository).allowed())
                    .isTrue();
        }
    }

    @Test
    void branchAccessAllowsRepositoryGrantWithoutBranchRestriction() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("project"))));

        assertThatCode(() -> requireBranchFetch(reader, "project", "master"))
                .doesNotThrowAnyException();
    }

    @Test
    void branchAccessRequiresParentRepositoryGrant() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("other", "master"))));

        assertThatThrownBy(() -> requireBranchFetch(reader, "project", "master"))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("parent repository read denied");
    }

    @Test
    void branchAccessAllowsWildcardBranchGrant() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("project", "*"))));

        assertThatCode(() -> requireBranchFetch(reader, "project", "feature"))
                .doesNotThrowAnyException();
    }

    @Test
    void branchAccessEvaluatesBranchRestrictionInsideWildcardRepositoryGrant() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("**", "master"))));

        assertThatCode(() -> requireBranchFetch(reader, "project", "master"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireBranchFetch(reader, "project", "feature"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void branchAccessDeniesBranchOutsideGrant() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("project", "master"))));

        assertThatThrownBy(() -> requireBranchFetch(reader, "project", "feature"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void branchPushRequiresParentRepositoryWriteGrant() {
        SecurityContext reader = securityContext(new InternalUserImpl("reader", List.of(repositoryGrant("project", "master"))));

        assertThatThrownBy(() -> requireBranchPush(reader, "project", "master"))
                .isInstanceOf(OrionSecurityException.class)
                .hasMessageContaining("parent repository write denied");
    }

    @Test
    void branchPushAllowsGrantedBranchAndDeniesOtherBranches() {
        Grant grant = repositoryGrantDraft("project")
                .addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.BRANCH, "master")
                .toAccessControl();
        SecurityContext writer = securityContext(new InternalUserImpl("writer", List.of(grant)));

        assertThatCode(() -> requireBranchPush(writer, "project", "master"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> requireBranchPush(writer, "project", "feature"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void readOnlyBranchGrantDoesNotExpandPushBranches() {
        Grant write = repositoryGrantDraft("project")
                .addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.BRANCH, "dev")
                .toAccessControl();
        SecurityContext user = securityContext(new InternalUserImpl(
                "developer", List.of(write, repositoryGrant("project", "main"))));

        assertThatCode(() -> requireBranchPush(user, "project", "dev")).doesNotThrowAnyException();
        assertThatCode(() -> requireBranchFetch(user, "project", "main")).doesNotThrowAnyException();
        assertThatThrownBy(() -> requireBranchPush(user, "project", "main"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void readOnlyWildcardDoesNotExpandPushBranches() {
        Grant write = repositoryGrantDraft("team/**")
                .addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.BRANCH, "dev")
                .toAccessControl();
        SecurityContext user = securityContext(new InternalUserImpl(
                "developer", List.of(write, repositoryGrant("team/**", "*"))));

        assertThatCode(() -> requireBranchFetch(user, "team/sub/api", "main")).doesNotThrowAnyException();
        assertThatCode(() -> requireBranchPush(user, "team/sub/api", "dev")).doesNotThrowAnyException();
        assertThatThrownBy(() -> requireBranchPush(user, "team/sub/api", "main"))
                .isInstanceOf(OrionSecurityException.class);
    }

    @Test
    void readOnlyBranchRestrictionDoesNotNarrowUnrestrictedWriteGrant() {
        Grant write = repositoryGrantDraft("project")
                .addKey(GrantKey.READ_WRITE, "true")
                .toAccessControl();
        SecurityContext user = securityContext(new InternalUserImpl(
                "developer", List.of(write, repositoryGrant("project", "main"))));

        assertThatCode(() -> requireBranchPush(user, "project", "dev")).doesNotThrowAnyException();
    }

    @Test
    void writeBranchRestrictionsRetainTheirExistingCombinationPolicy() {
        Grant unrestricted = repositoryGrantDraft("project")
                .addKey(GrantKey.READ_WRITE, "true")
                .toAccessControl();
        Grant restricted = repositoryGrantDraft("project")
                .addKey(GrantKey.READ_WRITE, "true")
                .addKey(GrantKey.BRANCH, "dev")
                .toAccessControl();
        SecurityContext user = securityContext(new InternalUserImpl(
                "developer", List.of(unrestricted, restricted)));

        assertThatCode(() -> requireBranchPush(user, "project", "dev")).doesNotThrowAnyException();
        assertThatThrownBy(() -> requireBranchPush(user, "project", "main"))
                .isInstanceOf(OrionSecurityException.class);
    }

    private static void requireRepositoryCreate(SecurityContext securityContext, String repositoryName) throws OrionSecurityException {
        accessEnforcer().require(securityContext, RepositoryResource.of(repositoryName), RepositoryAccessRules.create());
    }

    private static void requireRepositoryRead(SecurityContext securityContext, String repositoryName) throws OrionSecurityException {
        accessEnforcer().require(securityContext, RepositoryResource.of(repositoryName), RepositoryAccessRules.read());
    }

    private static void requireRepositoryWrite(SecurityContext securityContext, String repositoryName) throws OrionSecurityException {
        accessEnforcer().require(securityContext, RepositoryResource.of(repositoryName), RepositoryAccessRules.write());
    }

    private static void requireRepositoryForce(SecurityContext securityContext, String repositoryName) throws OrionSecurityException {
        accessEnforcer().require(securityContext, RepositoryResource.of(repositoryName), RepositoryAccessRules.force());
    }

    private static void requireBranchFetch(SecurityContext securityContext, String repositoryName, String branchName) throws OrionSecurityException {
        RepositoryResource repository = RepositoryResource.of(repositoryName);
        accessEnforcer().require(securityContext, BranchResource.of(repository, branchName), BranchAccessRules.fetch());
    }

    private static void requireBranchPush(SecurityContext securityContext, String repositoryName, String branchName) throws OrionSecurityException {
        RepositoryResource repository = RepositoryResource.of(repositoryName);
        accessEnforcer().require(securityContext, BranchResource.of(repository, branchName), BranchAccessRules.push());
    }

    private static void requireApplicationShutdown(SecurityContext securityContext) throws OrionSecurityException {
        accessEnforcer().require(securityContext, ApplicationShutdownResource.applicationShutdown(), ApplicationAccessRules.shutdown());
    }

    private static void requireApplicationAdmin(SecurityContext securityContext) throws OrionSecurityException {
        accessEnforcer().require(securityContext, ApplicationAdminResource.applicationAdmin(), ApplicationAccessRules.admin());
    }

    private static void requireAuthenticatedUser(SecurityContext securityContext) throws OrionSecurityException {
        accessEnforcer().require(securityContext, SubjectAccessRules.authenticated());
    }

    private static void requireLocalConnection(SecurityContext securityContext, SocketAddress remoteAddress) throws OrionSecurityException {
        accessEnforcer().require(securityContext, ClientConnectionResource.of(remoteAddress), ConnectionAccessRules.localOnly());
    }

    private static Grant repositoryGrant(String repositoryName) {
        return repositoryGrantDraft(repositoryName).toAccessControl();
    }

    private static Grant repositoryGrant(String repositoryName, String branchName) {
        return repositoryGrantDraft(repositoryName)
                .addKey(GrantKey.BRANCH, branchName)
                .toAccessControl();
    }

    private static GrantFixture repositoryGrantDraft(String repositoryName) {
        return grantDraft("repository")
                .addKey(GrantKey.REPOSITORY, repositoryName);
    }

    private static GrantFixture grantDraft(String id) {
        return new GrantFixture(id);
    }

    private static final class GrantFixture {
        private final String id;
        private final java.util.List<GrantExpression> info = new java.util.ArrayList<>();

        private GrantFixture(String id) {
            this.id = id;
        }

        GrantFixture addKey(GrantKey key, String value) {
            info.add(new GrantExpression(key, value));
            return this;
        }

        Grant toAccessControl() {
            return new Grant(id, info);
        }
    }

    private static SecurityContext securityContext(InternalUserImpl userIdentity) {
        return SecurityContext.createContext().withUserIdentity(userIdentity);
    }

    private static final class TestSocketAddress extends SocketAddress {
    }

}
