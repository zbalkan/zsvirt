package org.zstack.test.integration.platforms.ha.dead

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

    @Override
    void clean() {
    }
}
