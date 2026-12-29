package org.zstack.core.config;

import org.junit.Before;
import org.junit.Test;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.config.GlobalConfigCanonicalEvents.UpdateEvent;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.SimpleQuery;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Settings of the platform to which feature plugins give another default, with the rows in memory: which value is in
 * effect, what the listeners of the settings hear, which settings and updates are refused.
 */
public class TestDeclaredValues {
    private final List<String> told = new ArrayList<>();
    private final List<UpdateEvent> events = new ArrayList<>();
    private GlobalConfigFacadeImpl gcf;
    private Setting alarm;
    private Setting limit;

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(TestDeclaredValues.class.getClassLoader(), new Class[]{type}, handler));
    }

    private class Setting extends GlobalConfig {
        private String row;
        private final List<Runnable> commit = new ArrayList<>();
        // its value in effect after each group that came or went
        private final List<String> seen = new ArrayList<>();

        Setting(String category, String name, Class<?> type, String defaultValue) {
            super(category, name);
            setType(type.getName());
            setDefaultValue(defaultValue);
            setValue(defaultValue);
            row = defaultValue;
            wire(proxy(DatabaseFacade.class, (p, method, args) -> {
                if (method.getName().equals("createQuery")) {
                    return proxy(SimpleQuery.class, (q, m, a) -> m.getName().equals("find") ? toRow() : null);
                }
                row = ((GlobalConfigVO) args[0]).getValue();
                return null;
            }), proxy(EventFacade.class, (p, method, args) -> {
                events.add((UpdateEvent) args[1]);
                return null;
            }));
            installUpdateExtension((old, now) -> told.add(getName() + " " + old.value() + " -> " + now.value()));
            gcf.getAllConfig().put(getIdentity(), this);
        }

        private GlobalConfigVO toRow() {
            GlobalConfigVO vo = toVO();
            vo.setValue(row);
            return vo;
        }

        @Override
        String loadRowValue() {
            return row;
        }

        @Override
        GlobalConfigVO lockedRow() {
            return toRow();
        }

        @Override
        void mergeRow(GlobalConfigVO vo) {
            row = vo.getValue();
        }

        @Override
        void afterCommit(Runnable runnable) {
            commit.add(runnable);
        }

        // the transaction of its caller
        @Override
        @Transactional
        public void updateValueInCurrentTransaction(Object val) {
            super.updateValueInCurrentTransaction(val);
        }

        @Override
        void setDeclared(DeclaredValues declared) {
            super.setDeclared(declared);
            seen.add(value());
        }

        // no management node id in a unit test
        @Override
        String makeUpdateEventPath() {
            return getIdentity();
        }
    }

    @Before
    public void setUp() {
        gcf = new GlobalConfigFacadeImpl();
        alarm = new Setting("kvm", "memory.alarm", Long.class, "1");
        limit = new Setting("kvm", "memory.limit", Long.class, "2");
    }

    private DeclaredValues declare(String plugin, String... settings) {
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < settings.length; i += 2) {
            values.put(settings[i], settings[i + 1]);
        }
        return new DeclaredValues(plugin, values, gcf);
    }

    private DeclaredValues inEffect(String... settings) {
        DeclaredValues group = declare("probe", settings);
        DeclaredValues.replace(Collections.emptyList(), Collections.singletonList(group));
        return group;
    }

    private void assertTold(String... expected) {
        assertEquals(Arrays.asList(expected), told);
        told.clear();
    }

    @Test
    public void theListenersHearWhenTheValuesComeAndGoAndNothingIsStored() {
        DeclaredValues group = inEffect("kvm.memory.alarm", "10", "kvm.memory.limit", "20");
        assertTold("memory.alarm 1 -> 10", "memory.limit 2 -> 20");
        assertEquals("10", alarm.value());
        assertEquals(Long.valueOf(20), limit.value(Long.class));
        assertEquals("2", limit.toVO().getValue());
        assertEquals("2", limit.row);

        DeclaredValues.replace(Collections.singletonList(group), Collections.emptyList());
        assertTold("memory.alarm 10 -> 1", "memory.limit 20 -> 2");
        assertEquals("1", alarm.value());
        assertTrue(events.isEmpty());
    }

    @Test
    public void anAdministratorsValueEndsTheWholeGroupAndAResetBringsItBack() {
        DeclaredValues group = inEffect("kvm.memory.alarm", "10", "kvm.memory.limit", "20");
        told.clear();
        alarm.updateValue(5);
        assertTold("memory.alarm 10 -> 5", "memory.limit 20 -> 2");
        assertFalse(group.isInEffect());
        assertEquals("5", alarm.row);
        assertEquals("2", limit.value());
        // the other nodes read the row: the event carries what is stored
        assertEquals("5", events.get(0).getNewValue());

        limit.updateValue(7);
        assertTold("memory.limit 2 -> 7");
        limit.resetValue();
        assertTold("memory.limit 7 -> 2");
        alarm.resetValue();
        assertTold("memory.alarm 5 -> 10", "memory.limit 2 -> 20");
        assertEquals("1", alarm.row);
    }

    @Test
    public void aCheckInsideACheckLeavesTheValuesOfTheOuterOne() {
        List<String> seen = new ArrayList<>();
        alarm.installValidateExtension((category, name, oldValue, newValue) -> {
            DeclaredValues.checkUpdate(limit, "7");
            seen.add(limit.value());
        });
        declare("probe", "kvm.memory.alarm", "10", "kvm.memory.limit", "20");
        assertEquals(Collections.singletonList("20"), seen);
        assertEquals("2", limit.value());
    }

    @Test
    public void theOtherNodeTellsItsOwnListenersTheSame() {
        inEffect("kvm.memory.alarm", "10", "kvm.memory.limit", "20");
        told.clear();
        alarm.row = "5";
        alarm.applyRemoteUpdate();
        assertTold("memory.alarm 10 -> 5", "memory.limit 20 -> 2");
        alarm.row = "1";
        alarm.applyRemoteUpdate();
        assertTold("memory.alarm 5 -> 10", "memory.limit 2 -> 20");
        assertTrue(events.isEmpty());
    }

    @Test
    public void anUpdateInATransactionTellsAfterItsCommit() {
        inEffect("kvm.memory.alarm", "10", "kvm.memory.limit", "20");
        told.clear();
        alarm.updateValueInCurrentTransaction(5);
        assertTold();
        assertEquals("20", limit.value());
        alarm.commit.forEach(Runnable::run);
        assertTold("memory.alarm 10 -> 5", "memory.limit 20 -> 2");
    }

    @Test
    public void anotherVersionOfThePluginDoesNotPassThroughThePlatformsValue() {
        DeclaredValues before = inEffect("kvm.memory.alarm", "10", "kvm.memory.limit", "20");
        told.clear();
        DeclaredValues after = declare("probe", "kvm.memory.alarm", "11", "kvm.memory.limit", "20");
        DeclaredValues.replace(Collections.singletonList(before), Collections.singletonList(after));
        assertTold("memory.alarm 10 -> 11");
        DeclaredValues.replace(Collections.singletonList(after), Collections.singletonList(declare("probe", "kvm.memory.limit", "20")));
        assertTold("memory.alarm 11 -> 1");
        assertEquals(Arrays.asList("10", "11", "1"), alarm.seen);
        assertEquals(Arrays.asList("20", "20", "20"), limit.seen);
        // the group is a smaller one now: the setting that left it no longer decides
        alarm.updateValue(5);
        assertEquals("20", limit.value());
    }

    @Test
    public void aStoredDefaultCountsInAnyFormOfItsType() {
        Setting ratio = new Setting("host", "ratio", Double.class, "1");
        ratio.normalize();
        assertEquals("1.0", ratio.value());
        Setting enabled = new Setting("host", "enabled", Boolean.class, "false");
        inEffect("host.ratio", "2", "host.enabled", "TRUE");
        assertEquals("2.0", ratio.value());
        assertEquals("true", enabled.value());
    }

    @Test
    public void aCheckSeesTheOtherValuesOfTheGroup() {
        Setting cache = new Setting("vm", "cacheMode", String.class, "none");
        Setting io = new Setting("vm", "nativeIo", Boolean.class, "false");
        io.installValidateExtension((category, name, old, now) -> {
            if ("true".equals(now) && !"none".equals(cache.value())) {
                throw new GlobalConfigException("needs the cache mode none");
            }
        });
        assertThrows(IllegalArgumentException.class, () -> declare("probe", "vm.nativeIo", "true", "vm.cacheMode", "writeback"));
        assertEquals("none", cache.value());
        // what an administrator chose does not keep the plugin from loading
        cache.updateValue("writeback");
        assertFalse(declare("probe", "vm.nativeIo", "true", "vm.cacheMode", "none").isInEffect());
    }

    @Test
    public void anUpdateIsCheckedAgainstWhatIsStoredOfTheGroup() {
        Setting cache = new Setting("vm", "cacheMode", String.class, "none");
        Setting io = new Setting("vm", "nativeIo", Boolean.class, "false");
        cache.installValidateExtension((category, name, old, now) -> {
            if (io.value(Boolean.class) && !"none".equals(now)) {
                throw new GlobalConfigException("native io needs the cache mode none");
            }
        });
        inEffect("vm.nativeIo", "true", "vm.cacheMode", "none");
        // the update ends the group, so native io does not stand against it
        assertNull(gcf.hiddenBy(cache, "writeback"));
        cache.updateValue("writeback");
        assertEquals("false", io.value());
        cache.resetValue();
        assertEquals("true", io.value());
        cache.updateValueInCurrentTransaction("writeback");
        assertEquals("writeback", cache.row);

        // 15 fits the plugin's limit, which goes with the update, and not the platform's
        alarm.installValidateExtension((category, name, old, now) -> {
            if (Long.parseLong(now) > limit.value(Long.class)) {
                throw new GlobalConfigException("above the limit");
            }
        });
        DeclaredValues group = inEffect("kvm.memory.alarm", "10", "kvm.memory.limit", "20");
        assertThrows(GlobalConfigException.class, () -> alarm.updateValue(15));
        assertTrue(group.isInEffect());
        assertEquals("10", alarm.value());
    }

    private void assertRefused(String identity, String reason) {
        Exception e = assertThrows(IllegalArgumentException.class, () -> declare("probe", identity, "3"));
        assertEquals(String.format("feature plugin probe cannot give the setting %s another default: %s", identity, reason),
                e.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void someSettingsTakeNoOtherDefault() throws Exception {
        assertRefused("kvm.unknown", "the platform has no such setting");
        new Setting("gone", "left", String.class, "1").setUndefined(true);
        assertRefused("gone.left", "the platform has no such setting");
        new Setting("quota", "vm.num", Long.class, "20");
        assertRefused("quota.vm.num", "each account copies the stored value");
        new Setting("encrypt", "driver", String.class, "plain");
        assertRefused("encrypt.driver", "it says how stored data is encrypted");
        for (String name : Arrays.asList("admin.password", "receiver.token", "signatureSecret")) {
            new Setting("scim", name, String.class, "");
            assertRefused("scim." + name, "it holds a secret");
        }
        new Setting("kvm", "password.length", Long.class, "8");
        declare("probe", "kvm.password.length", "3");

        String oneNode = "a change of it is carried out by one management node only";
        new Setting("ha", "enable", Boolean.class, "true").installLocalUpdateExtension((old, now) -> { });
        assertRefused("ha.enable", oneNode);
        new Setting("ha", "strategy", String.class, "a").installLocalBeforeUpdateExtension((old, now) -> { });
        assertRefused("ha.strategy", oneNode);
        new Setting("ha", "group", String.class, "a").installLocalUpdateExecutor((value, api) -> { });
        assertRefused("ha.group", oneNode);

        alarm.installValidateExtension((category, name, old, now) -> {
            throw new GlobalConfigException(now + " is too small");
        });
        assertRefused("kvm.memory.alarm", "3 is too small");

        new Setting("other", "list.defaultOrder.vm", String.class, "a");
        Field plugins = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        plugins.setAccessible(true);
        ((Map<String, Object>) plugins.get(gcf)).put("other", Collections.singleton("other.list.defaultOrder.vm"));
        assertRefused("other.list.defaultOrder.vm", "it belongs to a feature plugin");
    }

    @Test
    public void anUpdateToTheStoredDefaultIsRefusedWhileAPluginsValueHidesIt() {
        assertNull(gcf.hiddenBy(alarm, "1"));
        DeclaredValues group = inEffect("kvm.memory.alarm", "10", "kvm.memory.limit", "2");
        assertEquals(group, gcf.hiddenBy(alarm, "1"));
        assertEquals("probe", gcf.hiddenBy(alarm, "1.0").getPluginId());
        assertNull(gcf.hiddenBy(alarm, "10"));
        assertNull(gcf.hiddenBy(alarm, "5"));
        // the plugin's value is the platform's
        assertNull(gcf.hiddenBy(limit, "2"));
        // a value the setting does not take keeps its own error
        alarm.installValidateExtension((category, name, old, now) -> {
            throw new GlobalConfigException("not a number");
        });
        assertThrows(GlobalConfigException.class, () -> gcf.hiddenBy(alarm, "x"));

        limit.updateValue(7);
        assertNull(gcf.hiddenBy(alarm, "1"));
    }
}
