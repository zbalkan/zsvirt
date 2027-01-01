package org.zstack.test.integration.kvm.host

import org.springframework.http.HttpEntity
import org.zstack.compute.host.HostGlobalConfig
import org.zstack.compute.host.HostIpmiPowerExecutor
import org.zstack.header.host.BmcIdentity
import org.zstack.header.host.HostPowerStatus
import org.zstack.header.host.HostStatus
import org.zstack.header.host.HostVO
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.sdk.DeleteHostAction
import org.zstack.sdk.HostInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.kvm.Env
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

class DeleteUnreachableHostCase extends SubCase {
    EnvSpec env
    HostInventory host1
    VmInstanceInventory vm

    @Override
    void setup() {
        useSpring(KvmTest.springSpec)
    }

    @Override
    void environment() {
        env = Env.oneVmTwoHostNfsEnv()
    }

    boolean deleteHost1(String mode) {
        return new DeleteHostAction(uuid: host1.uuid, deleteMode: mode, sessionId: adminSession()).call().error == null
    }

    @Override
    void test() {
        env.create {
            host1 = env.inventoryByName("host1") as HostInventory
            vm = env.inventoryByName("vm") as VmInstanceInventory
            HostGlobalConfig.DELETION_CHECK_HOST_OFF.updateValue(true)
            HostGlobalConfig.PING_HOST_INTERVAL.updateValue(1)

            env.afterSimulator(KVMConstant.KVM_PING_PATH) { KVMAgentCommands.AgentResponse rsp, HttpEntity<String> e ->
                rsp.success = json(e.body, KVMAgentCommands.PingCmd).hostUuid != host1.uuid
                return rsp
            }
            retryInSecs {
                assert dbFindByUuid(host1.uuid, HostVO.class).status == HostStatus.Disconnected
                assert dbFindByUuid(vm.uuid, VmInstanceVO.class).state == VmInstanceState.Unknown
            }

            testRefusedWithoutProof()
            testAllowed()
        }
    }

    void testRefusedWithoutProof() {
        HostIpmiPowerExecutor.setMockedIdentityVerification(BmcIdentity.Verification.VERIFIED)
        [HostPowerStatus.POWER_ON, HostPowerStatus.POWER_UNKNOWN, HostPowerStatus.UN_CONFIGURED].each {
            HostIpmiPowerExecutor.setMockedPowerStatus(it)
            assert !deleteHost1("Permissive")
            assert dbFindByUuid(host1.uuid, HostVO.class) != null
            assert dbFindByUuid(vm.uuid, VmInstanceVO.class).state == VmInstanceState.Unknown
        }
    }

    void testAllowed() {
        // Enforcing is the administrator's confirmation, whatever the BMC reports
        HostIpmiPowerExecutor.setMockedPowerStatus(HostPowerStatus.POWER_UNKNOWN)
        assert deleteHost1("Enforcing")
        assert dbFindByUuid(host1.uuid, HostVO.class) == null
    }

    @Override
    void clean() {
        HostIpmiPowerExecutor.setMockedIdentityVerification(null)
        HostIpmiPowerExecutor.setMockedPowerStatus(null)
        HostGlobalConfig.DELETION_CHECK_HOST_OFF.updateValue(false)
        HostGlobalConfig.PING_HOST_INTERVAL.resetValue()
        env.delete()
    }
}
