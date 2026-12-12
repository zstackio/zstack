package org.zstack.core.log;

import com.google.gson.*;
import org.apache.logging.log4j.util.Strings;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.log.NoLogging;
import org.zstack.header.message.GsonTransient;
import org.zstack.header.message.JsonSchemaBuilder;
import org.zstack.header.message.Message;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.FieldUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.function.Function;
import org.zstack.utils.gson.GsonUtil;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import java.io.Serializable;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Created by MaJin on 2019/9/21.
 */
public class LogSafeGson {
    /**
     * Drops the cached types of classes the class loader defined, e.g. of an unloaded feature plugin.
     */
    public static int forgetTypes(ClassLoader cl) {
        return org.zstack.utils.gson.GsonTypeCache.forget(logSafeGson, cl);
    }

    private static final CLogger logger = Utils.getLogger(LogSafeGson.class);

    /**
     * class and its need be masked fields
     */
    private static final Map<Class, Set<FieldNoLogging>> maskFields = new ConcurrentHashMap<>();
    /**
     * field with annotation @NoLogging(behavior = NoLogging.Behavior.Auto) will be collect to this map
     *
     * when serialize class with autoFields, the specific class will be found (for example, its super class) and
     * then execute serialize.
     *
     * this should be used for base abstractions
     */
    private static final Map<Class, Set<FieldNoLogging>> autoFields = new ConcurrentHashMap<>();

    /**
     * used for class implements Serializable or Message for potential sensitive check
     *
     * this is different from autoFields, because with NoLogging means there are some
     * sensitive fields so more extendable fields check could be used.
     *
     * all class not annotated with NoLogging will be store in potentialSensitiveFields.
     */
    private static final Map<Class, Set<FieldNoLogging>> potentialSensitiveFields = new ConcurrentHashMap<>();

    private static final List<Class<?>> searchClasses = Arrays.asList(Serializable.class, Message.class);
    private static final Gson logSafeGson;
    private static Function<String, String> tagInfoHider = s -> s;
    private static final List<String> TAG_FIELDS = Arrays.asList("systemTags", "userTags");
    private static final List<MessageMasker> messageMaskers = new CopyOnWriteArrayList<>();

    private static class MessageMasker {
        final Class<?> messageClass;
        // asked with the object about to be printed before any copy is made; null: always masked
        final java.util.function.Predicate<Object> needsMasking;
        final Consumer<JsonObject> masker;

        MessageMasker(Class<?> messageClass, java.util.function.Predicate<Object> needsMasking,
                      Consumer<JsonObject> masker) {
            this.messageClass = messageClass;
            this.needsMasking = needsMasking;
            this.masker = masker;
        }
    }
    private static class FieldNoLogging {
        Field field;
        NoLogging annotation;
        Field classNameField;

        private static final Pattern uriPattern = Pattern.compile(":[^:]*@");

        FieldNoLogging(Field field) {
            this.field = field;
        }

        FieldNoLogging(Field field, NoLogging annotation, Class<?> senClz) {
            this.field = field;
            this.annotation = annotation;
            if (!Strings.isEmpty(annotation.classNameField())) {
                this.classNameField = FieldUtils.getField(annotation.classNameField(), senClz);
                if (this.classNameField != null) {
                    this.classNameField.setAccessible(true);
                }
            }
        }

        String getName() {
            return field.getName();
        }

        Object getValue(Object obj) {
            try {
                Object value = field.get(obj);
                if (classNameField == null) {
                    return value;
                }

                Class<?> clz = org.zstack.utils.FeaturePluginClasses.forName((String) classNameField.get(obj));
                return mayHasSensitiveInfo(clz) ? JSONObjectUtil.toObject((String) value, clz) : value;
            } catch (IllegalAccessException | ClassNotFoundException e) {
                return null;
            }
        }

        String getMaskedValue(String raw) {
            return maskedValue(annotation.type(), raw);
        }
    }

    // the masked form of a @NoLogging value of the type
    private static String maskedValue(NoLogging.Type type, String raw) {
        if (type.simple()) {
            return "*****";
        } else if (type.tag()) {
            return tagInfoHider.call(raw);
        } else if (type.longText()) {
            if (raw == null)
                return null;
            return (raw.length() < 20) ? raw : raw.substring(0, 10) + "..." + raw.substring(raw.length() - 10);
        } else {
            return Utils.getLogMaskWords().getOrDefault(raw, FieldNoLogging.uriPattern.matcher(raw).replaceFirst(":*****@"));
        }
    }

    static {
        GsonUtil util = new GsonUtil();
        searchClasses.forEach(it -> util.setInstanceCreator(it, getSerializer()));
        logSafeGson = util.setSerializationExclusionStrategy(new ExclusionStrategy() {
            @Override
            public boolean shouldSkipField(FieldAttributes f) {
                return f.getAnnotation(GsonTransient.class) != null;
            }

            @Override
            public boolean shouldSkipClass(Class<?> clazz) {
                return false;
            }
        }).enableComplexMapKeySerialization().create();

        for (Class<?> baseClz : searchClasses) {
            for (Class<?> clz : BeanUtils.reflections.getSubTypesOf(baseClz)) {
                if (clz.isInterface()) {
                    continue;
                }

                cacheNoLoggingInfo(clz);
            }
        }
    }

    /**
     * The classes of a feature plugin loaded at runtime, which the scan at class initialization did not see.
     */
    public static void addClasses(Collection<Class<?>> classes) {
        jsonMasks.clear();
        for (Class<?> clz : classes) {
            if (!clz.isInterface() && searchClasses.stream().anyMatch(it -> it.isAssignableFrom(clz))) {
                cacheNoLoggingInfo(clz);
            }
        }
    }

    /**
     * Drops the classes of an unloaded feature plugin.
     */
    public static void removeClasses(ClassLoader cl) {
        jsonMasks.clear();
        for (Map<Class, Set<FieldNoLogging>> m : Arrays.asList(maskFields, autoFields, potentialSensitiveFields)) {
            m.keySet().removeIf(clz -> clz.getClassLoader() == cl);
        }
    }

    private static void cacheNoLoggingInfo(Class<?> si) {
        for (Field f : FieldUtils.getAllFields(si)) {
            NoLogging an = f.getAnnotation(NoLogging.class);
            if (an != null) {
                logger.trace(String.format("load @NoLogging annotated class: %s, fields: %s", si.getName(), f.getName()));

                f.setAccessible(true);
                if (an.behavior().auto()) {
                    autoFields.computeIfAbsent(si, k -> new HashSet<>()).add(new FieldNoLogging(f, an, si));
                } else {
                    maskFields.computeIfAbsent(si, k -> new HashSet<>()).add(new FieldNoLogging(f, an, si));
                }
            }

            if (f.getType().isEnum() || f.getType().isAssignableFrom(si)) {
                continue;
            }

            if (Collection.class.isAssignableFrom(f.getType())) {
                Class<?> genericType = FieldUtils.getGenericType(f);
                if (genericType == null || !mayHasSensitiveInfo(genericType)) {
                    continue;
                }
            } else if (!mayHasSensitiveInfo(f.getType())) {
                continue;
            }

            f.setAccessible(true);
            logger.trace(String.format("load potentially sensitive info contained class: %s, fields: %s", si.getName(), f.getName()));
            potentialSensitiveFields.computeIfAbsent(si, k -> new HashSet<>()).add(new FieldNoLogging(f));
        }
    }

    private static <T> JsonSerializer<T> getSerializer() {
        return (o, type, jsonSerializationContext) -> {
            JsonElement jsonElement = logSafeGson.toJsonTree(o);
            if (!jsonElement.isJsonObject()) {
                return jsonElement;
            }
            JsonObject jObj = jsonElement.getAsJsonObject();
            maskFields.getOrDefault(o.getClass(), Collections.emptySet()).forEach(f -> {
                Object obj = f.getValue(o);
                if (obj instanceof Collection) {
                    JsonArray array = new JsonArray();
                    ((Collection<?>) obj).forEach(v -> array.add(f.getMaskedValue(v.toString())));
                    jObj.add(f.getName(), array);
                } else if (obj != null) {
                    jObj.addProperty(f.getName(), f.getMaskedValue(obj.toString()));
                }
            });

            autoFields.getOrDefault(o.getClass(), Collections.emptySet()).forEach(f -> {
                Object si = f.getValue(o);
                if (mayHasSensitiveInfo(si)) {
                    jObj.add(f.getName(), toJsonElement(si));
                } else if (si instanceof Collection) {
                    JsonArray array = new JsonArray();
                    ((Collection<?>) si).forEach(v -> array.add(toJsonElement(v)));
                    jObj.add(f.getName(), array);
                }
            });

            potentialSensitiveFields.getOrDefault(o.getClass(), Collections.emptySet()).forEach(f -> {
                Object si = f.getValue(o);
                if (mayHasSensitiveInfo(si)) {
                    jObj.add(f.getName(), toJsonElement(si));
                } else if (si instanceof Collection) {
                    JsonArray array = new JsonArray();
                    ((Collection<?>) si).forEach(v -> array.add(toJsonElement(v)));
                    jObj.add(f.getName(), array);
                }
            });

            applyMessageMaskers(o.getClass(), o, jObj);
            return jObj;
        };
    }

    public static JsonElement toJsonElement(Object o) {
        if (o == null) {
            return JsonNull.INSTANCE;
        }
        return logSafeGson.toJsonTree(o, getGsonType(o.getClass()));
    }

    public static String toJson(Object o) {
        return logSafeGson.toJson(o, getGsonType(o.getClass()));
    }

    public static boolean needMaskLog(Class clz) {
        return maskFields.containsKey(clz);
    }

    /**
     * only use maskFields and autoFields to check class
     * most likely contains sensitive info which is collected from
     * @NoLogging annotated classes.
     *
     * @param clz the class need check if contains any sensitive field
     * @return if the class has any field annotated by @NoLogging return false
     *         else return true
     */
    private static boolean mostLikelyCommonClass(Class clz) {
        return !maskFields.containsKey(clz) && !autoFields.containsKey(clz);
    }

    public static Message desensitize(Message o) {
        if (o == null || mostLikelyCommonClass(o.getClass())) {
            logger.trace(String.format("%s is not class annotated by @NoLogging, skip desensitize",
                    o != null ? o.getClass().getCanonicalName() : null));
            return o;
        }

        buildSchemaIfNeed(o);
        String retStr = toJson(o);
        Map raw = JSONObjectUtil.toObject(retStr, LinkedHashMap.class);
        Message result = JSONObjectUtil.toObject(retStr, o.getClass());

        try {
            result.restoreFromSchema(raw);
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
        logger.trace(String.format("object class: %s \ntransform sensitive object: %s \n to insensitive object: %s",
                o.getClass().getName(),
                JSONObjectUtil.toJsonString(o),
                JSONObjectUtil.toJsonString(result)));

        return result;
    }

    private static void buildSchemaIfNeed(Message msg) {
        if (msg.getHeaderEntry(CloudBus.HEADER_SCHEMA) != null) {
            return;
        }

        try {
            msg.putHeaderEntry(CloudBus.HEADER_SCHEMA, new JsonSchemaBuilder(msg).build());
        } catch (Exception e) {
            throw new CloudRuntimeException(e);
        }
    }

    public static Map<String, String> getValuesToMask(Object o) {
        Map<String, String> results = new HashMap<>();
        maskFields.getOrDefault(o.getClass(), Collections.emptySet()).forEach(f -> {
            Object obj = f.getValue(o);
            if (obj instanceof Collection) {
                ((Collection<?>) obj).forEach(v -> results.put(v.toString(), f.getMaskedValue(v.toString())));
            } else if (obj != null) {
                results.put(obj.toString(), f.getMaskedValue(obj.toString()));
            }
        });

        autoFields.getOrDefault(o.getClass(), Collections.emptySet()).forEach(f -> {
            Object si = f.getValue(o);
            if (mayHasSensitiveInfo(si)) {
                results.putAll(getValuesToMask(si));
            } else if (si instanceof Collection) {
                ((Collection<?>) si).forEach(v -> {
                    if (mayHasSensitiveInfo(v)) {
                        results.put(v.toString(), f.getMaskedValue(v.toString()));
                    }
                });
            }
        });

        potentialSensitiveFields.getOrDefault(o.getClass(), Collections.emptySet()).forEach(f -> {
            Object si = f.getValue(o);
            if (mayHasSensitiveInfo(si)) {
                results.putAll(getValuesToMask(si));
            } else if (si instanceof Collection) {
                ((Collection<?>) si).forEach(v -> {
                    if (mayHasSensitiveInfo(v)) {
                        results.putAll(getValuesToMask(v));
                    }
                });
            }
        });

        results.remove(Strings.EMPTY);
        return results;
    }

    public static Map<String, NoLogging.Type> getSensitiveFields(Class<?> clz) {
        Map<String, NoLogging.Type> paths = new HashMap<>();
        List<Field> fs = FieldUtils.getAllFields(clz);
        for (Field f : fs) {
            NoLogging an = f.getAnnotation(NoLogging.class);
            if (an != null && an.type() == NoLogging.Type.Simple) {
                paths.put(f.getName(), NoLogging.Type.Simple);
            } else if (mayHasSensitiveInfo(f.getType()) && !f.getType().isEnum() && !f.getType().isAssignableFrom(clz)) {
                String path = f.getName();
                getSensitiveFields(f.getType()).forEach((k, v) -> paths.put(path + '.' + k, v));
            }
        }

        return paths;
    }

    /**
     * Adds a message masker: it masks the JSON object of a message of the class (or of a subclass) as the logs print
     * it, the records keeping the logs' form included, and the REST request log's body read as that message. It runs
     * after the @NoLogging fields and the tags marked sensitive, in the order the maskers were added; one that throws
     * leaves the object as printed without it and the log says so.
     */
    public static void addMessageMasker(Class<?> messageClass, Consumer<JsonObject> masker) {
        messageMaskers.add(new MessageMasker(messageClass, null, masker));
    }

    /**
     * Adds a message masker as {@link #addMessageMasker(Class, Consumer)} does, with a cheap test of the message about
     * to be printed: the JSON object is copied and the masker run only when the test answers true. A test that
     * throws counts as true (the log says so). Where no message object is at hand (the REST request log's body), the
     * masker runs without the test.
     */
    @SuppressWarnings("unchecked")
    public static <T> void addMessageMasker(Class<T> messageClass, java.util.function.Predicate<? super T> needsMasking,
                                            Consumer<JsonObject> masker) {
        java.util.function.Predicate<Object> test = o -> needsMasking.test((T) o);
        messageMaskers.add(new MessageMasker(messageClass, test, masker));
    }

    private static boolean needsMasking(MessageMasker m, Class<?> clz, Object o) {
        if (m.needsMasking == null || o == null) {
            return true;
        }

        try {
            return m.needsMasking.test(o);
        } catch (Throwable t) {
            logger.warn(String.format("the test of the message masker %s failed on a message of %s, which is masked:"
                    + " %s", m.masker.getClass().getName(), clz.getName(), t.getClass().getName()));
            return true;
        }
    }

    private static void applyMessageMaskers(Class<?> clz, Object o, JsonObject json) {
        if (NeedReplyMessage.class.isAssignableFrom(clz)) {
            maskTags(clz, json);
        }

        for (MessageMasker e : messageMaskers) {
            if (!e.messageClass.isAssignableFrom(clz) || !needsMasking(e, clz, o)) {
                continue;
            }

            JsonObject masked = json.deepCopy();
            try {
                e.masker.accept(masked);
            } catch (Throwable t) {
                logger.warn(String.format("the message masker %s failed on a message of %s, which is printed"
                        + " without it: %s", e.masker.getClass().getName(), clz.getName(), t.getClass().getName()));
                continue;
            }
            new ArrayList<>(json.keySet()).forEach(json::remove);
            masked.entrySet().forEach(m -> json.add(m.getKey(), m.getValue()));
        }
    }

    // the first message masker, built in: the tags of a message, each by the tag hider
    private static void maskTags(Class<?> clz, JsonObject json) {
        for (String name : TAG_FIELDS) {
            JsonElement tags = json.get(name);
            if (tags == null || !tags.isJsonArray()) {
                continue;
            }

            JsonArray array = tags.getAsJsonArray();
            for (int i = 0; i < array.size(); i++) {
                JsonElement tag = array.get(i);
                if (!tag.isJsonPrimitive() || !tag.getAsJsonPrimitive().isString()) {
                    continue;
                }

                String masked;
                try {
                    masked = tagInfoHider.call(tag.getAsString());
                } catch (Throwable t) {
                    logger.warn(String.format("the masker of sensitive tags failed on a tag of %s, which is printed"
                            + " as given: %s", clz.getName(), t.getClass().getName()));
                    continue;
                }
                if (masked != null && !masked.equals(tag.getAsString())) {
                    array.set(i, new JsonPrimitive(masked));
                }
            }
        }
    }

    /**
     * The body of a REST request as the request log prints it: the message maskers of the API class applied to the
     * body read as that message (the members of its parameter object, the fields its path sets, its top-level tags),
     * their changes written back where they were read. A body nothing changes, or that is not a JSON object, is
     * returned as it is.
     */
    public static String maskRequestBody(Class<?> apiClass, String parameterName, Map<String, String> pathFields,
                                         String body) {
        JsonObject root;
        try {
            JsonElement e = JsonParser.parseString(body);
            if (!e.isJsonObject()) {
                return body;
            }
            root = e.getAsJsonObject();
        } catch (Exception e) {
            return body;
        }

        JsonElement p = parameterName == null ? null : root.get(parameterName);
        JsonObject params = p != null && p.isJsonObject() ? p.getAsJsonObject() : null;
        JsonObject asMessage = new JsonObject();
        if (params != null) {
            params.entrySet().forEach(m -> asMessage.add(m.getKey(), m.getValue().deepCopy()));
        }
        pathFields.forEach(asMessage::addProperty);
        for (String name : TAG_FIELDS) {
            if (root.has(name)) {
                asMessage.add(name, root.get(name).deepCopy());
            }
        }

        JsonObject before = asMessage.deepCopy();
        applyMessageMaskers(apiClass, null, asMessage);
        if (asMessage.equals(before)) {
            return body;
        }

        for (String name : TAG_FIELDS) {
            if (root.has(name)) {
                writeBack(root, name, asMessage);
            }
        }
        if (params != null) {
            for (String name : new ArrayList<>(params.keySet())) {
                if (!pathFields.containsKey(name)) {
                    writeBack(params, name, asMessage);
                }
            }
        }
        return root.toString();
    }

    private static void writeBack(JsonObject to, String name, JsonObject from) {
        if (from.has(name)) {
            to.add(name, from.get(name));
        } else {
            to.remove(name);
        }
    }

    /**
     * Where the @NoLogging fields of a class are in its JSON text: the names of its own masked members, and the
     * masks of the members holding an object or a list of objects with masked fields. Built from the declared types.
     */
    private static class JsonMask {
        static final JsonMask NONE = new JsonMask();

        final Map<String, NoLogging.Type> masked = new HashMap<>();
        final Map<String, JsonMask> nested = new HashMap<>();

        boolean isEmpty() {
            return masked.isEmpty() && nested.isEmpty();
        }
    }

    // class name -> its mask, JsonMask.NONE when it has no masked field or cannot be resolved; it holds no class, so
    // it keeps no plugin's class loader; a plugin's load or unload clears it
    private static final Map<String, JsonMask> jsonMasks = new ConcurrentHashMap<>();

    private static JsonMask jsonMaskOf(Class<?> clz, Set<Class<?>> visiting) {
        if (!visiting.add(clz)) {
            return JsonMask.NONE;
        }

        JsonMask mask = new JsonMask();
        for (Field f : FieldUtils.getAllFields(clz)) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                continue;
            }

            com.google.gson.annotations.SerializedName sn = f.getAnnotation(com.google.gson.annotations.SerializedName.class);
            String name = sn != null ? sn.value() : f.getName();
            NoLogging an = f.getAnnotation(NoLogging.class);
            if (an != null && !an.behavior().auto()) {
                mask.masked.put(name, an.type());
                continue;
            }

            Class<?> type = f.getType();
            if (Collection.class.isAssignableFrom(type)) {
                type = FieldUtils.getGenericType(f);
            }
            if (type == null || type.isEnum() || type.isPrimitive() || type.getPackage() == null
                    || !type.getPackage().getName().startsWith("org.zstack")) {
                continue;
            }

            JsonMask inner = jsonMaskOf(type, visiting);
            if (!inner.isEmpty()) {
                mask.nested.put(name, inner);
            }
        }
        visiting.remove(clz);
        return mask.isEmpty() ? JsonMask.NONE : mask;
    }

    // the value as the bus log reads it before masking: a text or a number as such, anything else as its JSON
    private static String textOf(JsonElement value) {
        return value.isJsonPrimitive() ? value.getAsString() : value.toString();
    }

    private static void maskJson(JsonObject json, JsonMask mask) {
        mask.masked.forEach((name, type) -> {
            JsonElement value = json.get(name);
            if (value == null || value.isJsonNull()) {
                return;
            }
            if (value.isJsonArray()) {
                JsonArray array = new JsonArray();
                value.getAsJsonArray().forEach(v -> array.add(maskedValue(type, textOf(v))));
                json.add(name, array);
            } else {
                json.addProperty(name, maskedValue(type, textOf(value)));
            }
        });

        mask.nested.forEach((name, inner) -> {
            JsonElement value = json.get(name);
            if (value == null) {
                return;
            }
            if (value.isJsonObject()) {
                maskJson(value.getAsJsonObject(), inner);
            } else if (value.isJsonArray()) {
                value.getAsJsonArray().forEach(v -> {
                    if (v.isJsonObject()) {
                        maskJson(v.getAsJsonObject(), inner);
                    }
                });
            }
        });
    }

    /**
     * The JSON text of an object of the class named, as it was sent, with the values of its @NoLogging fields (also
     * in nested objects and lists of objects, by their declared types) masked as the bus log masks their types;
     * everything else of it as sent, in its order, written compact. Not entered: map values, object arrays; a
     * recursive declared type at its first level only. The very text given when the class has no masked field or cannot be
     * resolved (it is not parsed then); which is known per class after its first call. Throws when the text of a
     * class with masked fields is not a JSON object.
     */
    public static String maskJson(String className, String json) {
        // a get first: computeIfAbsent locks on JDK 8 even when the key is present
        JsonMask mask = jsonMasks.get(className);
        if (mask == null) {
            mask = jsonMasks.computeIfAbsent(className, name -> {
                try {
                    return jsonMaskOf(org.zstack.utils.FeaturePluginClasses.forName(name), new HashSet<>());
                } catch (ClassNotFoundException | LinkageError e) {
                    logger.warn(String.format("cannot find the class %s, its JSON texts are logged as given: %s",
                            name, e.getClass().getName()));
                    return JsonMask.NONE;
                }
            });
        }
        if (mask == JsonMask.NONE) {
            return json;
        }

        JsonObject tree = JsonParser.parseString(json).getAsJsonObject();
        maskJson(tree, mask);
        return tree.toString();
    }

    /**
     * The member of a host agent's reply naming the dotted paths of the fields its handler marked masked.
     */
    public static final String SENSITIVE_FIELDS = "SENSITIVE_FIELDS";
    private static final String SENSITIVE_FIELDS_TEXT = "\"" + SENSITIVE_FIELDS + "\"";
    private static final Pattern REPLY_FIELD_PATH = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");
    // the agent's own expression form, which its @log.sensitive_fields writes into a platform reply (the console
    // screenshot's and the host files' replies): obj['a']['b']; no mark for the management node
    private static final String AGENT_FORM = "obj(\\['[^'\"\\\\]*'\\])+";
    private static final Pattern AGENT_FORM_PATH = Pattern.compile(AGENT_FORM);
    private static final Pattern AGENT_FORM_MEMBER = Pattern.compile(SENSITIVE_FIELDS_TEXT + "\\s*:\\s*\\[\\s*\"" + AGENT_FORM
            + "\"(\\s*,\\s*\"" + AGENT_FORM + "\")*\\s*]");

    /**
     * Whether a reply's SENSITIVE_FIELDS member, as a reply map holds it, marks fields for the management node: false
     * when it is null or a list of the agent's own expressions only, true otherwise (also when it is malformed, which
     * the masking then reports).
     */
    public static boolean isReplyMark(Object member) {
        if (member == null) {
            return false;
        }
        if (!(member instanceof List) || ((List<?>) member).isEmpty()) {
            return true;
        }
        for (Object p : (List<?>) member) {
            if (!(p instanceof String) || !AGENT_FORM_PATH.matcher((String) p).matches()) {
                return true;
            }
        }
        return false;
    }

    // true when every occurrence of the member's name in the text starts a member of the agent's own form only
    private static boolean onlyAgentForm(String body) {
        Matcher m = AGENT_FORM_MEMBER.matcher(body);
        for (int i = body.indexOf(SENSITIVE_FIELDS_TEXT); i >= 0; i = body.indexOf(SENSITIVE_FIELDS_TEXT, i + 1)) {
            m.region(i, body.length());
            if (!m.lookingAt()) {
                return false;
            }
        }
        return true;
    }

    /**
     * An agent's reply body as the logs print it: when it is a JSON object with a top-level SENSITIVE_FIELDS, the
     * values at its paths masked as the agent masks them (each but null, false, zero, empty text, an empty array or
     * object), written compact; else, or when nothing is masked, the very body given (a body without the member's
     * text is not parsed). Never throws: on any failure the body given and one WARN naming no value.
     */
    public static String maskMarkedReply(String body) {
        if (body == null || !body.contains(SENSITIVE_FIELDS_TEXT)) {
            return body;
        }

        try {
            if (onlyAgentForm(body)) {
                return body;
            }
        } catch (Throwable t) {
            logger.warn(String.format("cannot mask the %s of an agent reply, it is logged as given: %s",
                    SENSITIVE_FIELDS, t.getClass().getName()));
            return body;
        }

        try {
            JsonElement reply;
            try {
                reply = JsonParser.parseString(body);
            } catch (JsonParseException e) {
                // a text that is not JSON is no marked reply; a parser that ran out of stack or memory failed
                if (e.getCause() instanceof Error) {
                    throw (Error) e.getCause();
                }
                return body;
            }
            if (!reply.isJsonObject() || !reply.getAsJsonObject().has(SENSITIVE_FIELDS)) {
                return body;
            }
            return maskMarked(reply.getAsJsonObject()) ? reply.toString() : body;
        } catch (Throwable t) {
            logger.warn(String.format("cannot mask the %s of an agent reply, it is logged as given: %s",
                    SENSITIVE_FIELDS, t.getClass().getName()));
            return body;
        }
    }

    /**
     * Masks in place the fields an agent's reply, in its JSON form, names in its top-level SENSITIVE_FIELDS, as
     * {@link #maskMarkedReply(String)} does. Never throws.
     */
    public static void maskMarkedReply(JsonObject reply) {
        try {
            if (reply != null && reply.has(SENSITIVE_FIELDS)) {
                maskMarked(reply);
            }
        } catch (Throwable t) {
            logger.warn(String.format("cannot mask the %s of an agent reply, it is logged as given: %s",
                    SENSITIVE_FIELDS, t.getClass().getName()));
        }
    }

    // true when a value was masked; a member that is not a list of paths masks nothing
    private static boolean maskMarked(JsonObject reply) {
        JsonElement member = reply.get(SENSITIVE_FIELDS);
        List<String> paths = new ArrayList<>();
        if (member.isJsonArray()) {
            for (JsonElement p : member.getAsJsonArray()) {
                if (!p.isJsonPrimitive() || !p.getAsJsonPrimitive().isString()) {
                    paths = null;
                    break;
                } else if (AGENT_FORM_PATH.matcher(p.getAsString()).matches()) {
                    // the agent's own form: no mark, skipped without a word
                    continue;
                } else if (!REPLY_FIELD_PATH.matcher(p.getAsString()).matches()) {
                    paths = null;
                    break;
                }
                paths.add(p.getAsString());
            }
        } else {
            paths = null;
        }
        if (paths == null) {
            logger.warn(String.format("the %s of an agent reply is not a list of field paths, nothing of the reply"
                    + " is masked", SENSITIVE_FIELDS));
            return false;
        }

        boolean masked = false;
        for (String path : paths) {
            String[] names = path.split("\\.");
            JsonObject parent = reply;
            for (int i = 0; parent != null && i < names.length - 1; i++) {
                JsonElement next = parent.get(names[i]);
                parent = next != null && next.isJsonObject() ? next.getAsJsonObject() : null;
            }

            String name = names[names.length - 1];
            if (parent != null && isTruthy(parent.get(name))) {
                parent.addProperty(name, "*****");
                masked = true;
            }
        }
        return masked;
    }

    // the agent's rule: masked unless missing, null, false, zero, empty text, an empty array or object
    private static boolean isTruthy(JsonElement value) {
        if (value == null || value.isJsonNull()) {
            return false;
        } else if (value.isJsonArray()) {
            return value.getAsJsonArray().size() > 0;
        } else if (value.isJsonObject()) {
            return value.getAsJsonObject().size() > 0;
        }

        JsonPrimitive p = value.getAsJsonPrimitive();
        if (p.isBoolean()) {
            return p.getAsBoolean();
        } else if (p.isNumber()) {
            return p.getAsDouble() != 0;
        }
        return !p.getAsString().isEmpty();
    }

    public static void registryTagHider(Function<String, String> hider) {
        tagInfoHider = hider;
    }

    private static boolean mayHasSensitiveInfo(Class<?> clz) {
        Package p = clz.getPackage();
        return p != null && p.getName().startsWith("org.zstack") && searchClasses.stream().anyMatch(it -> it.isAssignableFrom(clz));
    }

    private static boolean mayHasSensitiveInfo(Object obj) {
        return obj != null && mayHasSensitiveInfo(obj.getClass());
    }

    private static Class<?> getGsonType(Class<?> clz) {
        return searchClasses.stream().filter(it -> it.isAssignableFrom(clz)).findFirst().orElse(Object.class);
    }
}
