package org.zstack.test.integration.kvm.host

import org.zstack.compute.host.HostIpmiPowerExecutor
import org.zstack.header.host.HostPowerStatus
import org.zstack.header.host.HostVO

class DeletePoweredOffHostCase extends DeleteUnreachableHostCase {
    @Override
    void testAllowed() {
        HostIpmiPowerExecutor.setMockedPowerStatus(HostPowerStatus.POWER_OFF)
        assert deleteHost1("Permissive")
        assert dbFindByUuid(host1.uuid, HostVO.class) == null
    }
}
