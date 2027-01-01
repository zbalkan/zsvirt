package org.zstack.test.integration.platforms.ha.dead

import org.springframework.http.HttpEntity
import org.zstack.core.db.SQL
import org.zstack.header.host.HostStatus
import org.zstack.header.host.HostVO
import org.zstack.header.host.HostVO_
import org.zstack.header.Constants
import org.zstack.header.core.FutureReturnValueCompletion
import org.zstack.header.core.ReturnValueCompletion
import org.zstack.header.storage.primary.PrimaryStorageVO
import org.zstack.sdk.HostInventory
import org.zstack.sdk.PrimaryStorageInventory
import org.zstack.storage.primary.sharedblock.SharedBlockGlobalConfig
import org.zstack.storage.primary.sharedblock.SharedBlockKvmBackend
import org.zstack.storage.primary.sharedblock.SharedBlockKvmCommands
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.platforms.ha.HaTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exercise the real asynchronous manager preflight against database topology
 * and simulated agents. NFS supplies only the topology; no VG is required.
 */
class SharedBlockWatchdogTopologyCase extends SubCase {
    EnvSpec env
    SharedBlockKvmBackend backend
    String storageUuid
    String target
    String peer
    Set<String> hosts
    Map<String, Long> timeouts = new ConcurrentHashMap<>()
    Set<String> failedHosts = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>())
    List<String> probes = Collections.synchronizedList([])
    AtomicInteger mutationCalls = new AtomicInteger()

    @Override
    void setup() {
        // Load the real shared-block backend dependencies without changing other HA cases.
        useSpring(makeSpring {
            include(ZStackTest.springSpec)
            include("sharedblock.xml")
        })
    }

    @Override
    void environment() {
        env = HaTest.normal(true)
    }

    @Override
    void test() {
        env.create {
            storageUuid = (env.inventoryByName("nfs") as PrimaryStorageInventory).uuid
            target = (env.inventoryByName("kvm1") as HostInventory).uuid
            peer = (env.inventoryByName("kvm2") as HostInventory).uuid
            hosts = [target, peer, (env.inventoryByName("kvm3") as HostInventory).uuid] as Set
            backend = new SharedBlockKvmBackend(dbFindByUuid(storageUuid, PrimaryStorageVO.class))

            env.simulator(SharedBlockKvmCommands.WATCHDOG_TIMEOUT_PATH) { HttpEntity<String> e ->
                def cmd = json(e.body, SharedBlockKvmCommands.AgentCmd)
                String host = e.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
                assert cmd.hostUuid == host
                assert cmd.vgUuid == storageUuid
                probes.add(host)
                def rsp = new SharedBlockKvmCommands.WatchdogTimeoutRsp()
                if (failedHosts.contains(host)) {
                    rsp.success = false
                    rsp.error = "probe unavailable"
                } else {
                    rsp.runningWatchdogFireTimeout = timeouts[host]
                }
                return rsp
            }
            [SharedBlockKvmCommands.CONNECT_PATH, SharedBlockKvmCommands.TAKEOVER_PATH].each { path ->
                env.simulator(path) { HttpEntity<String> e ->
                    mutationCalls.incrementAndGet()
                    def rsp = new SharedBlockKvmCommands.AgentRsp()
                    rsp.success = false
                    rsp.error = "unexpected storage request in topology test"
                    return rsp
                }
            }

            SharedBlockGlobalConfig.REQUIRED_WATCHDOG_TIMEOUT.updateValue(0L)
            def legacy = invoke("verifyWatchdogTopology", storageUuid, target)
            assert legacy.success
            assert legacy.result == null
            assert probes.isEmpty()

            SharedBlockGlobalConfig.REQUIRED_WATCHDOG_TIMEOUT.updateValue(60L)
            hosts.each { timeouts[it] = 60L }
            def ready = invoke("verifyWatchdogTopology", storageUuid, target)
            assert ready.success : ready.errorCode
            assert ready.result == 60L
            assertFullProbe()

            timeouts[peer] = 30L
            assertRefused(invoke("verifyWatchdogTopology", storageUuid, target), "RUNTIME_MISMATCH")
            assertFullProbe()
            // Verify both actual entry points stop before sending a storage operation.
            assertRefused(invoke("doConnect", target, storageUuid), "RUNTIME_MISMATCH")
            assertFullProbe()
            assertRefused(invoke("takeover", target), "RUNTIME_MISMATCH")
            assertFullProbe()

            timeouts.remove(peer)
            assertRefused(invoke("verifyWatchdogTopology", storageUuid, target), "UNKNOWN_RUNTIME")
            assertFullProbe()
            timeouts[peer] = 60L
            failedHosts.add(peer)
            assertRefused(invoke("verifyWatchdogTopology", storageUuid, target), "UNKNOWN_RUNTIME")
            assertFullProbe()
            failedHosts.clear()
            assert invoke("verifyWatchdogTopology", storageUuid, target).success
            assertFullProbe()
            // The simulator retains a valid runtime report for every host.
            // Vary only the manager's recorded host state; this is not physical
            // fencing or a storage-ownership observation.
            assert dbFindByUuid(peer, HostVO.class).status == HostStatus.Connected
            try {
                setHostStatus(peer, HostStatus.Disconnected)
                assertRefused(invoke("verifyWatchdogTopology", storageUuid, target), "UNKNOWN_RUNTIME")
                assert probes.toSet() == (hosts - peer)
                probes.clear()
            } finally {
                setHostStatus(peer, HostStatus.Connected)
            }
            assert invoke("verifyWatchdogTopology", storageUuid, target).success
            assertFullProbe()

            // The host currently going through connection has a different
            // lifecycle from the other participants. Exercise preflight only.
            assert dbFindByUuid(target, HostVO.class).status == HostStatus.Connected
            try {
                setHostStatus(target, HostStatus.Connecting)
                assert invoke("verifyWatchdogTopology", storageUuid, target).success
                assertFullProbe()
            } finally {
                setHostStatus(target, HostStatus.Connected)
            }

            assert mutationCalls.get() == 0
        }
    }

    void setHostStatus(String host, HostStatus status) {
        SQL.New(HostVO.class).eq(HostVO_.uuid, host)
                .set(HostVO_.status, status).update()
        assert dbFindByUuid(host, HostVO.class).status == status
    }

    FutureReturnValueCompletion invoke(String name, String... args) {
        Class[] parameterTypes = (args.collect { String.class } + [ReturnValueCompletion.class]) as Class[]
        def method = SharedBlockKvmBackend.class.getDeclaredMethod(name, parameterTypes)
        method.accessible = true
        def completion = new FutureReturnValueCompletion(null)
        method.invoke(backend, (args.toList() + [completion]) as Object[])
        completion.await(TimeUnit.SECONDS.toMillis(30))
        return completion
    }

    void assertFullProbe() {
        assert probes.size() == hosts.size()
        assert probes.toSet() == hosts
        probes.clear()
    }

    void assertRefused(FutureReturnValueCompletion completion, String reason) {
        assert !completion.success
        assert completion.errorCode != null
        assert completion.errorCode.details.contains(reason) : completion.errorCode
    }

    @Override
    void clean() {
        SharedBlockGlobalConfig.REQUIRED_WATCHDOG_TIMEOUT.updateValue(0L)
        env.delete()
    }
}
