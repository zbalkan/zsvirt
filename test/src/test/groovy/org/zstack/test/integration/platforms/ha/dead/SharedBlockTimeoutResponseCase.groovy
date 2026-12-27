package org.zstack.test.integration.platforms.ha.dead

import org.zstack.storage.primary.sharedblock.SharedBlockKvmCommands
import org.zstack.storage.primary.sharedblock.SharedBlockLeaseReadiness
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
        testReadinessPolicy()
        def responseType = SharedBlockKvmCommands.ConnectRsp.class
        assert JSONObjectUtil.toObject('{}', responseType).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":null}', responseType).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":60}', responseType).runningWatchdogFireTimeout == 60L
    }

    void testReadinessPolicy() {
        Set<String> clusters = ['cluster1', 'cluster2'] as Set
        Set<String> hosts = ['host1', 'host2'] as Set
        Map<String, Long> configured = [cluster1: 60L, cluster2: 60L]
        Map<String, Long> running = [host1: 60L, host2: 60L]

        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, running, true) == SharedBlockLeaseReadiness.Result.READY
        assert SharedBlockLeaseReadiness.evaluate(clusters, [cluster1: 60L], hosts, running, true) == SharedBlockLeaseReadiness.Result.UNKNOWN_CONFIGURATION
        assert SharedBlockLeaseReadiness.evaluate(clusters, [cluster1: 60L, cluster2: 301L], hosts, running, true) == SharedBlockLeaseReadiness.Result.INVALID_TIMEOUT
        assert SharedBlockLeaseReadiness.evaluate(clusters, [cluster1: 60L, cluster2: 90L], hosts, running, true) == SharedBlockLeaseReadiness.Result.MIXED_CLUSTER_TIMEOUT
        assert SharedBlockLeaseReadiness.evaluate(clusters, [cluster1: 29L, cluster2: 29L], hosts, running, true) == SharedBlockLeaseReadiness.Result.INSUFFICIENT_TIMEOUT
        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, [host1: 60L], true) == SharedBlockLeaseReadiness.Result.UNKNOWN_RUNTIME
        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, [host1: 60L, host2: null], true) == SharedBlockLeaseReadiness.Result.UNKNOWN_RUNTIME
        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, [host1: 60L, host2: 30L], true) == SharedBlockLeaseReadiness.Result.RUNTIME_MISMATCH
        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, [host1: 60L, host2: 90L], true) == SharedBlockLeaseReadiness.Result.RUNTIME_MISMATCH
        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, [] as Set, [:], true) == SharedBlockLeaseReadiness.Result.UNKNOWN_RUNTIME
    }

    @Override
    void clean() {
    }
}
