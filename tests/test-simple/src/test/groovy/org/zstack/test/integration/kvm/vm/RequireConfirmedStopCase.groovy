package org.zstack.test.integration.kvm.vm

import org.springframework.http.HttpEntity
import org.zstack.compute.vm.StopVmGC
import org.zstack.compute.vm.VmGlobalConfig
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.gc.GCStatus
import org.zstack.header.Constants
import org.zstack.header.vm.StopVmInstanceMsg
import org.zstack.header.vm.StopVmType
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.KVMConstant
import org.zstack.sdk.GarbageCollectorInventory
import org.zstack.sdk.HostInventory
import org.zstack.sdk.StartVmInstanceAction
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.kvm.Env
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.HttpError
import org.zstack.testlib.SubCase

class RequireConfirmedStopCase extends SubCase {
    EnvSpec env
    CloudBus bus
    HostInventory host1
    HostInventory host2
    VmInstanceInventory vm

    volatile boolean host1Reachable = true
    List<String> startedOnHosts = Collections.synchronizedList([])

    @Override
    void setup() {
        useSpring(KvmTest.springSpec)
    }

    @Override
    void environment() {
        env = Env.oneVmTwoHostNfsEnv()
    }

    @Override
    void test() {
        bus = bean(CloudBus.class)
        env.create {
            host1 = env.inventoryByName("host1") as HostInventory
            host2 = env.inventoryByName("host2") as HostInventory
            vm = env.inventoryByName("vm") as VmInstanceInventory

            env.afterSimulator(KVMConstant.KVM_STOP_VM_PATH) { rsp, HttpEntity<String> e ->
                if (hostOf(e) == host1.uuid && !host1Reachable) {
                    throw new HttpError(403, "on purpose")
                }
                return rsp
            }
            env.afterSimulator(KVMConstant.KVM_START_VM_PATH) { rsp, HttpEntity<String> e ->
                startedOnHosts.add(hostOf(e))
                return rsp
            }

            testStartAllowedByDefault()
            VmGlobalConfig.VM_START_REQUIRE_CONFIRMED_STOP.updateValue(true)
            testNormalStopAndStart()
            testStartAfterQueuedStopRan()
            testStartAfterJobDeleted()
        }
    }

    static String hostOf(HttpEntity<String> e) {
        return e.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
    }

    boolean startOn(HostInventory host) {
        startedOnHosts.clear()
        def result = new StartVmInstanceAction(uuid: vm.uuid, hostUuid: host.uuid, sessionId: adminSession()).call()
        assert startedOnHosts == (result.error == null ? [host.uuid] : [])
        return result.error == null
    }

    GarbageCollectorInventory queueStopOnHost1() {
        host1Reachable = false
        StopVmInstanceMsg msg = new StopVmInstanceMsg()
        msg.vmInstanceUuid = vm.uuid
        msg.gcOnFailure = true
        msg.type = StopVmType.cold.toString()
        bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, vm.uuid)
        assert bus.call(msg).success
        assert dbFindByUuid(vm.uuid, VmInstanceVO.class).state == VmInstanceState.Stopped

        return queryGCJob {
            conditions = ["context~=%${vm.uuid}%", "runnerClass=${StopVmGC.name}", "status!=${GCStatus.Done}"]
        }[0]
    }

    void backToHost1() {
        host1Reachable = true
        stopVmInstance {
            uuid = vm.uuid
        }
        assert startOn(host1)
    }

    void testStartAllowedByDefault() {
        GarbageCollectorInventory job = queueStopOnHost1()
        assert startOn(host2)
        deleteGCJob {
            uuid = job.uuid
        }
        backToHost1()
    }

    void testNormalStopAndStart() {
        stopVmInstance {
            uuid = vm.uuid
        }
        assert startOn(host2)
        backToHost1()
    }

    void testStartAfterQueuedStopRan() {
        GarbageCollectorInventory job = queueStopOnHost1()
        assert !startOn(host2)
        // the state is unchanged, so the start can be tried again later
        assert dbFindByUuid(vm.uuid, VmInstanceVO.class).state == VmInstanceState.Stopped

        host1Reachable = true
        triggerGCJob {
            uuid = job.uuid
        }
        retryInSecs {
            assert queryGCJob { conditions = ["uuid=${job.uuid}"] }[0].status == GCStatus.Done.toString()
        }
        assert startOn(host2)
        backToHost1()
    }

    void testStartAfterJobDeleted() {
        GarbageCollectorInventory job = queueStopOnHost1()
        assert !startOn(host2)

        // the administrator confirms that the host is off
        deleteGCJob {
            uuid = job.uuid
        }
        assert startOn(host2)
    }

    @Override
    void clean() {
        host1Reachable = true
        VmGlobalConfig.VM_START_REQUIRE_CONFIRMED_STOP.resetValue()
        env.delete()
    }
}
