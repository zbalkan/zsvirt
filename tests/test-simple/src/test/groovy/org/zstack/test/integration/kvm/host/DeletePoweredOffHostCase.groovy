package org.zstack.test.integration.kvm.host

import org.zstack.compute.host.HostIpmiPowerExecutor
import org.zstack.header.host.BmcIdentity
import org.zstack.header.host.HostPowerStatus
import org.zstack.header.host.HostVO

class DeletePoweredOffHostCase extends DeleteUnreachableHostCase {
    @Override
    void testAllowed() {
        HostIpmiPowerExecutor.setMockedPowerStatus(HostPowerStatus.POWER_OFF)
        try {
            [BmcIdentity.Verification.MISMATCH, BmcIdentity.Verification.UNKNOWN].each {
                HostIpmiPowerExecutor.setMockedIdentityVerification(it)
                assert !deleteHost1("Permissive")
                assert dbFindByUuid(host1.uuid, HostVO.class) != null
            }
            HostIpmiPowerExecutor.setMockedIdentityVerification(BmcIdentity.Verification.VERIFIED)
            assert deleteHost1("Permissive")
            assert dbFindByUuid(host1.uuid, HostVO.class) == null
        } finally {
            HostIpmiPowerExecutor.setMockedIdentityVerification(null)
        }
    }
}
