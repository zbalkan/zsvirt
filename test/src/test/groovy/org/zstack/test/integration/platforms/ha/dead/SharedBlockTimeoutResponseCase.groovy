package org.zstack.test.integration.platforms.ha.dead

import org.zstack.storage.primary.sharedblock.SharedBlockKvmCommands
import org.zstack.test.integration.ZStackTest
import org.zstack.testlib.SubCase
import org.zstack.utils.gson.JSONObjectUtil

class SharedBlockTimeoutResponseCase extends SubCase {
    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
    }

    @Override
    void test() {
        def responseType = SharedBlockKvmCommands.ConnectRsp.class
        assert JSONObjectUtil.toObject('{}', responseType).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":null}', responseType).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":60}', responseType).runningWatchdogFireTimeout == 60L
    }

    @Override
    void clean() {
    }
}
