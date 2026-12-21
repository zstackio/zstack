package org.zstack.test.longjob;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;
import org.zstack.header.longjob.LongJobInventory;
import org.zstack.header.longjob.LongJobVO;
import org.apache.commons.beanutils.PropertyUtils;

import static org.junit.Assert.*;

public class TestLongJobInventorySecurity {
    @Test
    public void publicTextAndTagsDoNotExposeSecretsOrDropModelSettings() {
        JsonObject data = new JsonObject();
        data.addProperty("sshPrivKey", "fixture-key");
        data.addProperty("tag", "password::fixture-first::fixture-second");
        data.addProperty("message", "password=fixture-password Authorization: Bearer fixture-bearer");
        data.addProperty("max_tokens", 512);
        data.addProperty("isSecret", false);
        data.addProperty("label", "[gpu:0] training");

        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        assertFalse(inv.getJobData().contains("fixture-"));
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals(512, safe.get("max_tokens").getAsInt());
        assertFalse(safe.get("isSecret").getAsBoolean());
        assertEquals("[gpu:0] training", safe.get("label").getAsString());
    }

    @Test
    public void publicInventoryDoesNotExposeInternalSession() {
        String raw = "{\"session\":{\"uuid\":\"owner-test-session\"},\"resourceUuid\":\"resource-id\",\"cpuNum\":4}";
        LongJobVO vo = new LongJobVO();
        vo.setJobData(raw);
        LongJobInventory inv = LongJobInventory.valueOf(vo);
        assertFalse(inv.getJobData().contains("owner-test-session"));
        assertEquals(raw, vo.getJobData());
        JsonObject data = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals("resource-id", data.get("resourceUuid").getAsString());
        assertEquals(4, data.get("cpuNum").getAsInt());
    }

    @Test
    public void projectedFieldsAndNestedSerializedMessagesAreSafe() throws Exception {
        String raw = "{\"items\":[{\"session\":{\"uuid\":\"nested-session\"}}],\"payload\":\"{\\\"password\\\":\\\"nested-password\\\",\\\"name\\\":\\\"model\\\"}\",\"credential\":{\"accessKey\":\"test-key\"}}";
        LongJobInventory inv = new LongJobInventory();
        PropertyUtils.setProperty(inv, "jobData", raw);
        assertFalse(inv.getJobData().contains("nested-session"));
        assertFalse(inv.getJobData().contains("nested-password"));
        assertFalse(inv.getJobData().contains("test-key"));
        assertTrue(inv.getJobData().contains("model"));
    }

    @Test
    public void credentialSuffixesAreRemovedFromPublicMappingAndProjection() throws Exception {
        JsonObject credentials = new JsonObject();
        String[] fields = {"apiKey", "sshPrivateKey", "userAccessKey", "secretAccessKey",
                "API_KEY", "ssh-private-key", "USER_ACCESS_KEY", "passwd", "pwd", "tokenId",
                "tokens", "apiKeys", "privateKeyContent", "AWSAccessKeyId", "passphrase", "ownerSessionId"};
        for (String field : fields) {
            credentials.addProperty(field, "fixture-" + field + "-value");
        }
        JsonObject payload = new JsonObject();
        payload.add("nested", credentials);
        payload.addProperty("serialized", credentials.toString());
        String raw = payload.toString();
        LongJobVO vo = new LongJobVO();
        vo.setJobData(raw);
        LongJobInventory mapped = LongJobInventory.valueOf(vo);
        LongJobInventory projected = new LongJobInventory();
        PropertyUtils.setProperty(projected, "jobData", raw);
        for (String field : fields) {
            assertFalse(field, mapped.getJobData().contains("fixture-" + field + "-value"));
            assertFalse(field, projected.getJobData().contains("fixture-" + field + "-value"));
        }
        assertEquals(raw, vo.getJobData());
    }

    @Test
    public void nonCredentialKeysAndOrdinaryTextRemainVisible() {
        JsonObject data = new JsonObject();
        String[] fields = {"monkey", "hockey", "key", "publicKey", "sshPublicKey", "lookupKey"};
        for (String field : fields) {
            data.addProperty(field, "visible-" + field);
        }
        data.addProperty("message", "training [phase 1] {waiting}");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        for (String field : fields) {
            assertEquals("visible-" + field, safe.get(field).getAsString());
        }
        assertEquals("training [phase 1] {waiting}", safe.get("message").getAsString());
    }

    @Test
    public void malformedNestedJsonStringsFailClosed() {
        JsonObject data = new JsonObject();
        data.addProperty("message", "{\"message\":\"unterminated");
        data.addProperty("array", "[\"unterminated");
        data.addProperty("payload", "{\"apiKey\":\"fixture-malformed-credential\"");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals("{}", safe.get("message").getAsString());
        assertEquals("{}", safe.get("array").getAsString());
        assertEquals("{}", safe.get("payload").getAsString());
        assertFalse(inv.getJobData().contains("fixture-malformed-credential"));
    }

    @Test
    public void bracketPrefixedBusinessTextSurvivesPublicMappingAndProjection() throws Exception {
        JsonObject data = new JsonObject();
        data.addProperty("name", "[Ubuntu 22.04] LTS image");
        data.addProperty("description", "[migration] volume ready");
        data.addProperty("message", "[phase 1] {waiting}");
        data.addProperty("details", "[retry-2] connecting");
        data.addProperty("payload", "[phase 1] {waiting}");
        LongJobVO vo = new LongJobVO();
        vo.setJobData(data.toString());
        for (LongJobInventory inv : publicMappings(vo)) {
            assertEquals(data, new JsonParser().parse(inv.getJobData()));
        }
        assertEquals(data.toString(), vo.getJobData());
    }

    @Test
    public void malformedStructuredPayloadsFailClosedInEveryField() throws Exception {
        JsonObject data = new JsonObject();
        data.addProperty("payload", "{\"password\":\"fixture-malformed-payload\"");
        data.addProperty("serialized", "[{\"session\":{\"uuid\":\"fixture-malformed-session\"}}");
        data.addProperty("description", "{\"password\":\"fixture-malformed-description\"");
        data.addProperty("message", "[phase 1] {\"apiKey\":\"fixture-malformed-message\"");
        LongJobVO vo = new LongJobVO();
        vo.setJobData(data.toString());
        for (LongJobInventory inv : publicMappings(vo)) {
            JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
            for (String key : new String[] {"payload", "serialized", "description", "message"}) {
                assertEquals(key, "{}", safe.get(key).getAsString());
            }
        }
        assertEquals(data.toString(), vo.getJobData());
    }

    @Test
    public void imageUrlPasswordsAreNotExposedByPublicMappingOrProjection() throws Exception {
        String[][] urls = {
                {"https://image-user:fixture-url-password@images.example.test:8443/path%20name/image.qcow2?format=qcow2#download",
                        "https://images.example.test:8443/path%20name/image.qcow2?format=qcow2#download"},
                {"https://image%40user:fixture%3Aurl%40password@images.example.test/image.qcow2",
                        "https://images.example.test/image.qcow2"},
                {"http://image-user:fixture-url-password@[2001:db8::1]:8080/image.qcow2",
                        "http://[2001:db8::1]:8080/image.qcow2"},
                {"sftp://image-user:fixture-url-password@images.example.test:2222/image.qcow2",
                        "sftp://images.example.test:2222/image.qcow2"},
                {"https://image-user@images.example.test/image.qcow2",
                        "https://images.example.test/image.qcow2"},
                {"https://image-user:fixture@url@images.example.test/image.qcow2",
                        "https://images.example.test/image.qcow2"}
        };
        for (String[] url : urls) {
            JsonObject payload = new JsonObject();
            payload.addProperty("url", url[0]);
            payload.addProperty("name", "image-with-credentials");
            payload.addProperty("resourceUuid", "fixture-image-uuid");
            JsonObject data = payload.deepCopy();
            data.addProperty("payload", payload.toString());
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
                assertEquals(url[1], safe.get("url").getAsString());
                assertEquals(url[1], new JsonParser().parse(safe.get("payload").getAsString())
                        .getAsJsonObject().get("url").getAsString());
                assertEquals("image-with-credentials", safe.get("name").getAsString());
                assertEquals("fixture-image-uuid", safe.get("resourceUuid").getAsString());
            }
            assertEquals(data.toString(), vo.getJobData());
        }
    }

    @Test
    public void ordinaryUrlsAndTextRemainUnchanged() throws Exception {
        JsonObject data = new JsonObject();
        data.addProperty("url", "https://images.example.test/path%20name/image.qcow2?format=qcow2#download");
        data.addProperty("uploadUrl", "upload://fixture-resource");
        data.addProperty("description", "contact owner@example.test");
        LongJobVO vo = new LongJobVO();
        vo.setJobData(data.toString());
        for (LongJobInventory inv : publicMappings(vo)) {
            assertEquals(data, new JsonParser().parse(inv.getJobData()));
        }
        assertEquals(data.toString(), vo.getJobData());
    }

    @Test
    public void unstructuredContainerLikeTextIsPreservedExactly() throws Exception {
        for (String text : new String[] {"[waiting]", "{waiting}", "{not-json", "[unterminated",
                "  [phase 1] {waiting}  ", "[training] waiting"}) {
            JsonObject data = new JsonObject();
            data.addProperty("value", text);
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                assertEquals(text, new JsonParser().parse(inv.getJobData()).getAsJsonObject()
                        .get("value").getAsString());
            }
            assertEquals(data.toString(), vo.getJobData());
        }
    }

    @Test
    public void malformedUrlUserInfoFailsClosedWhileNonCredentialTextIsPreserved() throws Exception {
        for (String url : new String[] {"https://image-user:fixture url password@images.example.test/image.qcow2",
                "https://image-user:fixture%zz@images.example.test/image.qcow2",
                "https://image-user:fixture-url-password@[invalid/image.qcow2"}) {
            JsonObject data = new JsonObject();
            data.addProperty("url", url);
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                assertEquals("{}", new JsonParser().parse(inv.getJobData()).getAsJsonObject()
                        .get("url").getAsString());
            }
            assertEquals(data.toString(), vo.getJobData());
        }
    }

    @Test
    public void nestedJsonStringEncodingCannotBypassCredentialFiltering() throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("password", "fixture-layered-password");
        payload.addProperty("resourceUuid", "fixture-layered-resource");
        String serialized = payload.toString();
        for (int layers = 1; layers <= 3; layers++) {
            serialized = new com.google.gson.JsonPrimitive(serialized).toString();
            JsonObject data = new JsonObject();
            data.addProperty("payload", serialized);
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                assertFalse(inv.getJobData().contains("fixture-layered-password"));
                assertTrue(inv.getJobData().contains("fixture-layered-resource"));
            }
            assertEquals(data.toString(), vo.getJobData());
        }
        for (String text : new String[] {"{\\\"password\\\":\\\"fixture-broken-encoding", "[1] ready",
                "[\"fixture-broken-array", "[true", "[nul", "{", "["}) {
            JsonObject data = new JsonObject();
            data.addProperty("payload", text);
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                assertEquals("{}", new JsonParser().parse(inv.getJobData()).getAsJsonObject()
                        .get("payload").getAsString());
            }
            assertEquals(data.toString(), vo.getJobData());
        }
    }

    @Test
    public void authorityWithoutUserInfoKeepsAtSignsInThePathOrQuery() throws Exception {
        for (String url : new String[] {"https://images_internal.example.test/path?owner=a@b",
                "https://images_internal.example.test/owner@site/path%20name#part",
                "  HtTpS://[2001:db8::1]:8443/path%20name?owner=a@b#download  "}) {
            JsonObject data = new JsonObject();
            data.addProperty("url", url);
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                assertEquals(url, new JsonParser().parse(inv.getJobData()).getAsJsonObject()
                        .get("url").getAsString());
            }
            assertEquals(data.toString(), vo.getJobData());
        }
    }

    @Test
    public void leadingEscapedJsonContainersFailClosedWithoutChangingOrdinaryBackslashes() throws Exception {
        for (String text : new String[] {"\\\"{\\\"password\\\":\\\"fixture-broken-password",
                "\\\\\\\"[\\\\\\\"fixture-broken-array"}) {
            JsonObject data = new JsonObject();
            data.addProperty("payload", text);
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                assertEquals("{}", new JsonParser().parse(inv.getJobData()).getAsJsonObject()
                        .get("payload").getAsString());
            }
            assertEquals(data.toString(), vo.getJobData());
        }
        for (String text : new String[] {"\\waiting", "\\\\server\\share", "\\\"quoted text"}) {
            JsonObject data = new JsonObject();
            data.addProperty("payload", text);
            LongJobVO vo = new LongJobVO();
            vo.setJobData(data.toString());
            for (LongJobInventory inv : publicMappings(vo)) {
                assertEquals(text, new JsonParser().parse(inv.getJobData()).getAsJsonObject()
                        .get("payload").getAsString());
            }
            assertEquals(data.toString(), vo.getJobData());
        }
    }

    private LongJobInventory[] publicMappings(LongJobVO vo) throws Exception {
        LongJobInventory projected = new LongJobInventory();
        PropertyUtils.setProperty(projected, "jobData", vo.getJobData());
        return new LongJobInventory[] {LongJobInventory.valueOf(vo), projected};
    }

    @Test
    public void excessiveJsonNestingFailsClosedBeforeRecursiveParsing() throws Exception {
        String deeplyNested = "0";
        for (int i = 0; i < 20000; i++) {
            deeplyNested = "[" + deeplyNested + "]";
        }
        LongJobVO vo = new LongJobVO();
        vo.setJobData(deeplyNested);
        for (LongJobInventory inv : publicMappings(vo)) {
            assertEquals("{}", inv.getJobData());
        }
        assertEquals(deeplyNested, vo.getJobData());

        JsonObject data = new JsonObject();
        data.addProperty("payload", deeplyNested);
        vo.setJobData(data.toString());
        for (LongJobInventory inv : publicMappings(vo)) {
            assertEquals("{}", new JsonParser().parse(inv.getJobData()).getAsJsonObject()
                    .get("payload").getAsString());
        }
        assertEquals(data.toString(), vo.getJobData());
    }

    @Test
    public void nestingLimitDoesNotCountBracketsOrEscapedQuotesInsideStrings() throws Exception {
        JsonObject data = new JsonObject();
        StringBuilder text = new StringBuilder("quoted \\\" ");
        for (int i = 0; i < 200; i++) {
            text.append("[{\\\"business\\\"}]");
        }
        data.addProperty("description", text.toString());
        String nested = "0";
        for (int i = 0; i < 63; i++) {
            nested = "[" + nested + "]";
        }
        data.add("nested", new JsonParser().parse(nested));
        LongJobVO vo = new LongJobVO();
        vo.setJobData(data.toString());
        for (LongJobInventory inv : publicMappings(vo)) {
            JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
            assertEquals(text.toString(), safe.get("description").getAsString());
            assertTrue(safe.has("nested"));
        }
    }

    @Test
    public void nullAndUnparseablePayloadsFailClosed() {
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(null);
        assertNull(inv.getJobData());
        inv.setJobData("bad-session-test-secret");
        assertEquals("{}", inv.getJobData());
        inv.setJobData("{}");
        assertEquals("{}", inv.getJobData());
    }
    @Test
    public void credentialsInsideBusinessStringsAreRemovedWithoutLosingContext() {
        LongJobInventory inv = new LongJobInventory();
        JsonObject data = new JsonObject();
        data.addProperty("message", "download https://user:fixture-url-secret@host/path?name=model&token=fixture-query-secret&X-Amz-Signature=fixture-signature failed");
        data.addProperty("tag", "ipmiPassword::fixture-tag-secret");
        data.addProperty("command", "run --data '{\"passwd\":\"fixture-command-secret\",\"name\":\"model\"}' --verbose");
        inv.setJobData(data.toString());
        assertFalse(inv.getJobData().contains("fixture-"));
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals("download https://host/path?name=model failed", safe.get("message").getAsString());
        assertTrue(safe.get("command").getAsString().contains("model"));
        assertTrue(safe.get("command").getAsString().endsWith(" --verbose"));
    }

    @Test
    public void quotedUserInfoAndConsecutiveTagsCannotBypassFiltering() {
        JsonObject data = new JsonObject();
        data.addProperty("message", "download https://user:fixture'password@host/path failed");
        data.addProperty("tags", "name::model token::fixture-tag-secret");
        data.addProperty("broken", "prefix {\"password\":\"fixture-json-secret\",} suffix");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        assertFalse(inv.getJobData().contains("fixture"));
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals("download https://host/path failed", safe.get("message").getAsString());
        assertTrue(safe.get("tags").getAsString().contains("name::model"));
        assertEquals("prefix {} suffix", safe.get("broken").getAsString());
    }

    @Test
    public void credentialValuesRemainMaskedAcrossJsonBoundaries() {
        JsonObject data = new JsonObject();
        data.addProperty("message", "start password=first[1]fixture-tail\nnext [2]");
        data.addProperty("tag", "password::first[1]fixture-tail");
        data.addProperty("auth", "Bearer first{}fixture-tail");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals("start *****\nnext [2]", safe.get("message").getAsString());
        assertEquals("password::*****", safe.get("tag").getAsString());
        assertEquals("*****", safe.get("auth").getAsString());
    }

    @Test
    public void nonJsonBracketsStillFilterPlainTextCredentials() {
        JsonObject data = new JsonObject();
        data.addProperty("message", "prefix [token=fixture] suffix");
        data.addProperty("marker", "run [gpu:0] [test] finished");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals("prefix [*****] suffix", safe.get("message").getAsString());
        assertEquals("run [gpu:0] [test] finished", safe.get("marker").getAsString());
    }

    @Test
    public void embeddedJsonWithEscapedPathKeepsTheFollowingBusinessText() {
        JsonObject nested = new JsonObject();
        nested.addProperty("path", "C:\\models\\");
        nested.addProperty("password", "fixture-path-secret");
        JsonObject data = new JsonObject();
        data.addProperty("message", "run " + nested + " finished");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        String safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject().get("message").getAsString();
        assertFalse(safe.contains("fixture-path-secret"));
        assertTrue(safe.endsWith(" finished"));
        assertTrue(safe.contains("models"));
    }

    @Test(timeout = 10000)
    public void largeOrdinaryAndMalformedAuthorityTextRemainBounded() {
        char[] chars = new char[200000];
        java.util.Arrays.fill(chars, 'a');
        String ordinary = new String(chars);
        JsonObject data = new JsonObject();
        data.addProperty("ordinary", ordinary);
        data.addProperty("malformed", "https://user:" + ordinary + " " + ordinary + "@host/path");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals(ordinary, safe.get("ordinary").getAsString());
        assertEquals("{}", safe.get("malformed").getAsString());
    }

    @Test
    public void malformedEmbeddedStructuresFailClosedWithEncodedKeysAndArrays() {
        JsonObject data = new JsonObject();
        data.addProperty("object", "prefix {\"" + "\\" + "u0070assword\":\"fixture-unicode-secret\",} suffix");
        data.addProperty("array", "prefix [\"fixture-array-secret\",] suffix");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertEquals("prefix {} suffix", safe.get("object").getAsString());
        assertEquals("prefix {} suffix", safe.get("array").getAsString());
    }

    @Test
    public void nestedUrlsInQueryValuesDoNotRetainCredentials() throws Exception {
        String inner = "https://user:fixture-nested-secret@inner.example/file?token=fixture-token&name=model";
        for (String value : new String[] {inner, java.net.URLEncoder.encode(inner, "UTF-8")}) {
            JsonObject data = new JsonObject();
            data.addProperty("message", "download https://outer.example/path?redirect=" + value + " failed");
            LongJobInventory inv = new LongJobInventory();
            inv.setJobData(data.toString());
            assertFalse(inv.getJobData().contains("fixture"));
            assertTrue(inv.getJobData().contains("inner.example"));
            assertTrue(inv.getJobData().contains("model"));
        }
    }

    @Test
    public void anEmailAfterAnOrdinaryUrlIsNotMistakenForUserInfo() {
        String text = "see https://docs.example.test contact owner@example.test";
        JsonObject data = new JsonObject();
        data.addProperty("message", text);
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        assertEquals(text, new JsonParser().parse(inv.getJobData()).getAsJsonObject().get("message").getAsString());
    }

    @Test(timeout = 10000)
    public void nestedUrlDepthAndOutputGrowthRemainBounded() {
        String url = "https://user:fixture-deep-secret@inner.example/file?token=fixture-token";
        for (int i = 0; i < 100; i++) {
            url = "https://outer.example/path?redirect=" + url;
        }
        JsonObject data = new JsonObject();
        data.addProperty("url", url);
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        assertFalse(inv.getJobData().contains("fixture"));
        assertTrue(inv.getJobData().length() <= data.toString().length() * 3);
    }

    @Test
    public void urlsInsidePathsFragmentsAndEmbeddedJsonAreFilteredWithoutCorruptingContext() {
        JsonObject data = new JsonObject();
        data.addProperty("path", "https://outer.example/proxy/https://user:fixture-path@inner.example/file");
        data.addProperty("fragment", "https://outer.example/path#next=https://user:fixture-fragment@inner.example/file?token=fixture-token&name=model");
        JsonObject command = new JsonObject();
        command.addProperty("url", "https://user:fixture-command@inner.example/file?name=model");
        command.addProperty("name", "visible");
        data.addProperty("command", "run " + command + " finished");
        LongJobInventory inv = new LongJobInventory();
        inv.setJobData(data.toString());
        assertFalse(inv.getJobData().contains("fixture"));
        JsonObject safe = new JsonParser().parse(inv.getJobData()).getAsJsonObject();
        assertTrue(safe.get("path").getAsString().contains("outer.example"));
        assertTrue(safe.get("fragment").getAsString().contains("model"));
        String cleaned = safe.get("command").getAsString();
        assertTrue(cleaned.startsWith("run ") && cleaned.endsWith(" finished"));
        JsonObject parsed = new JsonParser().parse(cleaned.substring(4, cleaned.length() - 9)).getAsJsonObject();
        assertEquals("visible", parsed.get("name").getAsString());
        assertEquals("https://inner.example/file?name=model", parsed.get("url").getAsString());
    }

}
