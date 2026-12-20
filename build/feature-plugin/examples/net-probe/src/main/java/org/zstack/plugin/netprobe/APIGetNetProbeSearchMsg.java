package org.zstack.plugin.netprobe;

import org.springframework.http.HttpMethod;
import org.zstack.header.message.APIParam;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.rest.RestRequest;
import org.zstack.header.zone.ZoneVO;

@RestRequest(path = "/net-probe/search", method = HttpMethod.GET, responseClass = APIGetNetProbeSearchReply.class)
public class APIGetNetProbeSearchMsg extends APISyncCallMessage {
    @APIParam(nonempty = true, maxLength = 255)
    private String keyword;

    @APIParam(required = false, resourceType = ZoneVO.class)
    private String zoneUuid;

    @APIParam(required = false, numberRange = {1, 5})
    private Integer limit;

    public String getKeyword() { return keyword; }
    public void setKeyword(String keyword) { this.keyword = keyword; }
    public String getZoneUuid() { return zoneUuid; }
    public void setZoneUuid(String zoneUuid) { this.zoneUuid = zoneUuid; }
    public Integer getLimit() { return limit; }
    public void setLimit(Integer limit) { this.limit = limit; }
}
