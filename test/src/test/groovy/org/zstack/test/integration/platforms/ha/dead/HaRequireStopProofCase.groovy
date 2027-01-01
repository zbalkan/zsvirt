package org.zstack.test.integration.platforms.ha.dead

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.springframework.http.HttpEntity
import org.zstack.compute.host.HostGlobalConfig
import org.zstack.compute.host.HostIpmiPowerExecutor
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.db.SQL
import org.zstack.ha.HaStopProofChecker
import org.zstack.ha.header.HaGlobalConfig
import org.zstack.ha.vmboot.HaStartVmJudgers
import org.zstack.header.Constants
import org.zstack.header.core.Completion
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.host.BmcIdentity
import org.zstack.header.host.HostPowerStatus
import org.zstack.header.host.HostStatus
import org.zstack.header.host.HostVO
import org.zstack.header.message.MessageReply
import org.zstack.header.vm.HaStartVmInstanceMsg
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.header.vm.VmInstanceVO_
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.sdk.HostInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.platforms.ha.HaTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

class HaRequireStopProofCase extends SubCase {
    EnvSpec env
    CloudBus bus
    HostInventory host1
    HostInventory host2
    VmInstanceInventory vm

    volatile boolean host1Alive = true
    volatile String stateOnHost1 = null
    List<String> startedOnHosts = Collections.synchronizedList([])

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        env = HaTest.normal()
    }

    static String hostOf(HttpEntity<String> e) {
        return e.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
    }

    boolean haStart() {
        startedOnHosts.clear()
        HaStartVmInstanceMsg msg = new HaStartVmInstanceMsg()
        msg.vmInstanceUuid = vm.uuid
        msg.softAvoidHostUuids = [host1.uuid]
        msg.judgerClassName = HaStartVmJudgers.GeneralJudger.class.name
        msg.haReason = "test"
        bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, vm.uuid)
        MessageReply reply = bus.call(msg)
        return reply.success
    }

    VmInstanceVO vo() {
        return dbFindByUuid(vm.uuid, VmInstanceVO.class)
    }

    @Override
    void test() {
        bus = bean(CloudBus.class)
        env.create {
            host1 = env.inventoryByName("kvm1") as HostInventory
            host2 = env.inventoryByName("kvm2") as HostInventory
            vm = env.inventoryByName("vm") as VmInstanceInventory
            assert vo().hostUuid == host1.uuid

            HostGlobalConfig.PING_HOST_INTERVAL.updateValue(1)
            env.afterSimulator(KVMConstant.KVM_PING_PATH) { KVMAgentCommands.AgentResponse rsp, HttpEntity<String> e ->
                rsp.success = host1Alive || json(e.body, KVMAgentCommands.PingCmd).hostUuid != host1.uuid
                return rsp
            }
            env.afterSimulator(KVMConstant.KVM_START_VM_PATH) { rsp, HttpEntity<String> e ->
                startedOnHosts.add(hostOf(e))
                return rsp
            }
            env.afterSimulator(KVMConstant.KVM_VM_CHECK_STATE) { rsp, HttpEntity<String> e ->
                if (hostOf(e) == host1.uuid && stateOnHost1 != null) {
                    rsp.states = [(vm.uuid): stateOnHost1]
                }
                return rsp
            }

            testStartWithoutProofByDefault()
            HaGlobalConfig.REQUIRE_STOP_PROOF.updateValue(true)
            testMissingVmRecord()
            testRecordedStateNeedsEvidence()
            testConnectedHostStillRunsVm()
            testHostUnreachable()
            testAutomaticFencingRequiresProof()
            testHostPoweredOff()
        }
    }

    void setUnknown() {
        SQL.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid).set(VmInstanceVO_.state, VmInstanceState.Unknown).update()
    }

    void testStartWithoutProofByDefault() {
        HostIpmiPowerExecutor.setMockedPowerStatus(HostPowerStatus.POWER_UNKNOWN)
        setUnknown()
        assert haStart()
        assert startedOnHosts == [host2.uuid]

        stopVmInstance {
            uuid = vm.uuid
        }
        startVmInstance {
            uuid = vm.uuid
            hostUuid = host1.uuid
        }
    }

    void testMissingVmRecord() {
        String missingUuid = UUID.randomUUID().toString().replace("-", "")
        List<ErrorCode> errors = []
        bean(HaStopProofChecker.class).beforeHaStartVmInstance(missingUuid, HaStartVmJudgers.GeneralJudger.class.name,
                [], new Completion(null) {
            @Override
            void success() {
                assert false: "missing VM record must not be accepted"
            }

            @Override
            void fail(ErrorCode error) {
                errors.add(error)
            }
        })
        assert errors.size() == 1
        assert errors[0] != null
    }

    boolean checkStopProof() {
        CountDownLatch finished = new CountDownLatch(1)
        List<Boolean> results = Collections.synchronizedList([])
        bean(HaStopProofChecker.class).beforeHaStartVmInstance(vm.uuid, HaStartVmJudgers.GeneralJudger.class.name,
                [], new Completion(null) {
            @Override
            void success() {
                results.add(true)
                finished.countDown()
            }

            @Override
            void fail(ErrorCode error) {
                results.add(false)
                finished.countDown()
            }
        })
        assert finished.await(20, TimeUnit.SECONDS): "stop-proof check did not complete"
        assert results.size() == 1
        return results[0]
    }

    void testRecordedStateNeedsEvidence() {
        // Modify only simulator inventory; do not start or stop any VM.
        VmInstanceVO original = vo()
        try {
            SQL.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                    .set(VmInstanceVO_.state, VmInstanceState.Stopped)
                    .set(VmInstanceVO_.hostUuid, null)
                    .set(VmInstanceVO_.lastHostUuid, host1.uuid).update()
            stateOnHost1 = KVMConstant.KvmVmState.Running.toString()
            assert !checkStopProof()
            stateOnHost1 = KVMConstant.KvmVmState.Shutdown.toString()
            assert checkStopProof()

            SQL.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                    .set(VmInstanceVO_.lastHostUuid, null).update()
            assert !checkStopProof()
            setUnknown()
            assert !checkStopProof()
        } finally {
            stateOnHost1 = null
            SQL.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                    .set(VmInstanceVO_.state, original.state)
                    .set(VmInstanceVO_.hostUuid, original.hostUuid)
                    .set(VmInstanceVO_.lastHostUuid, original.lastHostUuid).update()
        }
    }

    void testConnectedHostStillRunsVm() {
        setUnknown()
        stateOnHost1 = KVMConstant.KvmVmState.Running.toString()
        assert !haStart()
        assert startedOnHosts.isEmpty()
        assert vo().hostUuid == host1.uuid
        stateOnHost1 = null
    }

    void testHostUnreachable() {
        host1Alive = false
        retryInSecs {
            assert dbFindByUuid(host1.uuid, HostVO.class).status == HostStatus.Disconnected
            assert vo().state == VmInstanceState.Unknown
        }

        HostIpmiPowerExecutor.setMockedIdentityVerification(BmcIdentity.Verification.VERIFIED)
        [HostPowerStatus.POWER_UNKNOWN, HostPowerStatus.POWER_ON, HostPowerStatus.UN_CONFIGURED].each {
            HostIpmiPowerExecutor.setMockedPowerStatus(it)
            assert !haStart()
            assert startedOnHosts.isEmpty()
            // still Unknown on its old host, so HA can try again and nobody can start it by mistake
            assert vo().state == VmInstanceState.Unknown
            assert vo().hostUuid == host1.uuid
        }
    }

    void testAutomaticFencingRequiresProof() {
        HaGlobalConfig.REQUIRE_STOP_PROOF.updateValue(false)
        HaGlobalConfig.POWER_OFF_DEAD_HOST.updateValue(true)
        try {
            [HostPowerStatus.POWER_ON, HostPowerStatus.POWER_UNKNOWN, HostPowerStatus.UN_CONFIGURED].each {
                HostIpmiPowerExecutor.setMockedPowerStatus(it)
                assert !haStart()
                assert startedOnHosts.isEmpty()
                assert vo().state == VmInstanceState.Unknown
                assert vo().hostUuid == host1.uuid
            }
        } finally {
            HaGlobalConfig.POWER_OFF_DEAD_HOST.updateValue(false)
            HaGlobalConfig.REQUIRE_STOP_PROOF.updateValue(true)
        }
    }

    void testHostPoweredOff() {
        HostIpmiPowerExecutor.setMockedPowerStatus(HostPowerStatus.POWER_OFF)
        [BmcIdentity.Verification.MISMATCH, BmcIdentity.Verification.UNKNOWN].each {
            HostIpmiPowerExecutor.setMockedIdentityVerification(it)
            assert !haStart()
            assert startedOnHosts.isEmpty()
            assert vo().state == VmInstanceState.Unknown
        }
        HostIpmiPowerExecutor.setMockedIdentityVerification(BmcIdentity.Verification.VERIFIED)
        assert haStart()
        assert startedOnHosts == [host2.uuid]
        assert vo().state == VmInstanceState.Running
        assert vo().hostUuid == host2.uuid
    }

    @Override
    void clean() {
        host1Alive = true
        HostIpmiPowerExecutor.setMockedIdentityVerification(null)
        HostIpmiPowerExecutor.setMockedPowerStatus(null)
        HaGlobalConfig.REQUIRE_STOP_PROOF.updateValue(false)
        HaGlobalConfig.POWER_OFF_DEAD_HOST.updateValue(false)
        HostGlobalConfig.PING_HOST_INTERVAL.resetValue()
        env.delete()
    }
}
