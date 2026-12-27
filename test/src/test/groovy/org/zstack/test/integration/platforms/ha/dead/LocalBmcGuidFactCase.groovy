package org.zstack.test.integration.platforms.ha.dead

import org.zstack.kvm.KVMAgentCommands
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
        def responseType = KVMAgentCommands.HostFactResponse.class
        assert JSONObjectUtil.toObject('{}', responseType).getBmcGuid() == 'unknown'
        assert JSONObjectUtil.toObject('{"bmcGuid":"12345678-ABCD-1234-1234-123456789ABC"}', responseType).getBmcGuid() == '12345678-abcd-1234-1234-123456789abc'
        ['00000000-0000-0000-0000-000000000000', 'ffffffff-ffff-ffff-ffff-ffffffffffff', 'invalid', ''].each {
            def response = new KVMAgentCommands.HostFactResponse()
            response.setBmcGuid(it)
            assert response.getBmcGuid() == 'unknown'
        }
    }

    @Override
    void clean() {
    }
}
