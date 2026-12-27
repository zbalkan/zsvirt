package org.zstack.compute.vm;

import org.zstack.core.db.Q;
import org.zstack.core.gc.GCStatus;
import org.zstack.core.gc.GarbageCollectorVO;
import org.zstack.core.gc.GarbageCollectorVO_;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.extension.VmInstancePreStartExtensionPoint;

import static org.zstack.core.Platform.operr;

/**
 * A VM is marked as Stopped as soon as its stop is queued for an unreachable host,
 * so it may still be running there. Refuse to start it until the queued stop has run
 * or an administrator has deleted the job.
 */
public class VmPendingStopChecker implements VmInstancePreStartExtensionPoint {
    @Override
    public ErrorCode preStartVm(VmInstanceInventory inv) {
        if (!VmGlobalConfig.VM_START_REQUIRE_CONFIRMED_STOP.value(Boolean.class)) {
            return null;
        }

        GarbageCollectorVO job = Q.New(GarbageCollectorVO.class)
                .eq(GarbageCollectorVO_.runnerClass, StopVmGC.class.getName())
                .like(GarbageCollectorVO_.name, StopVmGC.getGCNamePrefix(inv.getUuid()) + "%")
                .notEq(GarbageCollectorVO_.status, GCStatus.Done)
                .limit(1)
                .find();
        if (job == null) {
            return null;
        }

        return operr("the VM[uuid:%s] may still be running, because an earlier stop has not been confirmed by its host. " +
                "Reconnect the host, or make sure that the host is powered off and then delete the GC job[uuid:%s, name:%s]",
                inv.getUuid(), job.getUuid(), job.getName());
    }
}
