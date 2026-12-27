package org.zstack.test.integration.platforms.ha.dead

import org.zstack.header.host.HostStatus
import org.zstack.header.host.HostVO
import org.zstack.header.vm.HaStartVmInstanceMsg
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.test.integration.platforms.ha.HaTest

import java.util.concurrent.atomic.AtomicBoolean

class HaMultipleDisconnectedHostsCase extends HaPowerOffDeadHostCase {
    @Override
    void environment() {
        env = HaTest.normal(true)
    }

    @Override
    void testVmStartsOnlyAfterHostIsOff() {
        def peer = env.inventoryByName("kvm3")
        AtomicBoolean haChecked = new AtomicBoolean(false)
        notifyWhenReceivedMessage(HaStartVmInstanceMsg.class) { HaStartVmInstanceMsg msg ->
            if (msg.vmInstanceUuid == vm.uuid) {
                haChecked.set(true)
            }
        }

        failPings([host2.uuid])
        retryInSecs(60) {
            assert dbFindByUuid(host2.uuid, HostVO.class).status == HostStatus.Disconnected
        }

        failPings([host1.uuid, host2.uuid])
        retryInSecs(60) {
            assert dbFindByUuid(host1.uuid, HostVO.class).status == HostStatus.Disconnected
            assert dbFindByUuid(peer.uuid, HostVO.class).status == HostStatus.Connected
            assert haChecked.get()
            assert dbFindByUuid(vm.uuid, VmInstanceVO.class).state == VmInstanceState.Unknown
        }
        assert powerOffs.isEmpty()
        assert startedOnHosts.isEmpty()
    }
}
