package org.zstack.header.plugin.contract;

import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;

import java.util.List;

/**
 * Tells a feature plugin that an API it lists is done: a bean of the plugin that implements this interface (no
 * extension declaration is needed) is called on the management node that published the API's event, after the platform
 * decided the API's outcome, for a success and for a failure (evt.isSuccess()). msg is the API message its service
 * handled and evt the event the platform publishes: both are the platform's own objects, shared with the publish and
 * with the hooks of other plugins, and a hook must not change them. The platform does not wait for a hook, and what a
 * hook throws is logged and does not fail the API. The calls of one hook run one at a time, on a thread of the
 * platform, in the order the node saw the outcomes; at most 1,000 of them wait or run, a further one is dropped with a
 * warning. A hook must return quickly: long work is the plugin's own task, and later calls of the hook wait for it. It
 * is not called for an API refused before it reached its service (by an API interceptor or a parameter check). A hook
 * enters use when its plugin loads, before the plugin's services are registered and its components started, so it can
 * be called before they start; at unload it leaves use before they are unregistered and stopped, so no call starts
 * after that, but a call already running may still run while they stop.
 */
public interface MessageDoneHook {
    /**
     * @return exactly the API message classes this hook is told of (a subclass of a listed class is not); read once,
     * when the plugin loads: a hook that throws here, returns null or lists an APISyncCallMessage (answered by a reply,
     * not an event) fails the load
     */
    List<Class<? extends APIMessage>> messages();

    void done(APIMessage msg, APIEvent evt);
}
