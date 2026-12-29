package org.zstack.network.service.userdata;

import org.zstack.header.network.service.NetworkServiceType;

/**
 * Created by frank on 10/13/2015.
 */
public class UserdataConstant {
    public static final String USERDATA_TYPE_STRING = "Userdata";
    public static final NetworkServiceType USERDATA_TYPE = new NetworkServiceType(USERDATA_TYPE_STRING);
    public static final String NETWORK_INTERFACES_METADATA_USER_TAG = "role=desktop";
}
