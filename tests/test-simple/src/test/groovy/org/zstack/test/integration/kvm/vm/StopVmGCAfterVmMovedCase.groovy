package org.zstack.test.integration.kvm.vm

import org.springframework.http.HttpEntity
import org.zstack.compute.vm.StopVmGC
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.gc.GCStatus
import org.zstack.header.Constants
import org.zstack.header.message.MessageReply
import org.zstack.header.vm.ChangeVmStateMsg
import org.zstack.header.vm.StopVmInstanceMsg
import org.zstack.header.vm.StopVmType
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.KVMAgentCommands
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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A queued stop belongs to the VM's old host. It must not change the state of
 * a VM that has been started on another host in the meantime.
 */
class StopVmGCAfterVmMovedCase extends SubCase {
    EnvSpec env
    CloudBus bus
    HostInventory host1
    HostInventory host2
    VmInstanceInventory vm

    volatile boolean host1Reachable = true
    volatile CountDownLatch holdStart
    volatile CountDownLatch startReceived
    List<String> stoppedOnHosts = Collections.synchronizedList([])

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
            prepareSimulators()

            testVmAlreadyRunningOnAnotherHost()
            moveVmBackToHost1()
            testVmStillStartingOnAnotherHost()
        }
    }

    static String hostOf(HttpEntity<String> e) {
        return e.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
    }

    void prepareSimulators() {
        env.afterSimulator(KVMConstant.KVM_STOP_VM_PATH) { rsp, HttpEntity<String> e ->
            if (hostOf(e) == host1.uuid && !host1Reachable) {
                throw new HttpError(403, "on purpose")
            }
            stoppedOnHosts.add(hostOf(e))
            return rsp
        }

        env.afterSimulator(KVMConstant.KVM_START_VM_PATH) { rsp, HttpEntity<String> e ->
            if (holdStart != null) {
                startReceived.countDown()
                assert holdStart.await(30, TimeUnit.SECONDS)
            }
            return rsp
        }
    }

    GarbageCollectorInventory stopVmWhenHost1Unreachable() {
        host1Reachable = false
        stoppedOnHosts.clear()

        StopVmInstanceMsg msg = new StopVmInstanceMsg()
        msg.vmInstanceUuid = vm.uuid
        msg.gcOnFailure = true
        msg.type = StopVmType.cold.toString()
        bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, vm.uuid)
        MessageReply reply = bus.call(msg)
        assert reply.success

        assert dbFindByUuid(vm.uuid, VmInstanceVO.class).state == VmInstanceState.Stopped
        assert stoppedOnHosts.isEmpty()
        host1Reachable = true

        return queryGCJob {
            conditions = ["context~=%${vm.uuid}%", "runnerClass=${StopVmGC.name}"]
        }[0]
    }

    void assertGCDoneAndVmRunningOnHost2(GarbageCollectorInventory job) {
        retryInSecs {
            assert queryGCJob { conditions = ["uuid=${job.uuid}"] }[0].status == GCStatus.Done.toString()
        }

        // the old host still gets the stop
        assert stoppedOnHosts == [host1.uuid]

        VmInstanceVO vo = dbFindByUuid(vm.uuid, VmInstanceVO.class)
        assert vo.state == VmInstanceState.Running
        assert vo.hostUuid == host2.uuid

        deleteGCJob {
            uuid = job.uuid
        }
    }

    void testVmAlreadyRunningOnAnotherHost() {
        GarbageCollectorInventory job = stopVmWhenHost1Unreachable()

        startVmInstance {
            uuid = vm.uuid
            hostUuid = host2.uuid
        }

        triggerGCJob {
            uuid = job.uuid
        }

        assertGCDoneAndVmRunningOnHost2(job)
    }

    void moveVmBackToHost1() {
        stopVmInstance {
            uuid = vm.uuid
        }
        startVmInstance {
            uuid = vm.uuid
            hostUuid = host1.uuid
        }
    }

    void testVmStillStartingOnAnotherHost() {
        GarbageCollectorInventory job = stopVmWhenHost1Unreachable()

        startReceived = new CountDownLatch(1)
        holdStart = new CountDownLatch(1)
        CountDownLatch stateChangeReceived = new CountDownLatch(1)
        def cleanup = notifyWhenReceivedMessage(ChangeVmStateMsg.class) { ChangeVmStateMsg msg ->
            if (msg.vmInstanceUuid == vm.uuid) {
                stateChangeReceived.countDown()
            }
        }

        StartVmInstanceAction.Result result = null
        Thread starter = Thread.start {
            result = new StartVmInstanceAction(uuid: vm.uuid, hostUuid: host2.uuid, sessionId: adminSession()).call()
        }

        try {
            assert startReceived.await(30, TimeUnit.SECONDS)
            triggerGCJob {
                uuid = job.uuid
            }
            // the state change now waits behind the start
            assert stateChangeReceived.await(30, TimeUnit.SECONDS)
        } finally {
            holdStart.countDown()
            cleanup()
        }

        starter.join(TimeUnit.SECONDS.toMillis(30))
        assert result != null && result.error == null
        assertGCDoneAndVmRunningOnHost2(job)
    }

    @Override
    void clean() {
        host1Reachable = true
        env.delete()
    }
}
