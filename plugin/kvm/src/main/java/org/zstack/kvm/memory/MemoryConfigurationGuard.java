package org.zstack.kvm.memory;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.APIResetGlobalConfigMsg;
import org.zstack.core.config.APIUpdateGlobalConfigMsg;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.Component;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.header.message.APIMessage;
import org.zstack.resourceconfig.APIDeleteResourceConfigMsg;
import org.zstack.resourceconfig.ResourceConfigFacade;

import java.util.List;

import static org.zstack.core.Platform.argerr;
import static org.zstack.core.Platform.operr;
import static org.zstack.utils.CollectionDSL.list;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_RESOURCECONFIG_10003;

/**
 * Installs the memory configuration rules into the standard GlobalConfig and ResourceConfig settings,
 * and refuses the capacity changes those per-key callbacks cannot judge atomically.
 */
public class MemoryConfigurationGuard implements Component, GlobalApiMessageInterceptor {
    @Autowired
    private ResourceConfigFacade rcf;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private MemoryRepository memoryRepository;
    @Autowired
    private MemoryOptimizationManager memoryOptimizationManager;

    @Override
    public boolean start() {
        new MemoryStandardConfigurationCoordinator(memoryRepository, pluginRgty, thdf,
                memoryOptimizationManager::standardConfigurationChanged).install(rcf);
        memoryOptimizationManager.installVmMemoryConfiguration(rcf);
        return true;
    }

    @Override
    public boolean stop() {
        return true;
    }

    @Override
    @SuppressWarnings("rawtypes")
    public List<Class> getMessageClassToIntercept() {
        return list(APIDeleteResourceConfigMsg.class, APIResetGlobalConfigMsg.class, APIUpdateGlobalConfigMsg.class);
    }

    @Override
    public InterceptorPosition getPosition() {
        return InterceptorPosition.END;
    }

    @Override
    public APIMessage intercept(APIMessage msg) throws ApiMessageInterceptionException {
        if (msg instanceof APIDeleteResourceConfigMsg) {
            validate((APIDeleteResourceConfigMsg) msg);
        } else if (msg instanceof APIResetGlobalConfigMsg) {
            validate((APIResetGlobalConfigMsg) msg);
        } else if (msg instanceof APIUpdateGlobalConfigMsg) {
            validate((APIUpdateGlobalConfigMsg) msg);
        }
        return msg;
    }

    private void validate(APIDeleteResourceConfigMsg msg) {
        String refusal = memoryRepository.capacityOverrideDeleteRefusal(
                msg.getCategory(), msg.getName(), msg.getResourceUuid());
        if (refusal != null) {
            throw new ApiMessageInterceptionException(MemoryRepository.NOT_HOST_OR_CLUSTER.equals(refusal)
                    ? argerr(ORG_ZSTACK_RESOURCECONFIG_10003, refusal)
                    : operr(ORG_ZSTACK_RESOURCECONFIG_10003, refusal));
        }
    }

    private void validate(APIResetGlobalConfigMsg msg) {
        String refusal = memoryRepository.capacityGlobalResetRefusal();
        if (refusal != null) {
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_RESOURCECONFIG_10003, refusal));
        }
    }

    private void validate(APIUpdateGlobalConfigMsg msg) {
        String refusal = memoryRepository.capacityGlobalUpdateRefusal(msg.getCategory(), msg.getName(), msg.getValue());
        if (refusal != null) {
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_RESOURCECONFIG_10003, refusal));
        }
    }
}
