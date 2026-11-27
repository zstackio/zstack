package org.zstack.network.service.userdata;

import org.zstack.header.core.Completion;
import org.zstack.header.network.NetworkOperationContext;
import org.zstack.header.network.l3.L3NetworkVO;
import org.zstack.header.network.service.NetworkServiceProviderType;

import java.util.List;

/**
 * Created by frank on 10/13/2015.
 */
public interface UserdataBackend {
    NetworkServiceProviderType getProviderType();

    void applyUserdata(UserdataStruct struct, Completion completion);

    void releaseUserdata(UserdataStruct struct, Completion completion);

    /**
     * Whether this backend supports Userdata on IPv6-only default L3 networks.
     * Defaults to {@code false}.
     */
    default boolean supportsIpv6Only() {
        return false;
    }

    /**
     * Enables Userdata service on the given L3 network.
     * Defaults to a no-op that immediately calls {@code completion.success()}.
     */
    default void enableUserdata(L3NetworkVO l3VO, List<String> systemTags, Completion completion) {
        completion.success();
    }

    /**
     * Enables Userdata service on the given L3 network with operation context.
     * Defaults to delegating to {@link #enableUserdata(L3NetworkVO, List, Completion)}
     * without forwarding {@code operation}; backends that require {@code operation}
     * must override this overload.
     */
    default void enableUserdata(L3NetworkVO l3VO, List<String> systemTags, NetworkOperationContext operation, Completion completion) {
        enableUserdata(l3VO, systemTags, completion);
    }

    /**
     * Disables Userdata service on the given L3 network.
     * Defaults to a no-op that immediately calls {@code completion.success()}.
     */
    default void disableUserdata(L3NetworkVO l3VO, Completion completion) {
        completion.success();
    }

    /**
     * Disables Userdata service on the given L3 network with operation context.
     * Defaults to delegating to {@link #disableUserdata(L3NetworkVO, Completion)}
     * without forwarding {@code operation}; backends that require {@code operation}
     * must override this overload.
     */
    default void disableUserdata(L3NetworkVO l3VO, NetworkOperationContext operation, Completion completion) {
        disableUserdata(l3VO, completion);
    }
}
