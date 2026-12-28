package org.zstack.test.integration.platforms.ha.fencer

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.springframework.web.util.UriComponentsBuilder
import org.zstack.core.cloudbus.EventCallback
import org.zstack.core.cloudbus.EventFacade
import org.zstack.ha.entity.HaCommands
import org.zstack.ha.header.VmHaCanonicalEvents
import org.zstack.header.rest.RESTConstant
import org.zstack.header.rest.RESTFacade
import org.zstack.header.rest.SyncHttpCallHandler
import org.zstack.kvm.KVMAgentCommands
import org.zstack.sdk.HostInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.platforms.ha.HaTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.gson.JSONObjectUtil

class VmSurvivedFencerReportCase extends SubCase {
    EnvSpec env

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        env = HaTest.normal()
    }

    @Override
    void test() {
        env.create {
            HostInventory host = env.inventoryByName("kvm1") as HostInventory
            VmInstanceInventory vm = env.inventoryByName("vm") as VmInstanceInventory

            List<VmHaCanonicalEvents.VMHaSelfFencerTriggeredData> events = Collections.synchronizedList([])
            CountDownLatch firstEvent = new CountDownLatch(1)
            bean(EventFacade.class).on(VmHaCanonicalEvents.VM_SURVIVED_FENCER_PATH, new EventCallback() {
                @Override
                protected void run(Map tokens, Object data) {
                    events.add(data as VmHaCanonicalEvents.VMHaSelfFencerTriggeredData)
                    firstEvent.countDown()
                }
            })

            // Use the agent's wire field names rather than serialising the manager DTO.
            String storageUuid = vm.allVolumes[0].primaryStorageUuid
            def payload = [hostUuid: host.uuid, primaryStorageUuid: storageUuid, vmUuids: [vm.uuid]]
            String commandPath = "/ha/events/vm-survived-fencer"
            assert HaCommands.ReportVmSurvivedFencerCmd.PATH == commandPath

            RESTFacade rest = bean(RESTFacade.class)
            checkHandlerLifecycle(rest)
            String url = UriComponentsBuilder.fromHttpUrl(rest.getBaseUrl()).path(RESTConstant.COMMAND_CHANNEL_PATH).build().toUriString()
            // Missing, null and empty collections are not actionable reports.
            [[hostUuid: host.uuid, primaryStorageUuid: storageUuid],
             [hostUuid: host.uuid, primaryStorageUuid: storageUuid, vmUuids: null],
             [hostUuid: host.uuid, primaryStorageUuid: storageUuid, vmUuids: []]].each { empty ->
                rest.syncJsonPost(url, JSONObjectUtil.toJsonString(empty),
                        [(RESTConstant.COMMAND_PATH): commandPath], KVMAgentCommands.AgentResponse.class)
            }
            assert !firstEvent.await(2, TimeUnit.SECONDS)
            assert events.isEmpty()

            rest.syncJsonPost(url, JSONObjectUtil.toJsonString(payload),
                    [(RESTConstant.COMMAND_PATH): commandPath], KVMAgentCommands.AgentResponse.class)

            retryInSecs {
                assert events.size() == 1
                assert events[0].hostUuid == host.uuid
                assert events[0].vmUuids == vm.uuid
                assert events[0].primaryStorageUuid == storageUuid
                assert events[0].reason != null && !events[0].reason.trim().isEmpty()
            }
        }
    }

    void checkHandlerLifecycle(RESTFacade rest) {
        String path = "/test/handler-lifecycle-" + UUID.randomUUID().toString()
        SyncHttpCallHandler<String> first = { String cmd -> null } as SyncHttpCallHandler
        SyncHttpCallHandler<String> second = { String cmd -> null } as SyncHttpCallHandler
        rest.registerSyncHttpCallHandler(path, String.class, first)
        try {
            assert !rest.unregisterSyncHttpCallHandler(path, second)
            assert rest.unregisterSyncHttpCallHandler(path, first)
            assert !rest.unregisterSyncHttpCallHandler(path, first)
            rest.registerSyncHttpCallHandler(path, String.class, second)
            assert !rest.unregisterSyncHttpCallHandler(path, first)
            assert rest.unregisterSyncHttpCallHandler(path, second)
        } finally {
            rest.unregisterSyncHttpCallHandler(path, first)
            rest.unregisterSyncHttpCallHandler(path, second)
        }
    }

    @Override
    void clean() {
        env.delete()
    }
}
