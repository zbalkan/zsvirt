package org.zstack.test.integration.platforms.ha.dead

import org.springframework.http.HttpEntity
import org.zstack.compute.host.HostGlobalConfig
import org.zstack.compute.host.HostIpmiPowerExecutor
import org.zstack.core.db.SQL
import org.zstack.ha.entity.HaCommands
import org.zstack.ha.header.HaConstants
import org.zstack.ha.header.HaGlobalConfig
import org.zstack.ha.header.VmHaLevel
import org.zstack.header.Constants
import org.zstack.header.host.BmcIdentity
import org.zstack.header.host.HostIpmiVO
import org.zstack.header.host.HostIpmiVO_
import org.zstack.header.host.HostPowerManagementMethod
import org.zstack.header.host.HostPowerStatus
import org.zstack.header.host.ShutdownHostMsg
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.sdk.HostInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.storage.primary.filesystem.AbstractFileSystemHostHeartbeatChecker
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.platforms.ha.HaTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.HttpError
import org.zstack.testlib.SubCase

import java.util.concurrent.TimeUnit

/**
 * kvm1 dies: its heartbeat stops and it does not answer to pings. HA must power it off
 * and wait for the confirmation before the VM starts on kvm2.
 */
class HaPowerOffDeadHostCase extends SubCase {
    EnvSpec env
    HostInventory host1
    HostInventory host2
    VmInstanceInventory vm
    List<ShutdownHostMsg> powerOffs = Collections.synchronizedList([])
    List<String> startedOnHosts = Collections.synchronizedList([])

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        env = HaTest.normal()
    }

    void prepare() {
        host1 = env.inventoryByName("kvm1") as HostInventory
        host2 = env.inventoryByName("kvm2") as HostInventory
        vm = env.inventoryByName("vm") as VmInstanceInventory

        HostGlobalConfig.PING_HOST_INTERVAL.updateValue(1)
        HaGlobalConfig.HOST_CHECK_INTERVAL.updateValue(1)
        HaGlobalConfig.HOST_CHECK_MAX_ATTEMPTS.updateValue(1)
        HaGlobalConfig.HOST_CHECK_SUCCESS_INTERVAL.updateValue(1)
        HaGlobalConfig.HOST_CHECK_SUCCESS_TIMES.updateValue(1)
        HaGlobalConfig.NEVER_STOP_VM_SCAN_INTERVAL.updateValue(3)
        HaGlobalConfig.REQUIRE_STOP_PROOF.updateValue(true)
        HaGlobalConfig.POWER_OFF_DEAD_HOST.updateValue(true)
        HaGlobalConfig.REQUIRE_STORAGE_EVIDENCE.updateValue(true)
        org.zstack.compute.vm.VmGlobalConfig.VM_START_REQUIRE_CONFIRMED_STOP.updateValue(true)
        HostGlobalConfig.DELETION_CHECK_HOST_OFF.updateValue(true)

        SQL.New(HostIpmiVO.class).eq(HostIpmiVO_.uuid, host1.uuid)
                .set(HostIpmiVO_.ipmiAddress, "172.25.10.1")
                .set(HostIpmiVO_.ipmiUsername, "admin")
                .set(HostIpmiVO_.ipmiPassword, "password")
                .update()
        HostIpmiPowerExecutor.setMockedIdentityVerification(BmcIdentity.Verification.VERIFIED)
        HostIpmiPowerExecutor.setMockedPowerStatus(HostPowerStatus.POWER_ON)

        setVmInstanceHaLevel {
            delegate.uuid = vm.uuid
            delegate.level = VmHaLevel.NeverStop.toString()
        }

        env.simulator(AbstractFileSystemHostHeartbeatChecker.FILESYSTEM_CHECK_VMSTATE_PATH) { HttpEntity<String> e ->
            def cmd = json(e.body, AbstractFileSystemHostHeartbeatChecker.CheckFileSystemVmStateCmd.class)
            def rsp = new AbstractFileSystemHostHeartbeatChecker.CheckFileSystemVmStateRsp()
            rsp.result = [(cmd.primaryStorageUuid): false]
            rsp.vmUuids = []
            return rsp
        }
        env.simulator(HaConstants.SCAN_HOST_PATH) {
            def rsp = new HaCommands.ScanRsp()
            rsp.result = HaCommands.ScanRsp.RET_FAILURE
            return rsp
        }
        env.afterSimulator(KVMConstant.KVM_START_VM_PATH) { rsp, HttpEntity<String> e ->
            startedOnHosts.add(e.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID))
            return rsp
        }
        notifyWhenReceivedMessage(ShutdownHostMsg.class) { ShutdownHostMsg msg -> powerOffs.add(msg) }
    }

    void failPings(List<String> hostUuids) {
        env.afterSimulator(KVMConstant.KVM_PING_PATH) { KVMAgentCommands.AgentResponse rsp, HttpEntity<String> e ->
            rsp.success = !hostUuids.contains(json(e.body, KVMAgentCommands.PingCmd).hostUuid)
            return rsp
        }
        // a dead host must not come back when ZStack tries to reconnect it
        env.afterSimulator(KVMConstant.KVM_CONNECT_PATH) { rsp, HttpEntity<String> e ->
            if (hostUuids.contains(json(e.body, KVMAgentCommands.ConnectCmd).hostUuid)) {
                throw new HttpError(503, "on purpose")
            }
            return rsp
        }
    }

    @Override
    void test() {
        env.create {
            prepare()
            testVmStartsOnlyAfterHostIsOff()
        }
    }

    void testVmStartsOnlyAfterHostIsOff() {
        failPings([host1.uuid])

        retryInSecs(60) {
            assert powerOffs.size() >= 1
        }
        assert powerOffs.every { it.uuid == host1.uuid && it.method == HostPowerManagementMethod.IPMI && it.force && it.requireVerifiedBmc }

        // the BMC still reports on
        TimeUnit.SECONDS.sleep(8)
        assert startedOnHosts.isEmpty()
        VmInstanceVO vo = dbFindByUuid(vm.uuid, VmInstanceVO.class)
        assert vo.state == VmInstanceState.Unknown
        assert vo.hostUuid == host1.uuid

        HostIpmiPowerExecutor.setMockedPowerStatus(HostPowerStatus.POWER_OFF)
        retryInSecs(60) {
            VmInstanceVO now = dbFindByUuid(vm.uuid, VmInstanceVO.class)
            assert now.state == VmInstanceState.Running
            assert now.hostUuid == host2.uuid
        }
        assert startedOnHosts == [host2.uuid]
    }

    @Override
    void clean() {
        HostIpmiPowerExecutor.setMockedIdentityVerification(null)
        HostIpmiPowerExecutor.setMockedPowerStatus(null)
        HaGlobalConfig.POWER_OFF_DEAD_HOST.updateValue(false)
        HaGlobalConfig.REQUIRE_STOP_PROOF.updateValue(false)
        env.delete()
    }
}
