package org.zstack.test.core.plugin;

import org.apache.commons.lang.StringUtils;
import org.junit.Test;
import org.zstack.header.core.external.plugin.APIAddFeaturePluginPackageEvent;
import org.zstack.header.core.external.plugin.APIAddFeaturePluginPackageMsg;
import org.zstack.header.core.external.plugin.APIChangeFeaturePluginStateMsg;
import org.zstack.header.core.external.plugin.APIInstallFeaturePluginEvent;
import org.zstack.header.core.external.plugin.APIInstallFeaturePluginMsg;
import org.zstack.header.core.external.plugin.APIUninstallFeaturePluginEvent;
import org.zstack.header.core.external.plugin.APIUninstallFeaturePluginMsg;
import org.zstack.header.core.external.plugin.FeaturePluginPackageInventory;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.other.APIAuditor;

import java.util.Arrays;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;

/** The audit records of these calls name the plugin; a call whose plugin cannot be named still leaves a record. */
public class TestFeaturePluginApiAuditors {
    private static String named(APIMessage msg, APIEvent evt) {
        APIAuditor.Result r = ((APIAuditor) msg).audit(msg, evt);
        return r.getResourceType().getSimpleName() + " " + r.getResourceUuid();
    }

    private static <T extends APIEvent> T failed(T evt) {
        evt.setError(new ErrorCode());
        return evt;
    }

    private static APIAddFeaturePluginPackageEvent added(String id) {
        FeaturePluginPackageInventory pkg = new FeaturePluginPackageInventory();
        pkg.setId(id);
        APIAddFeaturePluginPackageEvent evt = new APIAddFeaturePluginPackageEvent("api-uuid");
        evt.setInventory(pkg);
        return evt;
    }

    private static APIInstallFeaturePluginEvent installed(String id) {
        APIInstallFeaturePluginEvent evt = new APIInstallFeaturePluginEvent("api-uuid");
        evt.setInventory(added(id).getInventory());
        return evt;
    }

    private static APIUninstallFeaturePluginMsg uninstall(String id) {
        APIUninstallFeaturePluginMsg msg = new APIUninstallFeaturePluginMsg();
        msg.setPluginId(id);
        return msg;
    }

    @Test
    public void aPluginIsNamedByItsId() {
        assertEquals("FeaturePluginVO flow-meter", named(new APIAddFeaturePluginPackageMsg(), added("flow-meter")));
        assertEquals("FeaturePluginVO flow-meter", named(new APIInstallFeaturePluginMsg(), installed("flow-meter")));
        assertEquals("FeaturePluginVO flow-meter",
                named(uninstall("flow-meter"), new APIUninstallFeaturePluginEvent("api-uuid")));
    }

    @Test
    public void aChangeOfStateLeavesARecordForEachPlugin() {
        APIChangeFeaturePluginStateMsg msg = new APIChangeFeaturePluginStateMsg();
        msg.setPluginIds(Arrays.asList("flow-meter", "net-probe"));
        assertEquals(Arrays.asList("flow-meter", "net-probe"), msg.multiAudit(msg, failed(new APIEvent("api-uuid"))).stream()
                .map(APIAuditor.Result::getResourceUuid).collect(Collectors.toList()));
    }

    @Test
    public void aFailedInstallOrUninstallNamesThePlugin() {
        assertEquals("FeaturePluginVO flow-meter",
                named(new APIInstallFeaturePluginMsg(), failed(installed("flow-meter"))));
        assertEquals("FeaturePluginVO flow-meter",
                named(uninstall("flow-meter"), failed(new APIUninstallFeaturePluginEvent("api-uuid"))));
    }

    @Test
    public void aCallRefusedBeforeItsPluginIsKnownStillLeavesARecord() {
        assertEquals("FeaturePluginVO ", named(new APIAddFeaturePluginPackageMsg(),
                failed(new APIAddFeaturePluginPackageEvent("api-uuid"))));
        assertEquals("FeaturePluginVO ", named(new APIInstallFeaturePluginMsg(),
                failed(new APIInstallFeaturePluginEvent("api-uuid"))));
        // the API portal answers a call it refuses with a plain event
        assertEquals("FeaturePluginVO ", named(new APIAddFeaturePluginPackageMsg(), failed(new APIEvent("api-uuid"))));
        assertEquals("FeaturePluginVO ", named(new APIInstallFeaturePluginMsg(), failed(new APIEvent("api-uuid"))));
        assertEquals("FeaturePluginVO ", named(uninstall(null), failed(new APIEvent("api-uuid"))));
        // a package that could not be read
        assertEquals("FeaturePluginVO ", named(new APIAddFeaturePluginPackageMsg(), added(null)));
    }

    @Test
    public void anIdLongerThanTheRecordHoldsIsLeftOut() {
        String fits = StringUtils.repeat("a", 32);
        assertEquals("FeaturePluginVO " + fits, named(new APIAddFeaturePluginPackageMsg(), added(fits)));
        assertEquals("FeaturePluginVO " + fits, named(new APIInstallFeaturePluginMsg(), installed(fits)));
        assertEquals("FeaturePluginVO " + fits,
                named(uninstall(fits), new APIUninstallFeaturePluginEvent("api-uuid")));

        String tooLong = StringUtils.repeat("a", 33);
        assertEquals("FeaturePluginVO ", named(new APIAddFeaturePluginPackageMsg(), added(tooLong)));
        assertEquals("FeaturePluginVO ", named(new APIInstallFeaturePluginMsg(), installed(tooLong)));
        assertEquals("FeaturePluginVO ",
                named(uninstall(tooLong), new APIUninstallFeaturePluginEvent("api-uuid")));
    }
}
