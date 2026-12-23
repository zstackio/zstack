package org.zstack.header.plugin.contract;

import org.zstack.header.message.APIMessage;
import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.vo.ResourceVO;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * A limit per account on what APIs take. The bean name is the persisted quota name. The short form counts an owned
 * plugin resource: each create API of the plugin requests one unit, and an ownership transfer uses the platform's
 * owner check. The form with amounts (since contract 1.8) leaves both numbers to the plugin.
 */
@PluginSdk(since = "1.5")
public final class ResourceQuota {
    public final Class<? extends ResourceVO> resource;
    public final long defaultValue;
    public final List<Class<? extends APIMessage>> createApis;
    /** Null in the short form. */
    public final ToLongFunction<String> usedByAccount;
    /** Null in the short form. */
    public final Map<Class<? extends APIMessage>, ToLongFunction<APIMessage>> requested;

    public ResourceQuota(Class<? extends ResourceVO> resource, long defaultValue,
                         List<Class<? extends APIMessage>> createApis) {
        this.resource = resource;
        this.defaultValue = defaultValue;
        this.createApis = Collections.unmodifiableList(new ArrayList<>(createApis));
        this.usedByAccount = null;
        this.requested = null;
    }

    /**
     * Since contract 1.8. A limit by amount, for example gigabytes. All numbers have one unit and none is negative.
     * The functions run on a thread of the platform for at most 10 seconds; one that throws or takes longer refuses the
     * call.
     *
     * @param usedByAccount account uuid -> what the account uses now; asked at each checked call and for the quota list
     * @param requested class of an API of the plugin or of the platform -> what a call of it asks for on top
     */
    public ResourceQuota(long defaultValue, ToLongFunction<String> usedByAccount,
                         Map<Class<? extends APIMessage>, ToLongFunction<APIMessage>> requested) {
        if (usedByAccount == null || requested == null || requested.isEmpty()
                || requested.containsKey(null) || requested.containsValue(null)) {
            throw new IllegalArgumentException("a quota by amount needs the use of an account and the amount each API asks for");
        }
        this.resource = null;
        this.defaultValue = defaultValue;
        this.requested = Collections.unmodifiableMap(new LinkedHashMap<>(requested));
        this.createApis = Collections.unmodifiableList(new ArrayList<>(this.requested.keySet()));
        this.usedByAccount = usedByAccount;
    }
}
