package org.zstack.test.integration.identity.resource

import org.zstack.core.db.Q
import org.zstack.header.errorcode.SysErrors
import org.zstack.header.identity.role.RolePolicyEffect
import org.zstack.header.identity.role.RolePolicyVO
import org.zstack.header.identity.role.RolePolicyVO_
import org.zstack.header.image.ImageVO
import org.zstack.sdk.AccountInventory
import org.zstack.sdk.ImageInventory
import org.zstack.sdk.SessionInventory
import org.zstack.sdk.UpdateImageAction
import org.zstack.sdk.identity.role.RoleInventory
import org.zstack.test.integration.identity.IdentityTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

class RbacRoleLifecycleCase extends SubCase {
    EnvSpec env

    @Override
    void setup() {
        useSpring(IdentityTest.springSpec)
    }

    @Override
    void environment() {
        env = IdentityTest.oneVmBasicEnv()
    }

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void test() {
        env.create {
            ImageInventory image = env.inventoryByName("image1") as ImageInventory
            AccountInventory account = createAccount {
                delegate.name = "rbac-role-lifecycle"
                delegate.password = "test-password"
            } as AccountInventory
            shareResource {
                delegate.resourceUuids = [image.uuid]
                delegate.accountUuids = [account.uuid]
            }
            SessionInventory session = logInByAccount {
                delegate.accountName = account.name
                delegate.password = "test-password"
            } as SessionInventory

            // Establish that the account cannot modify the test resource without the role.
            String initial = dbFindByUuid(image.uuid, ImageVO.class).description
            assertDenied(session.uuid, image.uuid, "no-role", initial)
            logger.info("E2E F08 control: no role denied; resource unchanged")

            RoleInventory permitted = createRole {
                delegate.name = "rbac-role-positive-control"
                delegate.policies = [".header.image.APIUpdateImageMsg"]
            } as RoleInventory
            attachRoleToAccount {
                delegate.roleUuid = permitted.uuid
                delegate.accountUuid = account.uuid
            }
            UpdateImageAction.Result allowed = updateDescription(session.uuid, image.uuid, "positive-control")
            assert allowed.error == null
            assert dbFindByUuid(image.uuid, ImageVO.class).description == "positive-control"
            logger.info("E2E F08 control: permitted update succeeded; state persisted")
            detachRoleFromAccount {
                delegate.roleUuid = permitted.uuid
                delegate.accountUuid = account.uuid
            }
            assertDenied(session.uuid, image.uuid, "role-removed", "positive-control")
            logger.info("E2E F08 control: detached role denied; resource unchanged")

            RoleInventory restricted = createRole {
                delegate.name = "rbac-role-restricted"
                delegate.policies = [
                        "Exclude: .header.image.APIUpdateImageMsg",
                        ".header.image.* -> " + image.uuid
                ]
            } as RoleInventory
            List<RolePolicyVO> persisted = Q.New(RolePolicyVO.class)
                    .eq(RolePolicyVO_.roleUuid, restricted.uuid).list()
            assert persisted.any { p ->
                p.effect == RolePolicyEffect.Exclude && p.actions == ".header.image.APIUpdateImageMsg"
            }
            assert persisted.any { p ->
                p.effect == RolePolicyEffect.Allow && p.actions == ".header.image.*" &&
                        p.resourceRefs.any { it.resourceUuid == image.uuid }
            }
            logger.info("E2E F08 setup: both policy statements accepted and persisted")

            attachRoleToAccount {
                delegate.roleUuid = restricted.uuid
                delegate.accountUuid = account.uuid
            }
            assertDenied(session.uuid, image.uuid, "restricted-update", "positive-control")
            logger.info("E2E F08 result: restricted update denied; resource unchanged")
        }
    }

    private void assertDenied(String sessionUuid, String imageUuid, String requested, String previous) {
        UpdateImageAction.Result result = updateDescription(sessionUuid, imageUuid, requested)
        String observed = dbFindByUuid(imageUuid, ImageVO.class).description
        logger.info("E2E F08 decision: error=${result.error?.code ?: 'none'}, stateUnchanged=${observed == previous}")
        assert result.error?.code == SysErrors.OPERATION_DENIED.toString()
        assert observed == previous
    }

    private static UpdateImageAction.Result updateDescription(String sessionUuid, String imageUuid, String description) {
        UpdateImageAction action = new UpdateImageAction()
        action.sessionId = sessionUuid
        action.uuid = imageUuid
        action.description = description
        return action.call()
    }
}
