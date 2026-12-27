package org.zstack.header.vm;

import org.zstack.header.message.NeedReplyMessage;

public class ChangeVmStateMsg extends NeedReplyMessage implements VmInstanceMessage {
    private String vmInstanceUuid;
    private String stateEvent;
    /**
     * Optional. If set, the change is ignored when the VM is already on another host.
     */
    private String hostUuid;

    @Override
    public String getVmInstanceUuid() {
        return vmInstanceUuid;
    }

    public String getStateEvent() {
        return stateEvent;
    }

    public void setStateEvent(String stateEvent) {
        this.stateEvent = stateEvent;
    }

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public void setVmInstanceUuid(String vmInstanceUuid) {
        this.vmInstanceUuid = vmInstanceUuid;
    }
}
