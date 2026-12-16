package org.zstack.kvm.memory;

import org.springframework.http.HttpMethod;
import org.zstack.header.host.HostVO;
import org.zstack.header.identity.Action;
import org.zstack.header.message.APICreateMessage;
import org.zstack.header.message.APIParam;
import org.zstack.header.message.DefaultTimeout;
import org.zstack.header.rest.RestRequest;
import java.util.concurrent.TimeUnit;

/**
 * Releases the Host's writeback backend without preparing another disk, as a LongJob: the Host resets its
 * drained zram device and stops using the disk, and the Host's recorded backend is cleared. Refused while ZRAM
 * or writeback is enabled for the Host or its pool is not drained.
 */
@Action(category = "memoryOptimization", adminOnly = true)
@RestRequest(path = "/hosts/{uuid}/actions", method = HttpMethod.PUT,
        responseClass = APIReleaseHostMemoryWritebackBackendEvent.class, isAction = true)
@DefaultTimeout(timeunit = TimeUnit.HOURS, value = 24)
public class APIReleaseHostMemoryWritebackBackendMsg extends APICreateMessage {
    @APIParam(resourceType = HostVO.class)
    private String uuid;

    public String getUuid() { return uuid; }
    public void setUuid(String value) { uuid = value; }

    public static APIReleaseHostMemoryWritebackBackendMsg __example__() {
        APIReleaseHostMemoryWritebackBackendMsg msg = new APIReleaseHostMemoryWritebackBackendMsg();
        msg.setUuid(uuid());
        return msg;
    }
}
