package org.zstack.kvm.memory;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.Platform;
import org.zstack.core.componentloader.ComponentLoader;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.errorcode.ErrorFacadeImpl;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.resourceconfig.APIDeleteResourceConfigMsg;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.message.APIMessage;
import org.zstack.header.tag.APICreateSystemTagMsg;
import org.zstack.header.tag.APICreateSystemTagsMsg;
import org.zstack.header.vm.APICreateVmInstanceMsg;
import org.zstack.resourceconfig.APIUpdateResourceConfigMsg;
import org.zstack.resourceconfig.APIUpdateResourceConfigsMsg;
import org.zstack.utils.gson.JSONObjectUtil;
import org.springframework.context.MessageSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

public class MemoryOperationExceptionI18nTest {
    private static ErrorFacadeImpl errorFacade;
    private static GlobalErrorCodeI18nServiceImpl i18n;
    private static Object previousLoader;
    private static Object previousMessageSource;
    private static Path productRoot;

    @BeforeClass
    public static void initializePlatformErrorServices() throws Exception {
        Field loaderField = Platform.class.getDeclaredField("loader");
        loaderField.setAccessible(true);
        previousLoader = loaderField.get(null);
        Field messageSourceField = Platform.class.getDeclaredField("messageSource");
        messageSourceField.setAccessible(true);
        previousMessageSource = messageSourceField.get(null);

        productRoot = productRoot();
        errorFacade = new ErrorFacadeImpl();
        Method init = ErrorFacadeImpl.class.getDeclaredMethod("init");
        init.setAccessible(true);
        init.invoke(errorFacade);
        i18n = new GlobalErrorCodeI18nServiceImpl();
        i18n.start();
        assertTrue(i18n.getAvailableLocales().contains("en_US"));
        assertTrue(i18n.getAvailableLocales().contains("zh_CN"));

        ComponentLoader loader = (ComponentLoader) Proxy.newProxyInstance(
                ComponentLoader.class.getClassLoader(), new Class<?>[]{ComponentLoader.class},
                (proxy, method, args) -> {
                    if ("getComponent".equals(method.getName()) && args != null && args.length == 1) {
                        if (args[0] == ErrorFacade.class) {
                            return errorFacade;
                        }
                        if (args[0] == org.zstack.core.errorcode.GlobalErrorCodeI18nService.class) {
                            return i18n;
                        }
                    }
                    return null;
                });
        loaderField.set(null, loader);

        MessageSource messageSource = (MessageSource) Proxy.newProxyInstance(
                MessageSource.class.getClassLoader(), new Class<?>[]{MessageSource.class},
                (proxy, method, args) -> {
                    if ("getMessage".equals(method.getName())) {
                        Object[] formatArgs = (Object[]) args[1];
                        return formatArgs == null || formatArgs.length == 0 ? args[0]
                                : String.format((String) args[0], formatArgs);
                    }
                    return null;
                });
        messageSourceField.set(null, messageSource);
    }

    private static Path productRoot() {
        Path root = Paths.get("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("conf/errorCodes/memory.xml"))) {
            root = root.getParent();
        }
        assertNotNull("repository root with product conf not found", root);
        return root;
    }

    @AfterClass
    public static void restorePlatformStatics() throws Exception {
        Field loaderField = Platform.class.getDeclaredField("loader");
        loaderField.setAccessible(true);
        loaderField.set(null, previousLoader);
        Field messageSourceField = Platform.class.getDeclaredField("messageSource");
        messageSourceField.setAccessible(true);
        messageSourceField.set(null, previousMessageSource);
    }

    @Test
    public void invalidScopeUsesDeclaredMetadataAndLocalizes() {
        assertLocalized("MEMORY_INVALID_SCOPE", 11027,
                "Expected an existing KVM Host",
                "Invalid Scope in memory optimization",
                "内存优化作用范围无效：Expected an existing KVM Host");
    }

    @Test
    public void aResultWaitingForAnAdministratorUsesDeclaredMetadataAndLocalizes() {
        assertLocalized("MEMORY_RESULT_NEEDS_ADMINISTRATOR", 11052,
                "SWAP_DISK_NOT_CONFIGURED",
                "The configuration is saved but not in effect until an administrator resolves: SWAP_DISK_NOT_CONFIGURED",
                "配置已保存，尚未生效，需要管理员处理：SWAP_DISK_NOT_CONFIGURED");
    }

    @Test
    public void deletingCapacityOverrideFromUnsupportedResourceIsAnArgumentError() throws Exception {
        MemoryConfigurationGuard interceptor = new MemoryConfigurationGuard();
        MemoryRepository repository = new MemoryRepository() {
            @Override public String capacityOverrideDeleteRefusal(String category, String name, String resourceUuid) {
                return MemoryRepository.NOT_HOST_OR_CLUSTER;
            }
        };
        Field field = MemoryConfigurationGuard.class.getDeclaredField("memoryRepository");
        field.setAccessible(true);
        field.set(interceptor, repository);
        APIDeleteResourceConfigMsg msg = new APIDeleteResourceConfigMsg();
        msg.setCategory("kvm");
        msg.setName("memory.zram.logicalCapacityBytes");
        msg.setResourceUuid("non-kvm-resource");

        try {
            interceptor.intercept(msg);
            fail("a capacity override cannot be deleted on an unsupported resource");
        } catch (ApiMessageInterceptionException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(MemoryRepository.NOT_HOST_OR_CLUSTER));
            assertEquals(SysErrors.INVALID_ARGUMENT_ERROR.toString(), expected.getError().getCode());
            assertFalse(expected.getMessage(), expected.getMessage().contains("MemoryOperationException"));
        }
    }

    @Test
    public void onlyAnAdministratorSetsChangesOrRemovesTheVmMemorySwitches() throws Exception {
        for (String[] key : new String[][]{{"kvm", "memory.zram.reclaim.enabled"}, {"vmMemory", "memory.backing.share.pages"}}) {
            MemoryConfigurationGuard tenant = guardFor(Collections.singletonList("host-1"));
            for (APIMessage api : vmSwitchMessages("tenant", key[0], key[1])) {
                try {
                    interceptAsMediator(tenant, api);
                    fail(api.getClass().getSimpleName() + " must be denied to a tenant for " + key[1]);
                } catch (ApiMessageInterceptionException expected) {
                    assertEquals("MEMORY_PERMISSION_DENIED", expected.getError().getCode());
                }
            }
            MemoryConfigurationGuard admin = guardFor(null);
            for (APIMessage api : vmSwitchMessages("admin", key[0], key[1])) {
                if (!(api instanceof APIDeleteResourceConfigMsg)) { // its capacity rule needs the repository
                    interceptAsMediator(admin, api);
                }
            }
        }
    }

    @Test
    public void otherVmSettingsOfATenantAreNotChecked() throws Exception {
        // A tenant session would be denied: passing shows the switch check was not reached.
        MemoryConfigurationGuard tenant = guardFor(Collections.singletonList("host-1"));
        for (APIMessage api : vmSwitchMessages("tenant", "vm", "cpu.hotplug.enabled")) {
            if (!(api instanceof APIDeleteResourceConfigMsg)) {
                tenant.intercept(api);
            }
        }
        APICreateVmInstanceMsg create = new APICreateVmInstanceMsg();
        create.setSession(session("tenant"));
        tenant.intercept(create);
    }

    private static MemoryConfigurationGuard guardFor(List<String> accessible) throws Exception {
        MemoryConfigurationGuard guard = new MemoryConfigurationGuard();
        Field field = MemoryConfigurationGuard.class.getDeclaredField("memoryOptimizationManager");
        field.setAccessible(true);
        field.set(guard, MemoryReadAuthorizationTest.managerFor(accessible));
        return guard;
    }

    /** The API mediator hands a message only to the interceptors registered for its class; null stands for every class. */
    @SuppressWarnings("rawtypes")
    private static void interceptAsMediator(MemoryConfigurationGuard guard, APIMessage api) {
        List<Class> classes = guard.getMessageClassToIntercept();
        if (classes == null || classes.stream().anyMatch(clazz -> ((Class<?>) clazz).isInstance(api))) {
            guard.intercept(api);
        }
    }

    /** Like the premium API that clones VMs: no APICreateMessage, but its system tags go to the new VMs. */
    private static class CloneLikeMsg extends APIMessage {
    }

    private static SessionInventory session(String account) {
        SessionInventory session = new SessionInventory();
        session.setAccountUuid(account);
        return session;
    }

    /** Every way a VM setting is set, changed or removed: by API, as a system tag, or when the VM is created or cloned. */
    private static List<APIMessage> vmSwitchMessages(String account, String category, String name) {
        String tag = String.format("resourceConfig::%s::%s::false", category, name);
        APIUpdateResourceConfigMsg update = new APIUpdateResourceConfigMsg();
        update.setCategory(category); update.setName(name); update.setValue("false"); update.setResourceUuid("vm-1");
        APIUpdateResourceConfigsMsg.ResourceConfigAO config = new APIUpdateResourceConfigsMsg.ResourceConfigAO();
        config.setCategory(category); config.setName(name); config.setValue("false");
        APIUpdateResourceConfigsMsg updates = new APIUpdateResourceConfigsMsg();
        updates.setResourceUuid("vm-1"); updates.setResourceConfigs(Collections.singletonList(config));
        APIDeleteResourceConfigMsg delete = new APIDeleteResourceConfigMsg();
        delete.setCategory(category); delete.setName(name); delete.setResourceUuid("vm-1");
        APICreateSystemTagMsg systemTag = new APICreateSystemTagMsg();
        systemTag.setResourceUuid("vm-1"); systemTag.setTag(tag);
        APICreateSystemTagsMsg systemTags = new APICreateSystemTagsMsg();
        systemTags.setResourceUuid("vm-1"); systemTags.setTags(Collections.singletonList(tag));
        APICreateVmInstanceMsg create = new APICreateVmInstanceMsg();
        create.setSystemTags(Collections.singletonList(tag));
        CloneLikeMsg clone = new CloneLikeMsg();
        clone.setSystemTags(Collections.singletonList(tag));
        List<APIMessage> messages = Arrays.<APIMessage>asList(update, updates, delete, systemTag, systemTags, create, clone);
        messages.forEach(api -> api.setSession(session(account)));
        return messages;
    }

    @Test public void operationFailureCarriesItsResolvedErrorCodeFromConstruction() {
        MemoryOperationException failure = new MemoryOperationException(MemoryErrors.error("MEMORY_INVALID_SCOPE", "invalid Host"));
        ErrorCode error = failure.getErrorCode();
        assertNotNull(error);
        assertSame(error, failure.getErrorCode());
        assertSame(error, failure.getErrorCode());
        assertEquals("MEMORY_INVALID_SCOPE", error.getCode());
        assertEquals("invalid Host", error.getDetails());
    }

    @Test
    public void everyMemoryErrorHasChineseCategoryWithoutEmbeddedEnglishLabels() throws Exception {
        Path mapping = productRoot.resolve("conf/i18n/globalErrorCodeMapping/global-error-zh_CN.json");
        assertTrue("Chinese global error mapping not found", Files.isRegularFile(mapping));
        String json = new String(Files.readAllBytes(mapping), StandardCharsets.UTF_8);
        Pattern entry = Pattern.compile("\\\"(ORG_ZSTACK_MEMORY_(?:1[1][0-4][0-9]{2}|11999))\\\"\\s*:\\s*\\\"([^\\\"]*)\\\"");
        Matcher matcher = entry.matcher(json);
        int count = 0;
        while (matcher.find()) {
            String errorCode = matcher.group(1);
            String value = matcher.group(2).replace("%s", "").replace("%d", "");
            value = value.replace("ZRAM", "");
            if ("ORG_ZSTACK_MEMORY_11009".equals(errorCode)) {
                value = value.replace("systemctl status zram-memory", "").replace("zram-memory", "");
            }
            assertFalse("English category text remains in Chinese mapping: " + value,
                    Pattern.compile("(?i)\\b[a-z]{2,}\\b").matcher(value).find());
            count++;
        }
        assertEquals("all memory error categories must be checked", 20, count);
    }

    @Test
    public void eachHostOutcomeIsReportedAsAPlatformBatchResult() {
        Map<String, String> outcomes = new LinkedHashMap<>();
        outcomes.put("host1", "success");
        outcomes.put("host2", "Failed: KSM_NATIVE_PROFILE_UNSUPPORTED");
        outcomes.put("host3", "MEMORY_HOST_BUSY: An operation is running");
        outcomes.put("host4", "MEMORY_RESULT_CONVERGING: HOST_DISCONNECTED");
        outcomes.put("host5", "Canceled");
        outcomes.put("host6", "Skipped: the job timed out");
        // The UI reads the LongJob results of every resource the same way, a failed Host included.
        Map<?, ?> job = JSONObjectUtil.toObject(MemoryClusterOperationReply.jobResult(outcomes), LinkedHashMap.class);
        List<?> results = (List<?>) job.get("results");
        assertEquals(6, results.size());
        String[][] expected = {
                {"host1", null, null},
                {"host2", "MEMORY_HOST_OPERATION_FAILED", "KSM_NATIVE_PROFILE_UNSUPPORTED"},
                {"host3", "MEMORY_HOST_BUSY", "An operation is running"},
                {"host4", "MEMORY_RESULT_CONVERGING", "HOST_DISCONNECTED"},
                {"host5", "MEMORY_HOST_OPERATION_CANCELED", "the job was canceled before this Host"},
                {"host6", "MEMORY_HOST_OPERATION_SKIPPED", "the job timed out"}};
        for (int i = 0; i < expected.length; i++) {
            Map<?, ?> result = (Map<?, ?>) results.get(i);
            assertEquals(expected[i][0], result.get("uuid"));
            assertEquals(expected[i][1] == null, result.get("success"));
            Map<?, ?> error = (Map<?, ?>) result.get("error");
            if (expected[i][1] == null) {
                assertNull(error);
                continue;
            }
            assertEquals(expected[i][1], error.get("code"));
            assertEquals(expected[i][2], error.get("details"));
            assertNotNull(error.get("description"));
        }
    }

    @Test
    public void unknownBusinessCodeRetainsCodeAndDiagnostic() {
        String diagnostic = "unrecognized backend rejection detail";
        ErrorCode code = MemoryErrors.error("MEMORY_UNDECLARED_REASON", diagnostic);
        assertEquals("MEMORY_UNDECLARED_REASON", code.getCode());
        assertEquals(diagnostic, code.getDetails());
        assertEquals("ORG_ZSTACK_MEMORY_11999", code.getGlobalErrorCode());
        assertArrayEquals(new String[]{diagnostic}, code.getFormatArgs());

        i18n.localizeErrorCode(code, "en_US");
        assertTrue(code.getMessage().contains(diagnostic));
        i18n.localizeErrorCode(code, "zh_CN");
        assertTrue(code.getMessage().contains("未知的内存优化错误"));
        assertTrue(code.getMessage().contains(diagnostic));
        ErrorCode serialized = JSONObjectUtil.toObject(JSONObjectUtil.toJsonString(code), ErrorCode.class);
        assertEquals("MEMORY_UNDECLARED_REASON", serialized.getCode());
        assertEquals(diagnostic, serialized.getDetails());
        assertEquals("ORG_ZSTACK_MEMORY_11999", serialized.getGlobalErrorCode());
        assertArrayEquals(new String[]{diagnostic}, serialized.getFormatArgs());
    }

    @Test
    public void everyMemorySourceCodeHasUniqueDeclaredMetadata() throws Exception {
        Path source = productRoot.resolve("plugin/kvm/src/main/java/org/zstack/kvm/memory");
        assertTrue("memory source directory not found", Files.isDirectory(source));
        Pattern pattern = Pattern.compile("\\\"(MEMORY_[A-Z0-9_]+)\\\"");
        Set<String> businessCodes = new HashSet<>();
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            paths.filter(path -> path.toString().endsWith(".java")).forEach(path -> {
                try {
                    String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
                    Matcher matcher = pattern.matcher(text);
                    while (matcher.find()) {
                        String businessCode = matcher.group(1);
                        // MEMORY_COMPONENT_UPGRADE_REQUIRED is an Agent converging reason, not an error code.
                        if ("MEMORY_ERROR".equals(businessCode)
                                || "MEMORY_UNKNOWN_ERROR".equals(businessCode)
                                || "MEMORY_COMPONENT_UPGRADE_REQUIRED".equals(businessCode)) {
                            continue;
                        }
                        businessCodes.add(businessCode);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        Set<Integer> ids = new HashSet<>();
        for (String businessCode : businessCodes) {
            MemoryErrors error = MemoryErrors.fromBusinessCode(businessCode);
            assertNotSame("missing metadata mapping for " + businessCode, MemoryErrors.UNKNOWN, error);
            assertTrue("metadata id must be unique: " + error, ids.add(error.getId()));
            assertNotNull(errorFacade.instantiateErrorCode(error.toString(), businessCode));
        }
        assertEquals(19, businessCodes.size());
    }

    @Test
    public void serviceStopErrorHasLocalizedCategoryAndPreservesDiagnostics() {
        assertLocalized("MEMORY_SERVICE_NOT_STOPPED", 11045, "controller is still active",
                "Memory optimization service has not stopped", "内存优化服务尚未停止");
    }

    @Test public void lifecycleErrorsUseTheSameRegisteredMetadataAndFallback() throws Exception {
        Method method = MemoryLifecycleHooks.class.getDeclaredMethod("error", String.class, String.class);
        method.setAccessible(true);
        for (String businessCode : new String[]{"MEMORY_RESULT_UNKNOWN", "MEMORY_UNDECLARED_LIFECYCLE_ERROR"}) {
            ErrorCode expected = MemoryErrors.error(businessCode, "same-boot identity unresolved");
            ErrorCode actual = (ErrorCode) method.invoke(new MemoryLifecycleHooks(), businessCode, "same-boot identity unresolved");
            assertEquals(expected.getCode(), actual.getCode());
            assertEquals(expected.getDescription(), actual.getDescription());
            assertEquals(expected.getGlobalErrorCode(), actual.getGlobalErrorCode());
            assertArrayEquals(expected.getFormatArgs(), actual.getFormatArgs());
            assertEquals(expected.getDetails(), actual.getDetails());
            assertTrue(actual.getGlobalErrorCode(), actual.getGlobalErrorCode().startsWith("ORG_ZSTACK_MEMORY_"));
        }
    }

    @Test public void memoryZqlTargetsKeepInfrastructureReadPermissionIncludingNestedQueries() {
        String[] queries = {
                "query HostMemoryState.hostUuid,status",
                "count HostMemoryState",
                "query Host.uuid restrict by (HostMemoryState.status='Applied')",
                "query Host.uuid left join HostMemoryState on Host.uuid=HostMemoryState.hostUuid",
                "query Host.uuid where uuid in (query HostMemoryState.hostUuid where status='Applied')",
                "query VmInstance.uuid where hostUuid in (query Host.uuid where uuid in "
                        + "(query HostMemoryState.hostUuid where status='Unknown'))",
                "query Host.uuid where hypervisorType='KVM' and (uuid='other' or uuid not in "
                        + "(query hostmemorystate.hostUuid where activeJobUuid is not null))"
        };
        for (String query : queries) {
            for (String account : new String[]{null, "tenant"}) {
                org.zstack.header.identity.SessionInventory session = null;
                if (account != null) {
                    session = new org.zstack.header.identity.SessionInventory();
                    session.setAccountUuid(account);
                }
                try {
                    checkMemoryZql(query, session, MemoryReadAuthorizationTest.managerFor(
                            java.util.Collections.singletonList("host-1")));
                    fail("memory target must not bypass the read boundary: " + query);
                } catch (org.zstack.header.errorcode.OperationFailureException expected) {
                    assertEquals("MEMORY_PERMISSION_DENIED", expected.getErrorCode().getCode());
                    assertEquals("ORG_ZSTACK_MEMORY_11016", expected.getErrorCode().getGlobalErrorCode());
                }
            }
            org.zstack.header.identity.SessionInventory admin = new org.zstack.header.identity.SessionInventory();
            admin.setAccountUuid("admin");
            checkMemoryZql(query, admin, MemoryReadAuthorizationTest.managerFor(null));
        }
    }

    @Test public void memoryZqlGuardDoesNotChangeUnrelatedQueriesOrMatchQuotedValues() {
        checkMemoryZql("query Host.uuid where name='HostMemoryState'", null,
                MemoryReadAuthorizationTest.managerFor(java.util.Collections.emptyList()));
        checkMemoryZql("query VmInstance.uuid where uuid in (query VmNic.vmInstanceUuid)", null,
                MemoryReadAuthorizationTest.managerFor(java.util.Collections.emptyList()));
    }

    private void checkMemoryZql(String text, org.zstack.header.identity.SessionInventory session,
                                MemoryOptimizationManager manager) {
        org.zstack.zql.antlr4.ZQLParser parser = new org.zstack.zql.antlr4.ZQLParser(
                new org.antlr.v4.runtime.CommonTokenStream(new org.zstack.zql.antlr4.ZQLLexer(
                        new org.antlr.v4.runtime.ANTLRInputStream(text))));
        org.zstack.header.zql.ASTNode.Query query = text.startsWith("count ")
                ? parser.count().accept(new org.zstack.zql.ast.parser.visitors.CountVisitor())
                : parser.query().accept(new org.zstack.zql.ast.parser.visitors.QueryVisitor());
        assertEquals("test must exercise a valid parsed query", 0, parser.getNumberOfSyntaxErrors());
        try {
            org.zstack.zql.ZQLContext.cleanAPISession();
            if (session != null) {
                org.zstack.zql.ZQLContext.putAPISession(session);
            }
            ((org.zstack.header.zql.MarshalZQLASTTreeExtensionPoint) manager).marshalZQLASTTree(query);
        } finally {
            org.zstack.zql.ZQLContext.cleanAPISession();
        }
    }

    private void assertLocalized(String businessCode, int metadataId, String diagnostic,
                                 String english, String chinese) {
        ErrorCode code = MemoryErrors.error(businessCode, diagnostic);
        assertEquals(businessCode, code.getCode());
        assertEquals(metadataDescription(metadataId), code.getDescription());
        assertEquals(diagnostic, code.getDetails());
        assertEquals("ORG_ZSTACK_MEMORY_" + metadataId, code.getGlobalErrorCode());
        assertArrayEquals(new String[]{diagnostic}, code.getFormatArgs());
        assertTrue(Platform.getErrorCounter().containsKey("MEMORY_ERROR"));

        i18n.localizeErrorCode(code, "en_US");
        assertTrue(code.getMessage(), code.getMessage().contains(english));
        i18n.localizeErrorCode(code, "zh_CN");
        assertTrue(code.getMessage(), code.getMessage().contains(chinese));
        assertTrue(code.getMessage(), code.getMessage().contains(diagnostic));
        ErrorCode serialized = JSONObjectUtil.toObject(JSONObjectUtil.toJsonString(code), ErrorCode.class);
        assertEquals(businessCode, serialized.getCode());
        assertEquals(diagnostic, serialized.getDetails());
        assertEquals("ORG_ZSTACK_MEMORY_" + metadataId, serialized.getGlobalErrorCode());
        assertTrue(serialized.getMessage(), serialized.getMessage().contains(diagnostic));
    }

    private String metadataDescription(int metadataId) {
        if (metadataId == 11027) {
            return "Invalid Scope in memory optimization";
        }
        if (metadataId == 11045) {
            return "Memory Optimization Service Has Not Stopped";
        }
        if (metadataId == 11052) {
            return "Result Needs Administrator in memory optimization";
        }
        throw new AssertionError("unexpected metadata id " + metadataId);
    }
}
