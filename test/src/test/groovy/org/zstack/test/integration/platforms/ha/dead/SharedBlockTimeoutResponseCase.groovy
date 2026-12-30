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
        testTimeoutCommandContract()
        testTopologySnapshot()
        def responseType = SharedBlockKvmCommands.ConnectRsp.class
        assert JSONObjectUtil.toObject('{}', responseType).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":null}', responseType).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":60}', responseType).runningWatchdogFireTimeout == 60L
    }

    void testTimeoutCommandContract() {
        [SharedBlockKvmCommands.ConnectCmd.class, SharedBlockKvmCommands.TakeoverCmd.class].each { type ->
            def legacy = JSONObjectUtil.toObject('{}', type)
            assert legacy.watchdogFireTimeout == null
            assert !legacy.requireWatchdogTimeoutMatch
            def command = type.newInstance()
            command.watchdogFireTimeout = 60L
            command.requireWatchdogTimeoutMatch = true
            def copy = JSONObjectUtil.toObject(JSONObjectUtil.toJsonString(command), type)
            assert copy.watchdogFireTimeout == 60L
            assert copy.requireWatchdogTimeoutMatch
        }
        def type = SharedBlockKvmCommands.TakeoverRsp.class
        assert JSONObjectUtil.toObject('{}', type).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":60}', type).runningWatchdogFireTimeout == 60L
    }

    void testTopologySnapshot() {
        Set<String> clusters = ['a', 'b'] as Set
        Set<String> hosts = ['h1', 'h2', 'h3'] as Set
        Map<String, Long> matching = [h1: 60L, h2: 60L, h3: 60L]
        def result = SharedBlockLeaseReadiness.Result.class
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, clusters, hosts, 60L, 60L, matching) == result.READY
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, clusters, hosts, 60L, 60L, [h1: 60L, h2: 60L]) == result.UNKNOWN_RUNTIME
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, clusters, hosts, 60L, 60L, [h1: 60L, h2: 60L, h3: 30L]) == result.RUNTIME_MISMATCH
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, ['a'] as Set, hosts, 60L, 60L, matching) == result.TOPOLOGY_CHANGED
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, clusters, ['h1', 'h2', 'h4'] as Set, 60L, 60L, matching) == result.TOPOLOGY_CHANGED
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, clusters, hosts, 60L, 90L, matching) == result.TOPOLOGY_CHANGED
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, clusters, hosts, 60L, 0L, matching) == result.TOPOLOGY_CHANGED
        assert SharedBlockLeaseReadiness.evaluateSnapshot(clusters, hosts, clusters, hosts, 0L, 0L, matching) == result.INVALID_TIMEOUT
        def type = SharedBlockKvmCommands.WatchdogTimeoutRsp.class
        assert JSONObjectUtil.toObject('{}', type).runningWatchdogFireTimeout == null
        assert JSONObjectUtil.toObject('{"runningWatchdogFireTimeout":60}', type).runningWatchdogFireTimeout == 60L
    }

    void testReadinessPolicy() {
        Set<String> clusters = ['cluster1', 'cluster2'] as Set
        Set<String> hosts = ['host1', 'host2'] as Set
        Map<String, Long> configured = [cluster1: 60L, cluster2: 60L]
        Map<String, Long> running = [host1: 60L, host2: 60L]

        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, running, true) == SharedBlockLeaseReadiness.Result.READY
        // Boundaries are evidence checks, not permission to activate a watchdog.
        [30L, 300L].each { value ->
            assert SharedBlockLeaseReadiness.evaluate(clusters, [cluster1: value, cluster2: value], hosts,
                    [host1: value, host2: value], true) == SharedBlockLeaseReadiness.Result.READY
        }
        assert SharedBlockLeaseReadiness.evaluate(clusters, [cluster1: 1L, cluster2: 1L], hosts,
                [host1: 1L, host2: 1L], false) == SharedBlockLeaseReadiness.Result.READY
        assert SharedBlockLeaseReadiness.evaluate(clusters, [cluster1: 0L, cluster2: 0L], hosts, running, false) == SharedBlockLeaseReadiness.Result.INVALID_TIMEOUT
        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, null, true) == SharedBlockLeaseReadiness.Result.UNKNOWN_RUNTIME
        assert SharedBlockLeaseReadiness.evaluate(clusters, configured, hosts, [host1: 60L, host2: 0L], true) == SharedBlockLeaseReadiness.Result.UNKNOWN_RUNTIME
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
