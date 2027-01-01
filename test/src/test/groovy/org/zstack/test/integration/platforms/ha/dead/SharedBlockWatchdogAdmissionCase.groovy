package org.zstack.test.integration.platforms.ha.dead

import org.springframework.http.HttpEntity
import org.zstack.core.Platform
import org.zstack.core.db.Q
import org.zstack.header.Constants
import org.zstack.header.core.FutureReturnValueCompletion
import org.zstack.header.core.ReturnValueCompletion
import org.zstack.header.storage.primary.PrimaryStorageHostStatus
import org.zstack.header.storage.primary.PrimaryStorageVO
import org.zstack.sdk.HostInventory
import org.zstack.sdk.PrimaryStorageInventory
import org.zstack.storage.primary.sharedblock.SharedBlockGlobalConfig
import org.zstack.storage.primary.sharedblock.SharedBlockGroupPrimaryStorageHostRefVO
import org.zstack.storage.primary.sharedblock.SharedBlockGroupPrimaryStorageHostRefVO_
import org.zstack.storage.primary.sharedblock.SharedBlockKvmBackend
import org.zstack.storage.primary.sharedblock.SharedBlockKvmCommands
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.platforms.ha.HaTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

import java.util.concurrent.TimeUnit

/** Exercise normal simulated admission using a real management-side storage-group record. */
class SharedBlockWatchdogAdmissionCase extends SubCase {
    EnvSpec env
    String groupUuid
    String target
    SharedBlockKvmBackend backend
    List<String> probes = Collections.synchronizedList([])
    List<SharedBlockKvmCommands.ConnectCmd> connections = Collections.synchronizedList([])
    Long returnedTimeout

    @Override
    void setup() {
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
            target = (env.inventoryByName("kvm1") as HostInventory).uuid
            Set<String> hosts = ["kvm1", "kvm2", "kvm3"].collect {
                (env.inventoryByName(it) as HostInventory).uuid
            } as Set
            String zoneId = env.inventoryByName("zone").uuid
            String resourceId = Platform.uuid

            env.simulator(SharedBlockKvmCommands.WATCHDOG_TIMEOUT_PATH) { HttpEntity<String> e ->
                probes.add(e.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID))
                return new SharedBlockKvmCommands.WatchdogTimeoutRsp(runningWatchdogFireTimeout: 60L)
            }
            env.simulator(SharedBlockKvmCommands.CONNECT_PATH) { HttpEntity<String> e ->
                def cmd = json(e.body, SharedBlockKvmCommands.ConnectCmd)
                connections.add(cmd)
                return new SharedBlockKvmCommands.ConnectRsp(
                        hostId: cmd.hostId, hostUuid: cmd.hostUuid,
                        runningWatchdogFireTimeout: returnedTimeout)
            }
            env.simulator(SharedBlockKvmCommands.DISCONNECT_PATH) {
                return new SharedBlockKvmCommands.AgentRsp()
            }

            try {
                SharedBlockGlobalConfig.REQUIRED_WATCHDOG_TIMEOUT.updateValue(0L)
                PrimaryStorageInventory group = addSharedBlockGroupPrimaryStorage {
                    name = "watchdog-admission-fixture"
                    zoneUuid = zoneId
                    resourceUuid = resourceId
                    diskUuids = ["simulated-fixture-disk"]
                } as PrimaryStorageInventory
                groupUuid = group.uuid
                backend = new SharedBlockKvmBackend(dbFindByUuid(groupUuid, PrimaryStorageVO.class))
                probes.clear()
                connections.clear()

                SharedBlockGlobalConfig.REQUIRED_WATCHDOG_TIMEOUT.updateValue(60L)
                returnedTimeout = 60L
                def healthy = connect()
                assert healthy.success : healthy.errorCode
                assert probes.toSet() == hosts
                assert probes.size() == hosts.size()
                assert connections.size() == 1
                assert connections[0].vgUuid == groupUuid
                assert connections[0].requireWatchdogTimeoutMatch
                assert connections[0].watchdogFireTimeout == 60L
                assert storageHostStatus() == PrimaryStorageHostStatus.Connected

                // A fresh completion must still satisfy the strict response contract.
                returnedTimeout = null
                probes.clear()
                connections.clear()
                def unconfirmed = connect()
                assert !unconfirmed.success
                assert probes.toSet() == hosts
                assert connections.size() == 1
                assert storageHostStatus() == PrimaryStorageHostStatus.Disconnected

                SharedBlockGlobalConfig.REQUIRED_WATCHDOG_TIMEOUT.updateValue(0L)
                probes.clear()
                connections.clear()
                def legacy = connect()
                assert legacy.success : legacy.errorCode
                assert probes.isEmpty()
                assert connections.size() == 1
                assert !connections[0].requireWatchdogTimeoutMatch
                assert connections[0].watchdogFireTimeout == null
                assert storageHostStatus() == PrimaryStorageHostStatus.Connected
            } finally {
                SharedBlockGlobalConfig.REQUIRED_WATCHDOG_TIMEOUT.updateValue(0L)
                if (groupUuid != null) {
                    deletePrimaryStorage {
                        uuid = groupUuid
                    }
                }
            }
        }
    }

    FutureReturnValueCompletion connect() {
        def method = SharedBlockKvmBackend.class.getDeclaredMethod(
                "doConnect", String.class, String.class, ReturnValueCompletion.class)
        method.accessible = true
        def completion = new FutureReturnValueCompletion(null)
        method.invoke(backend, target, groupUuid, completion)
        completion.await(TimeUnit.SECONDS.toMillis(30))
        return completion
    }

    PrimaryStorageHostStatus storageHostStatus() {
        Q.New(SharedBlockGroupPrimaryStorageHostRefVO.class)
                .eq(SharedBlockGroupPrimaryStorageHostRefVO_.hostUuid, target)
                .eq(SharedBlockGroupPrimaryStorageHostRefVO_.primaryStorageUuid, groupUuid)
                .find().status
    }

    @Override
    void clean() {
        env.delete()
    }
}
