package org.zstack.test.integration.platforms.ha.dead

import org.zstack.compute.host.HostIpmiPowerExecutor
import org.zstack.header.host.HostVO
import org.zstack.header.tag.SystemTagVO
import org.zstack.kvm.KVMAgentCommands
import org.zstack.header.host.BmcIdentity
import org.zstack.test.integration.ZStackTest
import org.zstack.testlib.SubCase
import org.zstack.utils.gson.JSONObjectUtil

class LocalBmcGuidFactCase extends SubCase {
    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
    }

    @Override
    void test() {
        testVerificationPolicy()
        testGuidOutput()
        testInventoryEvidence()
        def responseType = KVMAgentCommands.HostFactResponse.class
        assert JSONObjectUtil.toObject('{}', responseType).getBmcGuid() == 'unknown'
        assert JSONObjectUtil.toObject('{"bmcGuid":null}', responseType).getBmcGuid() == 'unknown'
        assert JSONObjectUtil.toObject('{"bmcGuid":"FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF"}', responseType).getBmcGuid() == 'unknown'
        assert JSONObjectUtil.toObject('{"bmcGuid":"12345678-ABCD-1234-1234-123456789ABC"}', responseType).getBmcGuid() == '12345678-abcd-1234-1234-123456789abc'
        ['00000000-0000-0000-0000-000000000000', 'ffffffff-ffff-ffff-ffff-ffffffffffff', 'invalid', ''].each {
            def response = new KVMAgentCommands.HostFactResponse()
            response.setBmcGuid(it)
            assert response.getBmcGuid() == 'unknown'
        }
    }

    void testVerificationPolicy() {
        String expected = '12345678-abcd-1234-1234-123456789abc'
        String other = '87654321-abcd-1234-1234-123456789abc'
        assert BmcIdentity.verify(expected, expected.toUpperCase(Locale.ROOT), 1) == BmcIdentity.Verification.VERIFIED
        assert BmcIdentity.verify(expected, other, 1) == BmcIdentity.Verification.MISMATCH
        [0, 2, -1, Long.MAX_VALUE].each { count ->
            assert BmcIdentity.verify(expected, expected, count as long) == BmcIdentity.Verification.UNKNOWN
        }
        [null, '', 'unknown', 'invalid', ' ' + expected, expected + ' ', '00000000-0000-0000-0000-000000000000',
         'ffffffff-ffff-ffff-ffff-ffffffffffff'].each { invalid ->
            assert BmcIdentity.verify(expected, invalid, 1) == BmcIdentity.Verification.UNKNOWN
            assert BmcIdentity.verify(invalid, expected, 1) == BmcIdentity.Verification.UNKNOWN
        }
    }

    void testGuidOutput() {
        String guid = '12345678-abcd-1234-1234-123456789abc'
        assert BmcIdentity.parseGuidOutput("System GUID : ${guid.toUpperCase(Locale.ROOT)}\r\nTimestamp : ignored\r\n") == guid
        assert BmcIdentity.parseGuidOutput(" system guid : ${guid}\n") == guid
        [null, '', 'not a GUID', guid, "System GUID: invalid",
         "System GUID: ${guid}\nSystem GUID: ${guid}",
         "System GUID: ${guid}\nSystem GUID: invalid",
         'System GUID: 00000000-0000-0000-0000-000000000000'].each {
            assert BmcIdentity.parseGuidOutput(it) == BmcIdentity.UNKNOWN
        }
    }

    SystemTagVO identityTag(String host, String guid, boolean inherent = true) {
        SystemTagVO tag = new SystemTagVO()
        tag.resourceUuid = host
        tag.resourceType = HostVO.class.simpleName
        tag.tag = "bmcGuid::${guid}"
        tag.inherent = inherent
        return tag
    }

    void testInventoryEvidence() {
        String expected = '12345678-abcd-1234-1234-123456789abc'
        String other = '87654321-abcd-1234-1234-123456789abc'
        def local = identityTag('host1', expected)
        def unique = [local, identityTag('host2', other)]
        def verified = BmcIdentity.Verification.VERIFIED
        def unknown = BmcIdentity.Verification.UNKNOWN

        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', unique, expected) == verified
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', unique, other) == BmcIdentity.Verification.MISMATCH
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', unique, null) == unknown
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', null, expected) == unknown
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', [], expected) == unknown
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host3', unique, expected) == unknown
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', [identityTag('host1', expected, false)], expected) == unknown
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', [local, identityTag('host2', expected.toUpperCase(Locale.ROOT))], expected) == unknown
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', [local, identityTag('host1', other)], expected) == unknown
        assert HostIpmiPowerExecutor.verifyIdentityEvidence('host1', [identityTag('host1', 'unknown')], expected) == unknown
    }

    @Override
    void clean() {
    }
}
