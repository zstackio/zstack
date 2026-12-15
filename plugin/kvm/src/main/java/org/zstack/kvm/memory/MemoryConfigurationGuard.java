package org.zstack.kvm.memory;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.APIResetGlobalConfigMsg;
import org.zstack.core.config.APIUpdateGlobalConfigMsg;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.Component;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.core.config.GlobalConfig;
import org.zstack.header.message.APICreateMessage;
import org.zstack.header.message.APIMessage;
import org.zstack.header.tag.APICreateSystemTagMsg;
import org.zstack.header.tag.APICreateSystemTagsMsg;
import org.zstack.header.tag.TagConstant;
import org.zstack.resourceconfig.APIDeleteResourceConfigMsg;
import org.zstack.resourceconfig.APIUpdateResourceConfigMsg;
import org.zstack.resourceconfig.APIUpdateResourceConfigsMsg;
import org.zstack.resourceconfig.ResourceConfigFacade;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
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
    /** VM switches that take a VM out of the Host's memory optimization; the cost falls on the other VMs of the Host. */
    static final List<String> VM_ADMIN_ONLY_IDENTITIES = Collections.unmodifiableList(Arrays.asList(
            MemoryStandardGlobalConfig.VM_ZRAM_RECLAIM_ENABLED.getIdentity(), MemoryRepository.VM_PAGE_SHARING_IDENTITY));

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
        return list(APIDeleteResourceConfigMsg.class, APIResetGlobalConfigMsg.class, APIUpdateGlobalConfigMsg.class,
                APIUpdateResourceConfigMsg.class, APIUpdateResourceConfigsMsg.class, APICreateMessage.class,
                APICreateSystemTagMsg.class, APICreateSystemTagsMsg.class);
    }

    @Override
    public InterceptorPosition getPosition() {
        return InterceptorPosition.END;
    }

    @Override
    public APIMessage intercept(APIMessage msg) throws ApiMessageInterceptionException {
        checkVmSwitchAdministrator(msg);
        if (msg instanceof APIDeleteResourceConfigMsg) {
            validate((APIDeleteResourceConfigMsg) msg);
        } else if (msg instanceof APIResetGlobalConfigMsg) {
            validate((APIResetGlobalConfigMsg) msg);
        } else if (msg instanceof APIUpdateGlobalConfigMsg) {
            validate((APIUpdateGlobalConfigMsg) msg);
        }
        return msg;
    }

    /** Only an infrastructure administrator sets, changes or removes the VM memory optimization switches. */
    private void checkVmSwitchAdministrator(APIMessage msg) {
        if (!touchesVmSwitch(msg)) {
            return;
        }
        try {
            memoryOptimizationManager.checkReadAuthorization(msg);
        } catch (MemoryOperationException e) {
            throw new ApiMessageInterceptionException(e.getErrorCode());
        }
    }

    static boolean touchesVmSwitch(APIMessage msg) {
        if (msg instanceof APIUpdateResourceConfigMsg) {
            return VM_ADMIN_ONLY_IDENTITIES.contains(((APIUpdateResourceConfigMsg) msg).getIdentity());
        }
        if (msg instanceof APIDeleteResourceConfigMsg) {
            APIDeleteResourceConfigMsg delete = (APIDeleteResourceConfigMsg) msg;
            return VM_ADMIN_ONLY_IDENTITIES.contains(GlobalConfig.produceIdentity(delete.getCategory(), delete.getName()));
        }
        if (msg instanceof APIUpdateResourceConfigsMsg) {
            return ((APIUpdateResourceConfigsMsg) msg).getResourceConfigs().stream().anyMatch(config ->
                    VM_ADMIN_ONLY_IDENTITIES.contains(GlobalConfig.produceIdentity(config.getCategory(), config.getName())));
        }
        if (msg instanceof APICreateSystemTagMsg) {
            return isVmSwitchTag(((APICreateSystemTagMsg) msg).getTag());
        }
        if (msg instanceof APICreateSystemTagsMsg) {
            return hasVmSwitchTag(((APICreateSystemTagsMsg) msg).getTags());
        }
        // Creating a resource, a VM or a batch of them, applies resource config system tags.
        return msg instanceof APICreateMessage && hasVmSwitchTag(msg.getSystemTags());
    }

    private static boolean hasVmSwitchTag(Collection<String> tags) {
        return tags != null && tags.stream().anyMatch(MemoryConfigurationGuard::isVmSwitchTag);
    }

    private static boolean isVmSwitchTag(String tag) {
        if (tag == null || !tag.startsWith(TagConstant.RESOURCE_CONFIG_TAG_PREFIX + "::")) {
            return false;
        }
        String[] tokens = tag.split("::", 4);
        return tokens.length == 4 && VM_ADMIN_ONLY_IDENTITIES.contains(GlobalConfig.produceIdentity(tokens[1], tokens[2]));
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
