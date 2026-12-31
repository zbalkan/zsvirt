package org.zstack.test.integration.identity.general

import org.zstack.header.identity.role.RolePolicyEffect
import org.zstack.header.identity.role.RolePolicyResourceEffect
import org.zstack.header.identity.role.RolePolicyResourceRefVO
import org.zstack.header.identity.role.RolePolicyVO
import org.zstack.header.zone.APICreateZoneMsg
import org.zstack.identity.rbac.RBACAPIRequestChecker
import org.zstack.identity.rbac.ResourcePolicyChecker
import org.zstack.identity.rbac.ResourcePolicyCheckerFactory
import org.zstack.test.integration.SimpleTest
import org.zstack.testlib.SubCase

class RbacPolicyPrecedenceCase extends SubCase {
    private static final String EXACT = ".header.zone.APICreateZoneMsg"
    private static final String WILDCARD = ".header.zone.*"
    private static final String GLOBAL = ".**"

    @Override
    void setup() {
        useSpring(SimpleTest.springSpec)
    }

    @Override
    void environment() {
    }

    @Override
    void clean() {
    }

    private static RolePolicyVO policy(String action, RolePolicyEffect effect,
                                       String role = "role-a", String type = null, String resource = null) {
        RolePolicyVO result = new RolePolicyVO(roleUuid: role, actions: action, effect: effect, resourceType: type)
        if (resource != null) {
            result.resourceRefs.add(new RolePolicyResourceRefVO(
                    resourceUuid: resource, effect: RolePolicyResourceEffect.Allow))
        }
        return result
    }

    private static class Checker extends RBACAPIRequestChecker {
        boolean decide(List<RolePolicyVO> policies, Set<String> matchingResources) {
            apiClass = APICreateZoneMsg
            apiMessage = new APICreateZoneMsg()

            // Only resource matching is stubbed; sorting, role grouping and evaluation are production code.
            ResourcePolicyCheckerFactory factory = null
            if (matchingResources != null) {
                factory = { params, message ->
                    { RolePolicyVO p ->
                        p.resourceRefs.every { matchingResources.contains(it.resourceUuid) }
                    } as ResourcePolicyChecker
                } as ResourcePolicyCheckerFactory
            }
            def field = RBACAPIRequestChecker.getDeclaredField("resourcePolicyCheckerFactory")
            field.accessible = true
            field.set(this, factory)
            return super.evalStatements(policies)
        }
    }

    @Override
    void test() {
        def allow = RolePolicyEffect.Allow
        def exclude = RolePolicyEffect.Exclude
        Set<String> matched = ["resource-a", "resource-b"] as Set
        Set<String> missed = [] as Set
        List<String> failures = []

        def check = { String name, boolean expected, List<RolePolicyVO> policies, Set<String> resources ->
            boolean actual = new Checker().decide(policies, resources)
            logger.info("RBAC decision ${name}: expected=${expected}, actual=${actual}")
            if (actual != expected) {
                failures.add("${name}: expected=${expected}, actual=${actual}".toString())
            }
        }

        check("no policies", false, [], matched)
        check("unrestricted allow", true, [policy(EXACT, allow)], matched)
        check("unrestricted exclude", false, [policy(EXACT, exclude)], matched)
        check("exact allow over broad exclude", true,
                [policy(GLOBAL, exclude), policy(EXACT, allow)], matched)
        check("exact exclude over broad allow", false,
                [policy(EXACT, exclude), policy(GLOBAL, allow)], matched)
        check("matching scoped allow", true,
                [policy(EXACT, allow, "role-a", "ZoneVO", "resource-a")], matched)
        check("non-matching scoped allow", false,
                [policy(EXACT, allow, "role-a", "ZoneVO", "resource-a")], missed)
        check("scoped allow without matcher", false,
                [policy(EXACT, allow, "role-a", "ZoneVO", "resource-a")], null)
        check("matching scoped allow over broader exclude", true,
                [policy(WILDCARD, exclude), policy(EXACT, allow, "role-a", "ZoneVO", "resource-a")], matched)
        check("non-matching scoped allow before broader exclude", false,
                [policy(WILDCARD, exclude), policy(EXACT, allow, "role-a", "ZoneVO", "resource-a")], missed)
        check("matching multiple resource types", true,
                [policy(EXACT, allow, "role-a", "ZoneVO", "resource-a"),
                 policy(EXACT, allow, "role-a", "ClusterVO", "resource-b")], matched)
        check("non-matching resource type", false,
                [policy(EXACT, allow, "role-a", "ZoneVO", "resource-a"),
                 policy(EXACT, allow, "role-a", "ClusterVO", "resource-b")], ["resource-a"] as Set)
        check("independent role grants permission", true,
                [policy(EXACT, exclude), policy(EXACT, allow, "role-b")], matched)
        check("neither role grants permission", false,
                [policy(EXACT, exclude), policy(EXACT, allow, "role-b", "ZoneVO", "resource-a")], missed)

        // These cases exercise the mixed path with no preceding affirmative decision.
        check("exact exclude before matching scoped wildcard", false,
                [policy(WILDCARD, allow, "role-a", "ZoneVO", "resource-a"), policy(EXACT, exclude)], matched)
        check("exact exclude before non-matching scoped wildcard", false,
                [policy(EXACT, exclude), policy(WILDCARD, allow, "role-a", "ZoneVO", "resource-a")], missed)
        check("exact exclude before scoped wildcard without matcher", false,
                [policy(EXACT, exclude), policy(WILDCARD, allow, "role-a", "ZoneVO", "resource-a")], null)
        check("equal specificity exclude before scoped allow", false,
                [policy(EXACT, allow, "role-a", "ZoneVO", "resource-a"), policy(EXACT, exclude)], matched)

        assert failures.isEmpty(): failures.join("; ")
    }
}
