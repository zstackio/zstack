package org.zstack.compute.vm;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.Test;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.plugin.OperationChecks;
import org.zstack.header.core.Completion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.contract.OperationCheck;
import org.zstack.header.vm.VmInstanceInventory;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

/** What the platform's migrate extension asks of the plugins' checks, and what it does with the answer. */
public class TestVmMigrationCheckAdapter {
    private final Map<String, String> asked = new HashMap<>();

    // the answer to a migration: null for success, or the error
    private ErrorCode migrate(ErrorCode denied) throws Exception {
        VmMigrationCheckAdapter adapter = new VmMigrationCheckAdapter();
        Field f = VmMigrationCheckAdapter.class.getDeclaredField("operationChecks");
        f.setAccessible(true);
        f.set(adapter, new OperationChecks() {
            @Override
            public ErrorCode check(String operation, Supplier<Map<String, String>> facts) {
                asked.put("operation", operation);
                asked.putAll(facts.get());
                return denied;
            }
        });
        VmInstanceInventory vm = new VmInstanceInventory();
        vm.setUuid("vm1");
        vm.setName("web");
        vm.setState("Running");
        vm.setHostUuid("host1");
        List<Object> answers = new ArrayList<>();
        adapter.preMigrateVm(vm, "host2", new Completion(null) {
            @Override
            public void success() {
                answers.add("success");
            }

            @Override
            public void fail(ErrorCode errorCode) {
                answers.add(errorCode);
            }
        });
        assertEquals(1, answers.size());
        return answers.get(0) instanceof ErrorCode ? (ErrorCode) answers.get(0) : null;
    }

    @Test
    public void theChecksGetTheFactsOfTheMigrationAndNoObjectionLetsItGoOn() throws Exception {
        assertEquals(null, migrate(null));
        Map<String, String> facts = new HashMap<>();
        facts.put("operation", OperationCheck.VM_MIGRATE);
        facts.put("vmUuid", "vm1");
        facts.put("vmName", "web");
        facts.put("vmState", "Running");
        facts.put("hostUuid", "host1");
        facts.put("destHostUuid", "host2");
        assertEquals(facts, asked);
    }

    @Test
    public void anObjectionStopsTheMigrationWithItsOwnError() throws Exception {
        ErrorCode denied = new ErrorCode("SYS.1006", "operation error", "host2 has no baseline");
        assertSame(denied, migrate(denied));
    }

    // the WARN lines of a logger while run runs: the text and the throwable logged with it
    static List<Object[]> warnsOf(String loggerName, Callable<?> run) throws Exception {
        List<Object[]> warns = Collections.synchronizedList(new ArrayList<>());
        org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    warns.add(new Object[]{event.getMessage().getFormattedMessage(), event.getThrown()});
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, Level.INFO);
        try {
            run.call();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
        return warns;
    }

    // the platform's texts of its error codes, from the files the management node reads
    public static GlobalErrorCodeI18nServiceImpl platformTexts(String conf) {
        Map<String, File> files = new HashMap<>();
        for (String locale : Arrays.asList("en_US", "zh_CN")) {
            String name = String.format("global-error-%s.json", locale);
            files.put("i18n/globalErrorCodeMapping/" + name, new File(conf, "i18n/globalErrorCodeMapping/" + name));
        }
        GlobalErrorCodeI18nServiceImpl i18n = new GlobalErrorCodeI18nServiceImpl();
        i18n.featurePluginLoaded(new LoadedFeaturePlugin("platform", TestVmMigrationCheckAdapter.class.getClassLoader(),
                Collections.emptyList(), files, Collections.emptyList(), null));
        return i18n;
    }
}
