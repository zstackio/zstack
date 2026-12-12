package org.zstack.core.config;

import org.junit.Before;
import org.junit.Test;
import org.zstack.core.cloudbus.AbstractEventFacadeCallback;
import org.zstack.core.cloudbus.AutoOffEventCallback;
import org.zstack.core.cloudbus.EventCallback;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.EventRunnable;
import org.zstack.core.convert.PasswordConverter;

import javax.persistence.Convert;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A global setting a plugin declares secret: its value is kept in PluginSecretConfigVO and the platform's GlobalConfigVO
 * row holds only the mark; the declaring plugin reads the clear value; no system-property substitution. These run
 * GlobalConfig without a database, the store and the platform row stood in for by in-memory fields.
 */
public class TestSecretPluginSettings {
    // GlobalConfig with its store reads and writes and its transaction stood in for by memory
    static class Secret extends GlobalConfig {
        String rowValue = "";   // the platform's GlobalConfigVO row: empty until a value is set, then the mark
        String storeValue;      // the PluginSecretConfigVO row: the clear value

        Secret(String category, String name) {
            super(category, name);
            setType(String.class.getName());
            setValue("");
            setSecret(true);
        }

        @Override
        String loadSecretValue() {
            return storeValue;
        }

        @Override
        void inOneTransaction(Runnable runnable) {
            runnable.run();
        }

        @Override
        void writeSecretRowMark() {
            rowValue = SECRET_MARK;
        }

        @Override
        void writeSecretStoreValue(String clearValue) {
            storeValue = clearValue;
        }

        // no management node id is loaded in a unit test; the fired path is irrelevant to these assertions
        @Override
        String makeUpdateEventPath() {
            return "test:update:" + getCategory() + ":" + getName();
        }
    }

    private final List<String> fired = new ArrayList<>();

    private final EventFacade evtf = new EventFacade() {
        public void on(String path, AutoOffEventCallback cb) {}
        public void on(String path, EventCallback cb) {}
        public void on(String path, EventRunnable runnable) {}
        public void off(AbstractEventFacadeCallback cb) {}
        public void onLocal(String path, AutoOffEventCallback cb) {}
        public void onLocal(String path, EventCallback cb) {}
        public void onLocal(String path, EventRunnable runnable) {}
        public void fire(String path, Object data) { fired.add(path); }
        public boolean isFromThisManagementNode(Map tokens) { return false; }
    };

    private Secret config;

    @Before
    public void setUp() {
        config = new Secret("probe", "key");
        config.wire(null, evtf);
    }

    @Test
    public void theValueIsStoredOnlyInTheSecretStoreThroughTheConverter() throws Exception {
        config.updateValue("s3cr3t");

        assertEquals("s3cr3t", config.storeValue);     // clear value only in the store
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);  // the platform row holds the mark

        // the store column goes through the platform's password converter, so it is encrypted when the platform does
        Convert convert = PluginSecretConfigVO.class.getDeclaredField("value").getAnnotation(Convert.class);
        assertNotNull(convert);
        assertEquals(PasswordConverter.class, convert.converter());
    }

    @Test
    public void theRowHoldsTheMarkOrNothing() {
        // a secret setting with no value set: the platform row is the empty string, the store holds nothing
        assertEquals("", config.rowValue);
        assertNull(config.storeValue);

        config.updateValue("s3cr3t");
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);
    }

    @Test
    public void thePluginReadsItsGlobalValueInClearAfterStartAndAfterItsLoad() {
        // at the node's start and at the plugin's load the in-memory value is read in clear from the store
        config.storeValue = "s3cr3t";
        config.loadValueFromStore();
        assertEquals("s3cr3t", config.value());

        // a secret setting with no stored value keeps the merged default (empty)
        Secret unset = new Secret("probe", "key2");
        unset.wire(null, evtf);
        unset.loadValueFromStore();
        assertEquals("", unset.value());
    }

    @Test
    public void theUpdateListenersGetClearValues() {
        config.storeValue = "old";
        config.loadValueFromStore();

        List<String> seen = new ArrayList<>();
        config.installUpdateExtension((oldConfig, newConfig) -> seen.add(oldConfig.value() + "->" + newConfig.value()));

        config.updateValue("new");
        // the listener sees the previous clear value and the new clear value, not the row's mark
        assertEquals(1, seen.size());
        assertEquals("old->new", seen.get(0));
        assertEquals("new", config.value());
    }

    @Test
    public void aSecondNodeReadsTheClearValueFromTheStore() {
        // node 1 wrote the mark into the row and the clear value into the store, and fired the update event carrying
        // the mark; node 2's listener (after its own-node guard) re-reads through applyRemoteUpdate()
        config.storeValue = "fromNode1";

        config.applyRemoteUpdate();

        // node 2 re-read the clear value from the store, not the mark from the row
        assertEquals("fromNode1", config.value());
    }

    @Test
    public void aDollarBraceInASecretIsKept() {
        System.setProperty("secretTestProp", "SUBSTITUTED");
        try {
            config.updateValue("${secretTestProp}");
            // a secret value is never passed through system-property substitution
            assertEquals("${secretTestProp}", config.value());
            assertEquals("${secretTestProp}", config.storeValue);
        } finally {
            System.clearProperty("secretTestProp");
        }
    }

    @Test
    public void anOrdinarySettingIsStoredAndReadAsBefore() {
        // a config with no <secret> is not secret, and the secret-store load leaves it alone
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("vm");
        c.setName("count");
        c.setValue("3");
        GlobalConfig ordinary = GlobalConfig.valueOf(c);
        assertFalse(ordinary.isSecret());

        ordinary.wire(null, evtf);
        ordinary.setValue("3");
        ordinary.loadValueFromStore();
        assertEquals("3", ordinary.value());
    }

    @Test
    public void secretInAPlatformXmlFailsTheStart() {
        // a platform XML or a restart-taking plugin's XML (both loaded at start, hotLoaded=false) is refused
        assertEquals("the config probe.key is declared secret; only a hot-loaded plugin's config may be",
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "", "", false));
    }

    @Test
    public void aSecretWithADefaultAValueOrANonStringTypeFailsTheLoad() {
        assertEquals("the config probe.key is declared secret and must be of type java.lang.String",
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.Integer", "", "", true));
        String withValue = "the config probe.key is declared secret and may not give a default or a value:"
                + " the package holds them in clear";
        assertEquals(withValue,
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "d", "", true));
        assertEquals(withValue,
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "", "v", true));
        // a hot-loaded String secret config with no default or value is accepted
        assertNull(GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "", "", true));
        assertTrue(true);
    }
}
