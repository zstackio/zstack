package org.zstack.resourceconfig;

import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.ApiMessageInterceptor;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.message.APIMessage;
import org.zstack.header.tag.APIUpdateSystemTagEvent;
import org.zstack.identity.AccountManager;
import org.zstack.identity.rbac.CheckIfAccountCanAccessResource;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.function.Function;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.argerr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class ResourceConfigApiInterceptor implements ApiMessageInterceptor {
    @Autowired
    private GlobalConfigFacade gcf;
    @Autowired
    private ResourceConfigFacade rcf;
    @Autowired
    private AccountManager acMgr;

    @Override
    public APIMessage intercept(APIMessage msg) throws ApiMessageInterceptionException {
        GlobalConfig refused = pluginConfigRefused(msg);
        if (refused != null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10010,
                    "the resource config[category:%s, name:%s] belongs to a feature plugin, only the admin can" +
                            " set or delete its value", refused.getCategory(), refused.getName()));
        }

        // after the admin check: another session gets the answers it got before (the config cannot bind a resource)
        GlobalConfig notLoaded = notLoadedPluginConfig(msg);
        if (notLoaded != null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10011,
                    "the resource config[category:%s, name:%s] belongs to the feature plugin %s, which is not loaded;" +
                            " its values cannot be set or deleted before the plugin is loaded",
                    notLoaded.getCategory(), notLoaded.getName(), notLoaded.getCategory()));
        }

        GlobalConfig stored = storedSecretConfig(msg);
        if (stored != null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10012,
                    "the resource config[category:%s, name:%s] holds secret values but no loaded feature plugin declares" +
                            " it secret, so it takes no value: delete its per-resource values and empty its global value," +
                            " or load a plugin version that declares it secret", stored.getCategory(), stored.getName()));
        }

        if (msg instanceof ResourceConfigMessage) {
            validate((ResourceConfigMessage) msg);
        }

        if (msg instanceof APIGetResourceConfigMsg) {
            validate((APIGetResourceConfigMsg) msg);
        } else if (msg instanceof APIGetResourceConfigsMsg) {
            validate((APIGetResourceConfigsMsg) msg);
        } else if (msg instanceof APIUpdateResourceConfigsMsg) {
            validate((APIUpdateResourceConfigsMsg)msg);
        }
        return msg;
    }

    /**
     * The per-resource setting of a feature plugin that the message sets or deletes when its session is not the
     * admin's, null otherwise: only the admin writes the settings a plugin declares; reads and the platform's own
     * settings keep their rules. A batch with any such setting is refused as a whole.
     */
    GlobalConfig pluginConfigRefused(APIMessage msg) {
        List<String> identities = writtenIdentities(msg);

        if (identities.isEmpty() || AccountConstant.isAdminPermission(msg.getSession())) {
            return null;
        }

        GlobalConfigFacadeImpl configs = (GlobalConfigFacadeImpl) gcf;
        return identities.stream().filter(configs::isPluginConfig).map(gcf.getAllConfig()::get)
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * The setting the message sets or deletes that belongs to an installed feature plugin whose definitions are not
     * loaded (GlobalConfigFacadeImpl.notLoadedPluginOf), null otherwise: nothing is written for it, whoever asks.
     */
    GlobalConfig notLoadedPluginConfig(APIMessage msg) {
        GlobalConfigFacadeImpl configs = (GlobalConfigFacadeImpl) gcf;
        // a delete of a setting whose store holds values only removes them, the way out (deletesWithoutDefinition)
        boolean delete = msg instanceof APIDeleteResourceConfigMsg;
        return adminWrites(msg).stream().filter(c -> configs.notLoadedPluginOf(c) != null)
                .filter(c -> !delete || !configs.takesNoValue(c)).findFirst().orElse(null);
    }

    /**
     * The setting an admin's update or batch update gives a value that holds secret values in the store while no
     * loaded definition declares it secret (GlobalConfigFacadeImpl.takesNoValue), null otherwise. A delete only
     * removes and is let through.
     */
    GlobalConfig storedSecretConfig(APIMessage msg) {
        GlobalConfigFacadeImpl configs = (GlobalConfigFacadeImpl) gcf;
        return valueWrites(msg).stream().filter(configs::takesNoValue).findFirst().orElse(null);
    }

    // the settings an admin's update or batch update gives a value; none for another session or a delete
    private List<GlobalConfig> valueWrites(APIMessage msg) {
        return msg instanceof APIDeleteResourceConfigMsg ? Collections.emptyList() : adminWrites(msg);
    }

    // the settings an admin's update, batch update or delete writes; none for another session
    private List<GlobalConfig> adminWrites(APIMessage msg) {
        if (!AccountConstant.isAdminPermission(msg.getSession())) {
            return Collections.emptyList();
        }
        return writtenIdentities(msg).stream().map(gcf.getAllConfig()::get).filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    // the identities of the settings an update, a batch update or a delete writes
    private static List<String> writtenIdentities(APIMessage msg) {
        List<String> identities = new ArrayList<>();
        if (msg instanceof APIUpdateResourceConfigMsg || msg instanceof APIDeleteResourceConfigMsg) {
            identities.add(((ResourceConfigMessage) msg).getIdentity());
        } else if (msg instanceof APIUpdateResourceConfigsMsg) {
            for (APIUpdateResourceConfigsMsg.ResourceConfigAO ao : ((APIUpdateResourceConfigsMsg) msg).getResourceConfigs()) {
                identities.add(GlobalConfig.produceIdentity(ao.getCategory(), ao.getName()));
            }
        }
        return identities;
    }

    private void validate(APIUpdateResourceConfigsMsg msg) {
        for (APIUpdateResourceConfigsMsg.ResourceConfigAO resourceConfigAO: msg.getResourceConfigs()) {
            String identity = GlobalConfig.produceIdentity(resourceConfigAO.getCategory(), resourceConfigAO.getName());

            GlobalConfig gc = gcf.getAllConfig().get(identity);
            if (gc == null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10004, "no global config[category:%s, name:%s] found",
                        resourceConfigAO.getCategory(), identity));
            }

            ResourceConfig rc = rcf.getResourceConfig(gc.getIdentity());
            if (rc == null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10005, "global config[category:%s, name:%s] cannot bind resource",
                        resourceConfigAO.getCategory(), identity));
            }
            rc.validateNewValue(msg.getResourceUuid(), resourceConfigAO.getValue());
        }
    }

    private void validate(ResourceConfigMessage msg) {
        List<String> identities = new ArrayList<>();

        if (msg.getName() != null) {
            identities.add(msg.getIdentity(msg.getName()));
        }

        if (msg.getNames() != null) {
            for (String name : msg.getNames()) {
                identities.add(msg.getIdentity(name));
            }
        }

        for (String identity : identities) {
            GlobalConfig gc = gcf.getAllConfig().get(identity);
            if (gc == null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10006, "no global config[category:%s, name:%s] found",
                        msg.getCategory(), identity));
            }

            ResourceConfig rc = rcf.getResourceConfig(gc.getIdentity());
            if (rc == null && !deletesWithoutDefinition(msg, gc)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10007, "global config[category:%s, name:%s] cannot bind resource",
                        msg.getCategory(), identity));
            }
        }
    }

    /**
     * Whether the message is an admin's delete of a per-resource value of a setting with no loaded definition whose
     * plugin is installed but not loaded or whose store holds values: removing is always allowed, the way out.
     */
    boolean deletesWithoutDefinition(ResourceConfigMessage msg, GlobalConfig gc) {
        return msg instanceof APIDeleteResourceConfigMsg && AccountConstant.isAdminPermission(((APIMessage) msg).getSession())
                && ((GlobalConfigFacadeImpl) gcf).removableWithoutDefinition(gc);
    }

    private void validate(APIGetResourceConfigMsg msg) {
        if (acMgr.isAdmin(msg.getSession())) {
            return;
        }

        if (!CheckIfAccountCanAccessResource.check(Collections.singletonList(msg.getResourceUuid()), msg.getSession().getAccountUuid()).isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10008, "account has no access to the resource[uuid: %s]",
                    msg.getResourceUuid()));
        }
    }

    private void validate(APIGetResourceConfigsMsg msg) {
        if (acMgr.isAdmin(msg.getSession())) {
            return;
        }

        if (!CheckIfAccountCanAccessResource.check(Collections.singletonList(msg.getResourceUuid()), msg.getSession().getAccountUuid()).isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10009, "account has no access to the resource[uuid: %s]",
                    msg.getResourceUuid()));
        }
    }
}
