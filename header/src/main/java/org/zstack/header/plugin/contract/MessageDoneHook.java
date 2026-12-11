package org.zstack.header.plugin.contract;

import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;

import java.util.List;

/**
 * Tells a feature plugin that an API it lists is done: a bean of the plugin that implements this interface (no
 * extension declaration is needed) is called on the management node that published the API's event, after the
 * platform decided the API's outcome, for a success and for a failure (evt.isSuccess()). The calls of one hook run
 * one at a time, on a thread of the platform, in the order the node saw the outcomes; at most 1,000 of them wait or
 * run, a further one is dropped with a warning. A hook cannot fail or delay the API; what it throws is logged. It must
 * return quickly: long work is the plugin's own task, and later calls of the hook wait for it. It is not called for
 * an API refused before it reached its service (by an API interceptor or a parameter check), nor for
 * APISyncCallMessage.
 */
public interface MessageDoneHook {
    /**
     * @return the API message classes this hook is told of; read once, when the plugin loads: a hook that throws here
     * or returns null fails the load
     */
    List<Class<? extends APIMessage>> messages();

    void done(APIMessage msg, APIEvent evt);
}
