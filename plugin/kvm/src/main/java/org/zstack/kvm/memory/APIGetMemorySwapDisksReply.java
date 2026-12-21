package org.zstack.kvm.memory;

import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.message.APIReply;
import org.zstack.header.rest.RestResponse;

import java.util.*;

/** Each Host is in inventories when its Agent answered, otherwise in hostErrors; one Host does not fail the call. */
@RestResponse(fieldsTo = {"inventories", "hostErrors"})
public class APIGetMemorySwapDisksReply extends APIReply {
    private List<MemorySwapDiskInventory> inventories = new ArrayList<>();
    private Map<String, ErrorCode> hostErrors = new LinkedHashMap<>();

    public List<MemorySwapDiskInventory> getInventories() { return inventories; }
    public void setInventories(List<MemorySwapDiskInventory> value) { inventories = value; }
    public Map<String, ErrorCode> getHostErrors() { return hostErrors; }
    public void setHostErrors(Map<String, ErrorCode> value) { hostErrors = value; }

    public static APIGetMemorySwapDisksReply __example__() {
        APIGetMemorySwapDisksReply reply = new APIGetMemorySwapDisksReply();
        reply.getInventories().add(MemorySwapDiskInventory.__example__());
        ErrorCode error = new ErrorCode();
        error.setCode("MEMORY_BACKEND_QUERY_UNAVAILABLE");
        error.setDetails("Swap disk observation unavailable or malformed; no storage was modified: AGENT_UNREACHABLE");
        reply.getHostErrors().put("5a0f9d2bd4d24c1b8f3e2a3c4d5e6f70", error);
        return reply;
    }
}
