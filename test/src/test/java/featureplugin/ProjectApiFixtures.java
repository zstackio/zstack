package featureplugin;

import org.zstack.header.identity.Action;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.identity.rbac.RBACDescription;
import org.zstack.header.message.APIMessage;
import org.zstack.header.vo.ResourceVO;

/**
 * An API that a plugin opens to projects, and resources with and without an owner, for TestFeaturePluginUnloadOrder.
 */
public class ProjectApiFixtures {
    @Action(category = "probe")
    public static class APIOpenThingMsg extends APIMessage {
    }

    public static class OpenToProjects implements RBACDescription {
        @Override
        public void permissions() {
            permissionBuilder().name("probe.things").normalAPIs(APIOpenThingMsg.class).build();
        }

        @Override
        public void roles() {
            roleBuilder().uuid("12345678901234567890123456789012").name("probe.things")
                    .permissionsByName("probe.things").build();
        }

        @Override
        public void contributeToRoles() {
        }

        @Override
        public void globalReadableResources() {
        }
    }

    public static class ThingVO extends ResourceVO {
    }

    public static class OwnedThingVO extends ResourceVO implements OwnedByAccount {
        @Override
        public String getAccountUuid() {
            return null;
        }

        @Override
        public void setAccountUuid(String accountUuid) {
        }
    }

    public abstract static class OwnedPlainVO implements OwnedByAccount {
    }
}
