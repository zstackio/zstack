package org.zstack.header.plugin.contract;

import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;

import java.util.List;

/**
 * Tells a feature plugin that an API it lists is done, after the platform decided its outcome: a plugin bean declared
 * with this extension interface is called on the management node that published the API's event, on a thread of the
 * platform, for a success and for a failure (evt.isSuccess()). It cannot fail or delay the API; what it throws is
 * logged. Only APIs answered by an APIEvent are told, not APISyncCallMessage.
 */
public interface MessageDoneHook {
    /**
     * @return the API message classes this hook is told of; read for each message delivered and each event published
     */
    List<Class<? extends APIMessage>> messages();

    void done(APIMessage msg, APIEvent evt);
}
