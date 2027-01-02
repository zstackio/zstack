package org.zstack.kvm.memory;

import org.junit.Test;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.*;
import static org.junit.Assert.*;

public class MemorySummaryRulesTest {
    private MemoryStateVO current(String host, long sampledAt, String state) {
        MemoryStateVO value = new MemoryStateVO(); value.setHostUuid(host);
        value.setLastSampleTime(sampledAt); value.setState(state); return value;
    }
    private Map<String, Integer> reasons(MemoryStateVO... rows) {
        return MemorySummaryRules.summarize(Collections.singletonList("a"), Arrays.asList(rows), now).getCurrentStatus();
    }
    @Test public void requestedHostsGetTheSameMetricsAndQualityAsHostStates() {
        Map<String, Object> fresh = new LinkedHashMap<>();
        fresh.put("formulaVersion", "mechanism-estimate-v1"); fresh.put("quality", "Fresh");
        fresh.put("sampleTime", now - 1000); fresh.put("totalSavedEstimateBytes", 120L); fresh.put("zramBytes", 20L);
        Map<String, Object> old = new LinkedHashMap<>(fresh);
        old.put("sampleTime", now - MemoryMetricsPresentation.DISPLAY_TTL_MILLIS - 1000);
        MemoryStateVO a = current("a", now, "{}"), b = current("b", now, "{}");
        Map<String, Map<String, Object>> samples = new HashMap<>();
        samples.put("a", fresh); samples.put("b", old);

        List<MemoryHostSavingsInventory> hosts = MemorySummaryRules.hostDetails(
                Arrays.asList("a", "b", "missing"), Arrays.asList(b, a), samples, now);

        assertEquals(3, hosts.size());
        assertEquals("a", hosts.get(0).getHostUuid());
        assertEquals(MemoryMetricsPresentation.metrics(fresh, now), hosts.get(0).getMetrics());
        assertEquals("Fresh", hosts.get(0).getQuality());
        assertEquals(Long.valueOf(now - 1000), hosts.get(0).getSampleTime());
        assertEquals("b", hosts.get(1).getHostUuid());
        assertEquals("Stale", hosts.get(1).getQuality());
        assertEquals("missing", hosts.get(2).getHostUuid());
        assertEquals("Unknown", hosts.get(2).getQuality());
        assertTrue(hosts.get(2).getMetrics().isEmpty());
        assertNull(hosts.get(2).getSampleTime());
    }
    @Test public void hotMemoryServiceStateUsesOnlyCurrentHostObservations() {
        String absent = "{\"hotMemory\":{\"serviceState\":\"absent\"}}";
        List<MemoryHostSavingsInventory> hosts = MemorySummaryRules.hostDetails(
                Arrays.asList("absent", "oldAgent", "expired", "future", "failedRead"),
                Arrays.asList(current("absent", now, absent), current("oldAgent", now, "{}"),
                        current("expired", now - MemoryMetricsPresentation.DISPLAY_TTL_MILLIS, absent),
                        current("future", now + 5001, absent),
                        current("failedRead", now, "{\"hotMemory\":{\"serviceState\":\"unknown\"}}")),
                Collections.emptyMap(), now);
        assertEquals("absent", hosts.get(0).getHotMemoryServiceState());
        assertNull(hosts.get(1).getHotMemoryServiceState());
        assertNull(hosts.get(2).getHotMemoryServiceState());
        assertNull(hosts.get(3).getHotMemoryServiceState());
        assertEquals("unknown", hosts.get(4).getHotMemoryServiceState());
    }

    @Test public void aHostWhoseSampleCannotBeReadIsCountedOnceAsUnknown() {
        // Paused is seen before the unreadable sample time; the Host is not counted twice.
        String state = "{\"control\":\"paused\",\"ksm\":{\"enabled\":true},"
                + "\"savings\":{\"quality\":\"Fresh\",\"sampleTime\":\"soon\",\"totalSavedEstimateBytes\":1}}";
        assertEquals(Collections.singletonMap("unknown", 1), reasons(current("a", now, state)));
    }

    @Test public void theHostsWhoseSamplesCannotBeReadAreNamedOnceForTheSummaryError() {
        String state = "{\"control\":\"paused\",\"ksm\":{\"enabled\":true},"
                + "\"savings\":{\"quality\":\"Fresh\",\"sampleTime\":\"soon\",\"totalSavedEstimateBytes\":1}}";
        Map<String, String> unreadable = new LinkedHashMap<>();
        MemorySummaryRules.summarize(Arrays.asList("a", "b", "c"),
                Arrays.asList(current("a", now, state), current("b", now, "{broken"), current("c", now, "{}")), now, unreadable);
        assertEquals(new HashSet<>(Arrays.asList("a", "b")), unreadable.keySet());
    }

    @Test public void currentReasonsUseActualSwitchesNotZeroOrDesiredConfiguration() {
        String zero = "\"savings\":{\"quality\":\"Fresh\",\"sampleTime\":300000,\"totalSavedEstimateBytes\":0}";
        Map<String, Integer> unknown = reasons(current("a", now, "{" + zero + "}"));
        assertEquals(Integer.valueOf(1), unknown.get("unknown"));
        assertFalse(unknown.containsKey("enabledNoSavings"));
        String off = "{\"ksm\":{\"enabled\":false},\"zram\":{\"efficiencyEnabled\":false}," + zero + "}";
        assertEquals(Integer.valueOf(1), reasons(current("a", now, off)).get("disabled"));
        assertFalse(reasons(current("a", now, off)).containsKey("enabledNoSavings"));
        String on = off.replace("\"enabled\":false", "\"enabled\":true");
        assertEquals(Integer.valueOf(1), reasons(current("a", now, on)).get("enabledNoSavings"));
        String positive = on.replace("\"totalSavedEstimateBytes\":0", "\"totalSavedEstimateBytes\":120");
        Map<String, Integer> active = reasons(current("a", now, positive));
        assertEquals(Integer.valueOf(1), active.get("active"));
        assertFalse(active.containsKey("unknown"));
    }
    @Test public void expiredOrMissingSamplesDoNotClaimCurrentOffOrNoVms() {
        String off = "{\"ksm\":{\"enabled\":false},\"zram\":{\"efficiencyEnabled\":false},\"vms\":{},\"inventoryComplete\":true}";
        assertEquals(Collections.singletonMap("stale", 1), reasons(current("a", now - 90000, off)));
        assertEquals(Collections.singletonMap("noRunningVms", 1), reasons(current("a", now,
                "{\"vms\":{},\"inventoryComplete\":true}")));
        assertEquals(Collections.singletonMap("unknown", 1), reasons(current("a", now,
                "{\"vms\":{},\"inventoryComplete\":false}")));
        assertEquals(Collections.singletonMap("unknown", 1), reasons());
    }
    @Test public void statusCountsAreScopedDeduplicatedAndSeparateFromMetricTime() {
        MemoryStateVO a = current("a", now, "{\"capabilities\":{\"rebootRequired\":true,\"zram\":false,\"zramReasonCode\":\"REBOOT_REQUIRED\"}}");
        MemoryStateVO b = current("unrequested", now, "{\"capabilities\":{\"supported\":false}}");
        MemorySummaryInventory summary = MemorySummaryRules.summarize(Arrays.asList("a", "a"), Arrays.asList(a, a, b), now);
        assertEquals(Collections.singletonMap("rebootRequired", 1), summary.getCurrentStatus());
        assertEquals(Long.valueOf(now), summary.getCurrentStatusSampleTime());
        assertNull(summary.getSampleTime());
        assertNull(summary.getTotalSavedEstimateBytes());
    }
    @Test public void independentlySupportedKsmDoesNotHideZramLimitationsOrReadErrors() {
        String state = "{\"capabilities\":{\"supported\":true,\"ksm\":true,\"zram\":false,\"zramReasonCode\":\"UNSUPPORTED_RECLAIM_KERNEL\"},"
                + "\"ksm\":{\"enabled\":true},\"zram\":{\"serviceState\":\"active\",\"reason\":\"host-cpu-state failed\","
                + "\"status\":{\"host\":{\"safe\":false}}},\"control\":\"paused\"}";
        Map<String, Integer> counts = reasons(current("a", now, state));
        for (String reason : Arrays.asList("unsupported", "conditionsUnmet", "error", "paused")) {
            assertEquals(Integer.valueOf(1), counts.get(reason));
        }
        assertFalse(counts.containsKey("disabled"));
    }
    @Test public void capabilityUnknownIsNotPresentedAsConditionsUnmet() {
        String state = "{\"capabilities\":{\"supported\":true,\"ksm\":true,"
                + "\"zram\":false,\"zramReasonCode\":\"CAPABILITY_UNKNOWN\"}}";
        Map<String, Integer> counts = reasons(current("a", now, state));
        assertEquals(Integer.valueOf(1), counts.get("unknown"));
        assertFalse(counts.containsKey("conditionsUnmet"));
    }
    @Test public void observationQueriesBypassOnlyHostStatusGate() {
        for (String action : Arrays.asList("state", "accounting", "writeback-backends")) {
            assertTrue(action, MemoryOptimizationManager.readOnlyAgentQuery(action, Collections.emptyMap()));
        }
        for (String action : Arrays.asList("apply", "vm-efficiency", "capabilities", "reconcile", "migration-hold", "drain-start",
                "drain-status", "lifecycle-pause", "capacity", "host-cpu", "vm-policy",
                "vm-management", "vm-management-shard-stage", "vm-management-shard-commit",
                "vm-management-shard-cancel", "tuning-state", "capacity-state", "host-cpu-state",
                "vm-policy-state")) {
            assertFalse(action, MemoryOptimizationManager.readOnlyAgentQuery(action, Collections.emptyMap()));
        }
    }
    @Test public void exactTtlBoundaryIsExcluded() {
        MemorySummaryInventory result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(sample("a", now - 90000, "")), now);
        assertNull(result.getTotalSavedEstimateBytes());
        assertEquals(0, result.getCoveredHosts());
    }
    private final long now = 300000;
    private MemoryStateVO sample(String host, long timestamp, String extra) {
        MemoryStateVO result = new MemoryStateVO(); result.setHostUuid(host);
        result.setState("{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\",\"quality\":\"Fresh\","
                + "\"sampleTime\":" + timestamp + ",\"ksmOrdinaryBytes\":100,\"ksmZeroBytes\":20,"
                + "\"ksmTotalBytes\":120,\"zramBytes\":30,\"totalSavedEstimateBytes\":150" + extra + "}}");
        return result;
    }
    @Test public void completeSameWindowNeverAddsSubtotalTwice() {
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b"),
                Arrays.asList(sample("a", now, ""), sample("b", now + 1000, "")), now);
        assertEquals(Long.valueOf(300), result.getTotalSavedEstimateBytes());
        assertEquals(Long.valueOf(240), result.getKsmTotalBytes());
        assertEquals(2, result.getCoveredHosts()); assertEquals("Fresh", result.getQuality());
    }
    @Test public void diskSwapHasASeparateSubtotalAlreadyIncludedInTheExistingTotal() {
        MemoryStateVO row = sample("a", now, ",\"diskSwapBytes\":50,\"metricQuality\":{"
                + "\"ksm_ordinary\":\"observed\",\"ksm_zero\":\"observed\","
                + "\"ksm_total\":\"observed\",\"zram\":\"observed\",\"disk_swap\":\"observed\"}") ;
        row.setState(row.getState().replace("\"totalSavedEstimateBytes\":150", "\"totalSavedEstimateBytes\":200"));
        MemorySummaryInventory result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(row), now);
        assertEquals(Long.valueOf(200), result.getTotalSavedEstimateBytes());
        assertEquals(Long.valueOf(50), result.getDiskSwapBytes());
        assertEquals(1, result.getMetricCoverage().get("diskSwapBytes").get("coveredHosts"));
        assertEquals("Fresh", result.getMetricCoverage().get("diskSwapBytes").get("quality"));
    }
    @Test public void disabledDiskSwapZeroIsCoveredAsDisabledWhileObservedZeroIsFresh() {
        MemoryStateVO disabled = current("disabled", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,\"diskSwapBytes\":0,"
                        + "\"metricQuality\":{\"disk_swap\":\"disabled\"}}}");
        MemorySummaryInventory result = MemorySummaryRules.summarize(Collections.singletonList("disabled"),
                Collections.singletonList(disabled), now);
        assertEquals(1, result.getMetricCoverage().get("diskSwapBytes").get("coveredHosts"));
        assertEquals("Disabled", result.getMetricCoverage().get("diskSwapBytes").get("quality"));
        assertEquals(Long.valueOf(0), result.getDiskSwapBytes());
        assertEquals("a disabled zero is a known part, as for ZRAM and zero pages", "Partial", result.getQuality());
        assertNotNull(result.getSampleTime());

        MemoryStateVO observed = current("observed", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,\"diskSwapBytes\":0,"
                        + "\"metricQuality\":{\"disk_swap\":\"observed\"}}}");
        result = MemorySummaryRules.summarize(Collections.singletonList("observed"),
                Collections.singletonList(observed), now);
        assertEquals(1, result.getMetricCoverage().get("diskSwapBytes").get("coveredHosts"));
        assertEquals("Fresh", result.getMetricCoverage().get("diskSwapBytes").get("quality"));
    }
    @Test public void disabledDiskSwapDoesNotExcludeHostFromTheExistingTotal() {
        MemoryStateVO disabled = sample("disabled", now,
                ",\"diskSwapBytes\":0,\"metricQuality\":{"
                        + "\"ksm_ordinary\":\"observed\",\"ksm_zero\":\"observed\","
                        + "\"ksm_total\":\"observed\",\"zram\":\"observed\","
                        + "\"disk_swap\":\"disabled\"}");
        MemorySummaryInventory result = MemorySummaryRules.summarize(Collections.singletonList("disabled"),
                Collections.singletonList(disabled), now);
        assertEquals(Long.valueOf(150), result.getTotalSavedEstimateBytes());
        assertEquals(1, result.getCoveredHosts());
        assertEquals(1, result.getMetricCoverage().get("diskSwapBytes").get("coveredHosts"));
        assertEquals("Disabled", result.getMetricCoverage().get("diskSwapBytes").get("quality"));
    }
    @Test public void reconciledKsmTotalMayExceedTheInstantaneousKsmCounterSubtotal() {
        MemoryStateVO row = sample("a", now, "");
        row.setState(row.getState().replace("\"ksmTotalBytes\":120", "\"ksmTotalBytes\":8192")
                .replace("\"totalSavedEstimateBytes\":150", "\"totalSavedEstimateBytes\":8222"));
        MemorySummaryInventory result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(row), now);
        assertEquals(Long.valueOf(8192), result.getKsmTotalBytes());
        assertEquals(Long.valueOf(8222), result.getTotalSavedEstimateBytes());
        assertEquals(1, result.getCoveredHosts());
    }
    @Test public void missingOrWrongFormulaAndIncompleteQualityAreNotCompleteSamples() {
        MemoryStateVO missing = sample("a", now, "");
        missing.setState(missing.getState().replace("\"formulaVersion\":\"mechanism-estimate-v1\",", ""));
        assertNull(MemorySummaryRules.summarize(Arrays.asList("a"), Arrays.asList(missing), now).getTotalSavedEstimateBytes());
        MemoryStateVO partial = sample("a", now, ""); partial.setState(partial.getState().replace("Fresh", "Partial"));
        assertNull(MemorySummaryRules.summarize(Arrays.asList("a"), Arrays.asList(partial), now).getTotalSavedEstimateBytes());
    }
    @Test public void aQualityThatIsNotANameMakesOnlyThatSampleUnreadable() {
        for (String quality : Arrays.asList("null", "{}", "[]")) {
            MemoryStateVO broken = sample("a", now, ""); broken.setState(broken.getState().replace("\"Fresh\"", quality));
            Map<String, String> unreadable = new LinkedHashMap<>();
            MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b"),
                    Arrays.asList(broken, sample("b", now, "")), now, unreadable);
            assertEquals("quality " + quality, Collections.singleton("a"), unreadable.keySet());
            assertEquals("quality " + quality, 1, result.getCoveredHosts());
            assertEquals("quality " + quality, Long.valueOf(150), result.getTotalSavedEstimateBytes());
        }
    }
    @Test public void staleAndOtherWindowsDoNotFabricateFullCoverage() {
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b", "c"),
                Arrays.asList(sample("a", now, ""), sample("b", now - 30000, ""), sample("c", now - 100000, "")), now);
        assertEquals(1, result.getCoveredHosts()); assertEquals(3, result.getExpectedHosts());
        assertEquals("Partial", result.getQuality()); assertEquals(Long.valueOf(150), result.getTotalSavedEstimateBytes());
    }
    @Test public void hostsThatReportedJustBeforeTheNewestSampleAreStillCovered() {
        long newest = now + 4000;
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b", "c"),
                Arrays.asList(sample("a", newest, ""), sample("b", now - 3000, ""), sample("c", newest - 29999, "")), newest);
        assertEquals("a Host is not missing because the others reported a moment later", 3, result.getCoveredHosts());
        assertEquals("Fresh", result.getQuality()); assertEquals(Long.valueOf(450), result.getTotalSavedEstimateBytes());
        assertEquals(Long.valueOf(newest), result.getSampleTime());
    }
    @Test public void duplicateHostsAreNotCountedTwiceAndNegativeEstimatesArePreserved() {
        MemoryStateVO negative = sample("a", now, "");
        negative.setState(negative.getState().replace("\"zramBytes\":30", "\"zramBytes\":-130")
                .replace("\"totalSavedEstimateBytes\":150", "\"totalSavedEstimateBytes\":-10"));
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "a"),
                Arrays.asList(negative, negative), now);
        assertEquals(Long.valueOf(-10), result.getTotalSavedEstimateBytes()); assertEquals(1, result.getCoveredHosts());
    }
    @Test public void zramSplitIsOptionalForLegacySamplesButMustBeNonOverlapping() {
        MemoryStateVO first = sample("a", now, ",\"zramNormalBytes\":90,\"zramWritebackBytes\":-60");
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Collections.singletonList("a"), Collections.singletonList(first), now);
        assertEquals(Long.valueOf(90), result.getZramNormalBytes());
        assertEquals(Long.valueOf(-60), result.getZramWritebackBytes());
        assertEquals(1, result.getMetricCoverage().get("zramNormalBytes").get("coveredHosts"));
        assertEquals("Fresh", result.getMetricCoverage().get("zramNormalBytes").get("quality"));
        assertEquals("Fresh", result.getMetricCoverage().get("zramWritebackBytes").get("quality"));

        MemoryStateVO invalid = sample("a", now, ",\"zramNormalBytes\":90,\"zramWritebackBytes\":-50");
        result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(invalid), now);
        assertEquals("Malformed optional split must not erase total savings coverage", 1, result.getCoveredHosts());
        assertEquals("Missing", result.getMetricCoverage().get("zramNormalBytes").get("quality"));
    }

    private MemoryStateVO signedZramSample(String host, long normal, long writeback) {
        MemoryStateVO row = sample(host, now, "");
        JsonObject state = new JsonParser().parse(row.getState()).getAsJsonObject();
        JsonObject savings = state.getAsJsonObject("savings");
        long zram = Math.addExact(normal, writeback);
        savings.addProperty("zramNormalBytes", normal);
        savings.addProperty("zramWritebackBytes", writeback);
        savings.addProperty("zramBytes", zram);
        savings.addProperty("totalSavedEstimateBytes", Math.addExact(120, zram));
        JsonObject quality = new JsonObject();
        for (String metric : Arrays.asList("ksm_ordinary", "ksm_zero", "ksm_total",
                "zram", "zram_ordinary", "zram_writeback")) quality.addProperty(metric, "observed");
        savings.add("metricQuality", quality);
        row.setState(state.toString());
        return row;
    }

    @Test public void signedResidentSavingsPreserveNegativeZeroPositiveAndCoverage() {
        for (long normal : new long[]{-8192, 0, 8192}) {
            MemorySummaryInventory result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                    Collections.singletonList(signedZramSample("a", normal, 0)), now);
            assertEquals(Long.valueOf(normal), result.getZramNormalBytes());
            assertEquals(Long.valueOf(normal), result.getZramBytes());
            assertEquals(Long.valueOf(0), result.getZramWritebackBytes());
            assertEquals(Long.valueOf(120 + normal), result.getTotalSavedEstimateBytes());
            assertEquals(1, result.getMetricCoverage().get("zramNormalBytes").get("coveredHosts"));
            assertEquals("Fresh", result.getMetricCoverage().get("zramNormalBytes").get("quality"));
        }
    }

    @Test public void signedResidentAndPositiveWritebackAggregateAcrossHostsWithoutDoubleCounting() {
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b"),
                Arrays.asList(signedZramSample("a", -8192, 16384),
                        signedZramSample("b", 4096, 2048)), now);
        assertEquals(Long.valueOf(-4096), result.getZramNormalBytes());
        assertEquals(Long.valueOf(18432), result.getZramWritebackBytes());
        assertEquals(Long.valueOf(14336), result.getZramBytes());
        assertEquals(Long.valueOf(14576), result.getTotalSavedEstimateBytes());
        assertEquals(2, result.getMetricCoverage().get("zramNormalBytes").get("coveredHosts"));
        assertEquals("Fresh", result.getMetricCoverage().get("zramNormalBytes").get("quality"));
    }

    @Test public void signedResidentDoesNotMakeInvalidNegativeKsmCountersUsable() {
        MemoryStateVO row = signedZramSample("a", -8192, 0);
        JsonObject state = new JsonParser().parse(row.getState()).getAsJsonObject();
        JsonObject savings = state.getAsJsonObject("savings");
        savings.addProperty("ksmOrdinaryBytes", -100);
        savings.addProperty("ksmZeroBytes", -20);
        savings.addProperty("ksmTotalBytes", -120);
        row.setState(state.toString());
        MemorySummaryInventory result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(row), now);
        assertEquals(Long.valueOf(-8192), result.getZramNormalBytes());
        assertNull(result.getKsmOrdinaryBytes()); assertNull(result.getKsmZeroBytes());
        assertNull(result.getKsmTotalBytes()); assertNull(result.getTotalSavedEstimateBytes());
        assertEquals("Missing", result.getMetricCoverage().get("ksmZeroBytes").get("quality"));
    }

    @Test public void signedResidentUnderflowAndInconsistentSplitStillRejectCoverage() {
        long normal = Long.MIN_VALUE / 2 - 1024;
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b"),
                Arrays.asList(signedZramSample("a", normal, 0), signedZramSample("b", normal, 0)), now);
        assertNull(result.getZramNormalBytes());
        assertEquals("Unknown", result.getMetricCoverage().get("zramNormalBytes").get("quality"));
        MemoryStateVO invalid = signedZramSample("a", -8192, 0);
        invalid.setState(invalid.getState().replace("\"zramNormalBytes\":-8192", "\"zramNormalBytes\":-8193"));
        result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(invalid), now);
        assertNull(result.getZramNormalBytes());
        assertEquals("Missing", result.getMetricCoverage().get("zramNormalBytes").get("quality"));
        assertEquals(Long.valueOf(-8192), result.getZramBytes());
    }

    @Test public void splitSeriesCoverageIsIndependentAndDisabledRequiresExplicitZeroEvidence() {
        MemoryStateVO split = sample("a", now, ",\"zramNormalBytes\":90,\"zramWritebackBytes\":-60");
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b"),
                Collections.singletonList(split), now);
        assertEquals(Long.valueOf(90), result.getZramNormalBytes());
        assertEquals(1, result.getMetricCoverage().get("zramNormalBytes").get("coveredHosts"));
        assertEquals("Partial", result.getMetricCoverage().get("zramNormalBytes").get("quality"));

        MemoryStateVO disabledWithoutValue = current("a", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,"
                        + "\"metricQuality\":{\"zram\":\"disabled\"}}}");
        result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(disabledWithoutValue), now);
        assertEquals("Missing", result.getMetricCoverage().get("zramBytes").get("quality"));
        assertEquals(0, result.getMetricCoverage().get("zramBytes").get("coveredHosts"));
        assertEquals("Missing", result.getMetricCoverage().get("zramNormalBytes").get("quality"));

        MemoryStateVO disabledZeroSplit = current("a", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,\"zramBytes\":0,"
                        + "\"zramNormalBytes\":0,\"zramWritebackBytes\":0,"
                        + "\"metricQuality\":{\"zram\":\"disabled\"}}}");
        result = MemorySummaryRules.summarize(Collections.singletonList("a"),
                Collections.singletonList(disabledZeroSplit), now);
        assertEquals("Disabled", result.getMetricCoverage().get("zramNormalBytes").get("quality"));
        assertEquals(1, result.getMetricCoverage().get("zramNormalBytes").get("coveredHosts"));
        assertEquals("Disabled", result.getMetricCoverage().get("zramWritebackBytes").get("quality"));
    }

    @Test public void partialHostContributesObservedOrdinaryKsmWithoutFabricatingZeroOrTotal() {
        MemoryStateVO partial = current("a", now,
                "{\"capabilities\":{\"ksm\":true,\"zram\":false,"
                + "\"zramReasonCode\":\"UNSUPPORTED_RECLAIM_KERNEL\"},"
                + "\"actual\":{\"ksm\":{\"enabled\":true}},"
                + "\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                + "\"quality\":\"Partial\",\"sampleTime\":300000,"
                + "\"ksmOrdinaryBytes\":100}}");
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Arrays.asList("a", "b", "c"), Collections.singletonList(partial), now);
        assertEquals(Long.valueOf(100), result.getKsmOrdinaryBytes());
        assertNull("missing zero-page counter must remain null", result.getKsmZeroBytes());
        assertNull("incomplete components cannot produce a total", result.getTotalSavedEstimateBytes());
        assertEquals("Partial", result.getQuality());
        assertEquals("coveredHosts retains total-series coverage semantics", 0, result.getCoveredHosts());
        JsonObject coverage = new JsonParser().parse(new Gson().toJson(result)).getAsJsonObject()
                .getAsJsonObject("metricCoverage");
        assertNotNull(coverage);
        assertEquals(3, coverage.getAsJsonObject("ksmOrdinaryBytes").get("expectedHosts").getAsInt());
        assertEquals(1, coverage.getAsJsonObject("ksmOrdinaryBytes").get("coveredHosts").getAsInt());
        assertEquals("Partial", coverage.getAsJsonObject("ksmOrdinaryBytes").get("quality").getAsString());
        assertEquals("Missing", coverage.getAsJsonObject("ksmZeroBytes").get("quality").getAsString());
    }

    @Test public void disabledOptionalZramErrorsDoNotMakeHostError() {
        String state = "{\"capabilities\":{\"ksm\":true,\"zram\":false,"
                + "\"zramReasonCode\":\"UNSUPPORTED_RECLAIM_KERNEL\"},"
                + "\"actual\":{\"ksm\":{\"enabled\":true},"
                + "\"zram\":{\"errors\":[{\"operation\":\"host-cpu-state\","
                + "\"reason\":\"[Errno 2] No such file or directory\"}]}},"
                + "\"savings\":{\"quality\":\"Partial\",\"sampleTime\":300000}}";
        Map<String, Integer> counts = reasons(current("a", now, state));
        assertFalse("unsupported optional ZRAM must not poison Host status", counts.containsKey("error"));
        assertEquals(Integer.valueOf(1), counts.get("unsupported"));
    }

    @Test public void summaryJsonExposesIndependentMetricCoverage() {
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Collections.singletonList("a"), Collections.singletonList(current("a", now,
                        "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                                + "\"quality\":\"Partial\",\"sampleTime\":300000,"
                                + "\"ksmOrdinaryBytes\":100}}")), now);
        String json = new Gson().toJson(result);
        JsonObject root = new JsonParser().parse(json).getAsJsonObject();
        assertTrue("coverage must be reported per metric", root.has("metricCoverage"));
        assertEquals("Missing", root.getAsJsonObject("metricCoverage")
                .getAsJsonObject("ksmZeroBytes").get("quality").getAsString());
        assertEquals("Missing", root.getAsJsonObject("metricCoverage")
                .getAsJsonObject("zramBytes").get("quality").getAsString());
    }

    @Test public void explicitDisabledZramZeroHasItsOwnDisabledCoverage() {
        MemoryStateVO state = current("a", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,"
                        + "\"ksmOrdinaryBytes\":100,\"zramBytes\":0,"
                        + "\"metricQuality\":{\"ksm_ordinary\":\"observed\","
                        + "\"ksm_zero\":\"missing\",\"zram\":\"disabled\"}}}");
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Collections.singletonList("a"), Collections.singletonList(state), now);
        JsonObject coverage = new JsonParser().parse(new Gson().toJson(result)).getAsJsonObject()
                .getAsJsonObject("metricCoverage");
        assertEquals("Disabled", coverage.getAsJsonObject("zramBytes").get("quality").getAsString());
        assertEquals(1, coverage.getAsJsonObject("zramBytes").get("coveredHosts").getAsInt());
    }

    @Test public void metricQualityMissingOrUnknownDoesNotExpandObservedCoverage() {
        MemoryStateVO state = current("a", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,"
                        + "\"ksmOrdinaryBytes\":100,\"metricQuality\":{"
                        + "\"ksm_ordinary\":\"missing\",\"ksm_zero\":\"unknown\"}}}");
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Collections.singletonList("a"), Collections.singletonList(state), now);
        JsonObject coverage = new JsonParser().parse(new Gson().toJson(result)).getAsJsonObject()
                .getAsJsonObject("metricCoverage");
        assertEquals(0, coverage.getAsJsonObject("ksmOrdinaryBytes").get("coveredHosts").getAsInt());
        assertEquals("Missing", coverage.getAsJsonObject("ksmOrdinaryBytes").get("quality").getAsString());
    }

    @Test public void malformedOptionalCountersDoNotEraseObservedOrdinaryKsm() {
        MemoryStateVO observed = current("a", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,"
                        + "\"ksmOrdinaryBytes\":100,\"ksmZeroBytes\":\"bad\","
                        + "\"ksmTotalBytes\":\"bad\",\"zramBytes\":\"bad\"}}");
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Collections.singletonList("a"), Collections.singletonList(observed), now);
        assertEquals(Long.valueOf(100), result.getKsmOrdinaryBytes());
        assertNull(result.getKsmZeroBytes()); assertNull(result.getKsmTotalBytes());
    }

    @Test public void aheadAndBoundarySamplesCannotExpandPerMetricCoverage() {
        MemoryStateVO valid = current("a", now,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":300000,"
                        + "\"ksmOrdinaryBytes\":100}}");
        MemoryStateVO ahead = current("b", now + 6000,
                "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                        + "\"quality\":\"Partial\",\"sampleTime\":306000,"
                        + "\"ksmOrdinaryBytes\":200}}");
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Arrays.asList("a", "b"), Arrays.asList(valid, ahead), now);
        assertEquals(Long.valueOf(100), result.getKsmOrdinaryBytes());
        assertNull(result.getKsmZeroBytes()); assertEquals(0, result.getCoveredHosts());
    }

    @Test public void realKylinMixedObservationKeepsOrdinaryAndDoesNotReportOptionalZramError() throws Exception {
        JsonObject root = MemoryKylinFixture.nativeOff();
        JsonObject inventory = null;
        for (com.google.gson.JsonElement item : root.getAsJsonObject("body").getAsJsonArray("inventories")) {
            JsonObject candidate = item.getAsJsonObject();
            if ("ae99e7222906497281fb3d4141f78833".equals(candidate.get("hostUuid").getAsString())) {
                inventory = candidate; break;
            }
        }
        assertNotNull(inventory);
        JsonObject rawState = new JsonParser().parse(inventory.get("state").getAsString()).getAsJsonObject();
        JsonObject metricQuality = rawState.getAsJsonObject("savings").getAsJsonObject("metricQuality");
        assertEquals("observed", metricQuality.get("ksm_ordinary").getAsString());
        assertEquals("missing", metricQuality.get("ksm_zero").getAsString());
        assertEquals("disabled", metricQuality.get("zram").getAsString());
        MemoryStateVO row = new MemoryStateVO();
        row.setHostUuid(inventory.get("hostUuid").getAsString());
        row.setLastSampleTime(inventory.get("lastSampleTime").getAsLong());
        row.setState(inventory.get("state").getAsString());
        MemorySummaryInventory result = MemorySummaryRules.summarize(
                Collections.singletonList(row.getHostUuid()), Collections.singletonList(row),
                inventory.getAsJsonObject("metrics").get("presentationTime").getAsLong());
        assertEquals(Long.valueOf(163635200), result.getKsmOrdinaryBytes());
        assertNull(result.getKsmZeroBytes()); assertNull(result.getTotalSavedEstimateBytes());
        assertFalse(result.getCurrentStatus().containsKey("error"));
    }

    private MemoryStateVO zeroPages(String host, String zeroQuality, Long zeroBytes) {
        return current(host, now, "{\"savings\":{\"formulaVersion\":\"mechanism-estimate-v1\","
                + "\"quality\":\"Partial\",\"sampleTime\":300000,\"ksmOrdinaryBytes\":100,"
                + (zeroBytes == null ? "" : "\"ksmZeroBytes\":" + zeroBytes + ",")
                + "\"metricQuality\":{\"ksm_ordinary\":\"observed\",\"ksm_zero\":\"" + zeroQuality + "\","
                + "\"ksm_total\":\"partial\"}}}");
    }

    private Map<String, Object> zeroCoverage(List<String> hosts, MemoryStateVO... rows) {
        return MemorySummaryRules.summarize(hosts, Arrays.asList(rows), now).getMetricCoverage().get("ksmZeroBytes");
    }

    @Test public void zeroPagesOfAScopeWhereNoHostCanCountThemAreUnsupported() {
        MemorySummaryInventory result = MemorySummaryRules.summarize(Arrays.asList("a", "b"),
                Arrays.asList(zeroPages("a", "unsupported", null), zeroPages("b", "unsupported", null)), now);
        Map<String, Object> zero = result.getMetricCoverage().get("ksmZeroBytes");
        assertEquals("Unsupported", zero.get("quality"));
        assertEquals(0, zero.get("coveredHosts"));
        assertNull(result.getKsmZeroBytes());
        // Ordinary sharing is still counted, the KSM subtotal is not complete.
        assertEquals(Long.valueOf(200), result.getKsmOrdinaryBytes());
        assertEquals("Fresh", result.getMetricCoverage().get("ksmOrdinaryBytes").get("quality"));
        assertEquals("Missing", result.getMetricCoverage().get("ksmTotalBytes").get("quality"));
    }

    @Test public void zeroPagesCountedOnSomeHostsArePartialAndOtherwiseMissing() {
        MemorySummaryInventory partial = MemorySummaryRules.summarize(Arrays.asList("a", "b"),
                Arrays.asList(zeroPages("a", "unsupported", null), zeroPages("b", "observed", 20L)), now);
        assertEquals("Partial", partial.getMetricCoverage().get("ksmZeroBytes").get("quality"));
        assertEquals(1, partial.getMetricCoverage().get("ksmZeroBytes").get("coveredHosts"));
        assertEquals(Long.valueOf(20), partial.getKsmZeroBytes());
        // Unsupported with a sample still to come, or one that failed, is no complete statistic.
        assertEquals("Missing", zeroCoverage(Arrays.asList("a", "b"), zeroPages("a", "unsupported", null)).get("quality"));
        assertEquals("Missing", zeroCoverage(Arrays.asList("a", "b"),
                zeroPages("a", "unsupported", null), zeroPages("b", "missing", null)).get("quality"));
        assertEquals("Missing", zeroCoverage(Collections.emptyList()).get("quality"));
    }
}
