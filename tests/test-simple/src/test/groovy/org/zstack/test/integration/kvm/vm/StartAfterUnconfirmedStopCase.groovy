package org.zstack.test.integration.kvm.vm

import org.springframework.http.HttpEntity
import org.zstack.compute.vm.StopVmGC
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.gc.GCStatus
import org.zstack.header.Constants
import org.zstack.header.message.MessageReply
import org.zstack.header.vm.StopVmInstanceMsg
import org.zstack.header.vm.StopVmType
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.sdk.HostInventory
import org.zstack.sdk.InstanceOfferingInventory
import org.zstack.sdk.StartVmInstanceAction
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.kvm.Env
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.HttpError
import org.zstack.testlib.SubCase

/**
 * Records what happens to a VM whose stop command never reached its host:
 * whether it can start on a second host, and what the queued stop does later.
 */
class StartAfterUnconfirmedStopCase extends SubCase {
    EnvSpec env
    CloudBus bus
    HostInventory host1
    HostInventory host2

    // "vmUuid@hostUuid" of commands that the simulated hosts carried out
    List<String> stopped = Collections.synchronizedList([])
    List<String> started = Collections.synchronizedList([])
    Set<String> unreachable = Collections.synchronizedSet(new HashSet<String>())
    File results = new File(System.getProperty("user.dir"), "unconfirmed-stop-results.txt")

    @Override
    void setup() { useSpring(KvmTest.springSpec) }

    @Override
    void environment() { env = Env.oneVmTwoHostNfsEnv() }

    void record(String name, Object value) {
        results << "${name}: ${value}\n"
        logger.info("RESULT ${name}: ${value}")
    }

    VmInstanceVO vo(String uuid) { return dbFindByUuid(uuid, VmInstanceVO.class) }

    static String hostOf(HttpEntity<String> e) {
        return e.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
    }

    boolean startOnHost2(String vmUuid) {
        def action = new StartVmInstanceAction(uuid: vmUuid, hostUuid: host2.uuid, sessionId: adminSession())
        def res = action.call()
        if (res.error != null) {
            record("start-error", res.error.details)
        }
        return res.error == null
    }

    void testQueuedStop(VmInstanceInventory vm) {
        unreachable.add(host1.uuid)
        StopVmInstanceMsg msg = new StopVmInstanceMsg()
        msg.vmInstanceUuid = vm.uuid
        msg.gcOnFailure = true
        msg.type = StopVmType.cold.toString()
        bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, vm.uuid)
        MessageReply reply = bus.call(msg)

        record("queued.stop-reported-success", reply.success)
        record("queued.stop-carried-out", stopped.contains("${vm.uuid}@${host1.uuid}".toString()))
        record("queued.state-after-stop", vo(vm.uuid).state)

        started.clear()
        record("queued.start-on-host2-accepted", startOnHost2(vm.uuid))
        record("queued.started-on-host2", started.contains("${vm.uuid}@${host2.uuid}".toString()))
        record("queued.host1-stopped-before-start", stopped.contains("${vm.uuid}@${host1.uuid}".toString()))
        record("queued.state-while-on-host2", "${vo(vm.uuid).state} on ${vo(vm.uuid).hostUuid == host2.uuid ? 'host2' : vo(vm.uuid).hostUuid}")

        // host1 answers again and the queued stop runs
        unreachable.clear()
        def job = queryGCJob { conditions = ["context~=%${vm.uuid}%", "runnerClass=${StopVmGC.name}"] }[0]
        triggerGCJob { uuid = job.uuid }
        retryInSecs {
            assert queryGCJob { conditions = ["uuid=${job.uuid}"] }[0].status == GCStatus.Done.toString()
        }
        record("queued.late-stop-sent-to-host1", stopped.contains("${vm.uuid}@${host1.uuid}".toString()))
        record("queued.late-stop-sent-to-host2", stopped.contains("${vm.uuid}@${host2.uuid}".toString()))
        record("queued.state-after-late-stop", vo(vm.uuid).state)
        deleteGCJob { uuid = job.uuid }
    }

    void testHostDeleted(VmInstanceInventory template) {
        VmInstanceInventory vm = createVmInstance {
            name = "vm-on-deleted-host"
            instanceOfferingUuid = (env.inventoryByName("instanceOffering") as InstanceOfferingInventory).uuid
            imageUuid = template.imageUuid
            l3NetworkUuids = [template.defaultL3NetworkUuid]
            hostUuid = host1.uuid
        } as VmInstanceInventory

        unreachable.add(host1.uuid)
        started.clear()
        stopped.clear()
        deleteHost { uuid = host1.uuid }
        record("deleted.state-after-delete", vo(vm.uuid).state)
        retryInSecs {
            assert queryGCJob { conditions = ["context~=%${vm.uuid}%", "runnerClass=${StopVmGC.name}"] }[0].status == GCStatus.Done.toString()
        }
        record("deleted.stop-ever-carried-out", stopped.any { it.startsWith(vm.uuid) })
        record("deleted.start-on-host2-accepted", startOnHost2(vm.uuid))
        record("deleted.started-on-host2", started.contains("${vm.uuid}@${host2.uuid}".toString()))
    }

    @Override
    void test() {
        bus = bean(CloudBus.class)
        results.delete()
        env.create {
            host1 = env.inventoryByName("host1") as HostInventory
            host2 = env.inventoryByName("host2") as HostInventory
            env.afterSimulator(KVMConstant.KVM_STOP_VM_PATH) { rsp, HttpEntity<String> e ->
                def cmd = json(e.body, KVMAgentCommands.StopVmCmd.class)
                if (unreachable.contains(hostOf(e))) {
                    throw new HttpError(403, "simulated: host cannot be reached")
                }
                stopped.add("${cmd.uuid}@${hostOf(e)}".toString())
                return rsp
            }
            env.afterSimulator(KVMConstant.KVM_START_VM_PATH) { rsp, HttpEntity<String> e ->
                def cmd = json(e.body, KVMAgentCommands.StartVmCmd.class)
                started.add("${cmd.vmInstanceUuid}@${hostOf(e)}".toString())
                return rsp
            }
            VmInstanceInventory vm = env.inventoryByName("vm") as VmInstanceInventory
            testQueuedStop(vm)
            testHostDeleted(vm)
            record("finished", true)
        }
    }

    @Override
    void clean() {
        unreachable.clear()
        env.delete()
    }
}
