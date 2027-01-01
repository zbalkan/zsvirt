package org.zstack.ha;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.compute.host.HostIpmiPowerExecutor;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.ha.header.HaGlobalConfig;
import org.zstack.header.core.Completion;
import org.zstack.header.host.CheckVmStateOnHypervisorMsg;
import org.zstack.header.host.CheckVmStateOnHypervisorReply;
import org.zstack.header.host.HostConstant;
import org.zstack.header.host.HostPowerStatus;
import org.zstack.header.host.HostStatus;
import org.zstack.header.host.HostVO;
import org.zstack.header.message.MessageReply;
import org.zstack.header.vm.BeforeHaStartVmInstanceExtensionPoint;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmInstanceVO;

import java.util.Collections;
import java.util.List;

import static org.zstack.core.Platform.operr;

/**
 * Lets HA start a VM only if its previous host is known not to run it any more:
 * the host itself reports the VM as stopped, or its verified BMC reports that the host is off.
 * No answer is not a proof. This runs before HA changes the state of the VM, so a
 * refused VM keeps its recorded state. Eligible HA jobs may retry later.
 */
public class HaStopProofChecker implements BeforeHaStartVmInstanceExtensionPoint {
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private CloudBus bus;

    @Override
    public void beforeHaStartVmInstance(String vmUuid, String judgerClassName, List<String> softAvoidHostUuids, Completion completion) {
        // Automatic fencing is only safe if HA also requires confirmation of the stop.
        if (!HaGlobalConfig.REQUIRE_STOP_PROOF.value(Boolean.class)
                && !HaGlobalConfig.POWER_OFF_DEAD_HOST.value(Boolean.class)) {
            completion.success();
            return;
        }

        VmInstanceVO vm = dbf.findByUuid(vmUuid, VmInstanceVO.class);
        if (vm == null) {
            completion.fail(operr("HA cannot start the VM[uuid:%s], because its record no longer exists", vmUuid));
            return;
        }

        // A recorded state is not independent confirmation that the previous VM stopped.
        String hostUuid = vm.getHostUuid() == null ? vm.getLastHostUuid() : vm.getHostUuid();
        HostVO host = hostUuid == null ? null : dbf.findByUuid(hostUuid, HostVO.class);
        if (host == null) {
            completion.fail(operr("HA cannot start the VM[uuid:%s], because its previous host cannot be established. " +
                    "Verify that the VM is stopped before recovering it manually", vmUuid));
            return;
        }

        if (host.getStatus() != HostStatus.Connected) {
            checkPower(vmUuid, host, completion);
            return;
        }

        CheckVmStateOnHypervisorMsg msg = new CheckVmStateOnHypervisorMsg();
        msg.setVmInstanceUuids(Collections.singletonList(vmUuid));
        msg.setHostUuid(hostUuid);
        bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, hostUuid);
        bus.send(msg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                CheckVmStateOnHypervisorReply stateReply = reply.isSuccess() ? (CheckVmStateOnHypervisorReply) reply : null;
                String state = stateReply != null && stateReply.getStates() != null ? stateReply.getStates().get(vmUuid) : null;
                if (VmInstanceState.Stopped.toString().equals(state)) {
                    completion.success();
                } else if (state != null) {
                    completion.fail(operr("HA cannot start the VM[uuid:%s], because it is in state[%s] on the host[uuid:%s]",
                            vmUuid, state, hostUuid));
                } else {
                    checkPower(vmUuid, host, completion);
                }
            }
        });
    }

    private void checkPower(String vmUuid, HostVO host, Completion completion) {
        HostPowerStatus power = HostIpmiPowerExecutor.getVerifiedPowerStatus(host);
        if (power == HostPowerStatus.POWER_OFF) {
            completion.success();
            return;
        }

        completion.fail(operr("HA cannot start the VM[uuid:%s], because nothing proves that it has stopped on the host[uuid:%s, " +
                "name:%s, status:%s, power:%s]. Reconnect the host or power it off", vmUuid, host.getUuid(), host.getName(), host.getStatus(), power));
    }
}
