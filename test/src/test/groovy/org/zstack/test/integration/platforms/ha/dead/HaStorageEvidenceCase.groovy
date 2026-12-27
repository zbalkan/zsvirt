package org.zstack.test.integration.platforms.ha.dead

import org.zstack.core.Platform
import org.zstack.ha.fencers.HaKvmWorker
import org.zstack.ha.header.HaErrors
import org.zstack.ha.header.HaGlobalConfig
import org.zstack.ha.spi.HaHypervisorWorker
import org.zstack.header.vm.VmInstanceInventory
import org.zstack.header.vm.VmInstanceVO
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.platforms.ha.HaTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

import static org.zstack.ha.spi.HaHypervisorWorker.AliveLevel.Alive
import static org.zstack.ha.spi.HaHypervisorWorker.AliveLevel.MayDied
import static org.zstack.ha.spi.HaHypervisorWorker.AliveLevel.NotKnow

/**
 * Which check results are enough to declare a host dead.
 */
class HaStorageEvidenceCase extends SubCase {
    EnvSpec env
    org.zstack.sdk.VmInstanceInventory vm

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        env = HaTest.normal()
    }

    HaHypervisorWorker.AliveLevel resultOf(HaHypervisorWorker.AliveLevel storage, HaHypervisorWorker.AliveLevel network,
                                           HaErrors storageError = HaErrors.HEARTBEAT_NOT_UPDATED) {
        def worker = new HaKvmWorker(VmInstanceInventory.valueOf(dbFindByUuid(vm.uuid, VmInstanceVO.class)))
        worker.context.items.add(item("storage", 5, storage, storageError))
        worker.context.items.add(item("sibling", 1, network, HaErrors.HOST_SCAN_FAILED))
        return worker.generateReport(vm.hostUuid).alive
    }

    static HaHypervisorWorker.ContextItem item(String checker, int weight, HaHypervisorWorker.AliveLevel alive, HaErrors error) {
        def i = new HaHypervisorWorker.ContextItem()
        i.checkerName = checker
        i.weight = weight
        i.alive = alive
        i.error = alive == MayDied ? Platform.err(error, "on purpose") : null
        return i
    }

    @Override
    void test() {
        env.create {
            vm = env.inventoryByName("vm") as org.zstack.sdk.VmInstanceInventory

            // default: a failed ping is enough if the storage check has no answer
            assert resultOf(NotKnow, MayDied) == MayDied
            assert resultOf(MayDied, MayDied) == MayDied

            HaGlobalConfig.REQUIRE_STORAGE_EVIDENCE.updateValue(true)
            assert resultOf(NotKnow, MayDied) == Alive
            assert resultOf(MayDied, MayDied) == MayDied
            assert resultOf(MayDied, NotKnow) == MayDied
            assert resultOf(Alive, MayDied) == Alive
            // the storage check failed before it could read any heartbeat
            assert resultOf(MayDied, MayDied, HaErrors.HOST_ID_NOT_FOUND) == Alive
        }
    }

    @Override
    void clean() {
        HaGlobalConfig.REQUIRE_STORAGE_EVIDENCE.updateValue(false)
        env.delete()
    }
}
