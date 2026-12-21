package org.zstack.header.longjob;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

public final class LongJobDataSanitizer {
    private static final int MAX_DEPTH = 64;
    private static final TypeAdapter<JsonElement> JSON_ELEMENT = new Gson().getAdapter(JsonElement.class);
    private static final Pattern URI_SCHEME = Pattern.compile("(?<![a-zA-Z0-9+.-])[a-zA-Z][a-zA-Z0-9+.-]*+://");
    private static final Pattern URI_IN_TEXT = Pattern.compile("(?<![a-zA-Z0-9+.-])[a-zA-Z][a-zA-Z0-9+.-]*+://[^\\s<>]++");
    private static final Pattern SYSTEM_TAG = Pattern.compile("(?<![a-zA-Z0-9_.-])([a-zA-Z][a-zA-Z0-9_.-]*+)::");
    private static final Pattern INLINE_CREDENTIAL = Pattern.compile(
            "(?i)(?<![\\w])(?:bearer\\h++|(?:password|passwd|pwd|token|api[_-]?key)\\h*+=\\h*+)[^\\r\\n]*+");
    private static final Pattern CREDENTIAL_SUFFIX = Pattern.compile(".*(?:pwd|sessionids?|sessionuuids?|passphrases?|tokens?|tokenids?|accesskeys?|accesskeyids?|privkeys?|privatekeys?|privatekeycontent|apikeys?|cookies?|signature)$");

    private LongJobDataSanitizer() {
    }

    public static String sanitize(String data) {
        if (data == null) {
            return null;
        }
        try {
            JsonElement value = parseJson(data);
            if (!value.isJsonObject() && !value.isJsonArray()) {
                return "{}";
            }
            return sanitize(value, 0).toString();
        } catch (RuntimeException ignored) {
            return "{}";
        }
    }

    private static JsonElement parseJson(String text) {
        checkNestingDepth(text);
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setLenient(false);
            JsonElement value = JSON_ELEMENT.read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new JsonSyntaxException("trailing data after JSON value");
            }
            return value;
        } catch (IOException e) {
            throw new JsonSyntaxException(e);
        }
    }

    private static void checkNestingDepth(String text) {
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == '{' || c == '[') {
                if (++depth > MAX_DEPTH) {
                    throw new JsonSyntaxException("JSON nesting exceeds public job data limit");
                }
            } else if (c == '}' || c == ']') {
                depth--;
            }
        }
    }

    private static JsonElement sanitize(JsonElement value, int depth) {
        if (depth >= MAX_DEPTH) {
            return new JsonObject();
        }
        if (value.isJsonObject()) {
            JsonObject safe = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) {
                if (!isCredential(entry.getKey()) || isModelSetting(entry.getKey(), entry.getValue())) {
                    safe.add(entry.getKey(), sanitize(entry.getValue(), depth + 1));
                }
            }
            return safe;
        }
        if (value.isJsonArray()) {
            JsonArray safe = new JsonArray();
            for (JsonElement entry : value.getAsJsonArray()) {
                safe.add(sanitize(entry, depth + 1));
            }
            return safe;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String original = value.getAsString();
            String text = original.trim();
            if (text.startsWith("{") || text.startsWith("[") || text.startsWith("\"") || text.startsWith("\\")) {
                try {
                    JsonElement parsed = parseJson(text);
                    JsonElement safe = sanitize(parsed, depth + 1);
                    return safe.equals(parsed) ? value : new JsonPrimitive(safe.toString());
                } catch (JsonParseException ignored) {
                    if (hasJsonStructure(text)) {
                        return new JsonPrimitive("{}");
                    }
                }
            }
            return new JsonPrimitive(sanitizeText(original, depth));
        }
        return value;
    }

    private static boolean isModelSetting(String name, JsonElement value) {
        return value.isJsonPrimitive() && (("max_tokens".equals(name) && value.getAsJsonPrimitive().isNumber())
                || ("isSecret".equals(name) && value.getAsJsonPrimitive().isBoolean()));
    }

    private static boolean hasJsonStructure(String text) {
        int start = 0;
        while (start < text.length() && (Character.isWhitespace(text.charAt(start))
                || text.charAt(start) == '"' || text.charAt(start) == '\\')) {
            start++;
        }
        if (start == text.length() || (text.charAt(start) != '{' && text.charAt(start) != '[')) {
            return false;
        }
        int first = start + 1;
        while (first < text.length() && Character.isWhitespace(text.charAt(first))) {
            first++;
        }
        if (first == text.length()) {
            return true;
        }
        char token = text.charAt(first);
        if (text.charAt(start) == '[' && Character.isLetter(token) && text.indexOf(']', first) >= 0
                && text.indexOf('"', first) < 0 && text.indexOf('{', first) < 0 && text.indexOf(',', first) < 0) {
            return false;
        }
        if (token == '{' || token == '[' || token == '}' || token == ']' || token == '-'
                || Character.isDigit(token)) {
            return true;
        }
        for (int i = first; i < text.length(); i++) {
            if (":,\"'\\".indexOf(text.charAt(i)) >= 0) {
                return true;
            }
        }
        int end = first;
        while (end < text.length() && Character.isLetter(text.charAt(end))) {
            end++;
        }
        String literal = text.substring(first, end);
        return !literal.isEmpty() && ("true".startsWith(literal) || "false".startsWith(literal)
                || "null".startsWith(literal));
    }

    private static String sanitizeText(String original, int depth) {
        return depth >= MAX_DEPTH ? "{}" : sanitizeEmbeddedJson(original, depth);
    }

    // A credential in the last line also covers any following JSON on that line.
    private static boolean appendPlainText(StringBuilder result, String original, int depth) {
        if (hasMalformedAuthority(original)) {
            result.append("{}");
            return true;
        }
        StringBuilder tagged = new StringBuilder();
        boolean maskedTail = sanitizeSystemTags(original, tagged);
        String text = stripEmbeddedUserInfo(tagged.toString());
        Matcher urls = URI_IN_TEXT.matcher(text);
        StringBuffer safe = new StringBuffer();
        while (urls.find()) {
            String candidate = urls.group();
            String quote = urls.start() == 0 ? "" : text.substring(urls.start() - 1, urls.start());
            boolean quoted = (quote.equals("'") || quote.equals("\"")) && candidate.endsWith(quote);
            String url = quoted ? candidate.substring(0, candidate.length() - 1) : candidate;
            urls.appendReplacement(safe, Matcher.quoteReplacement(stripUriCredentials(url, depth + 1) + (quoted ? quote : "")));
        }
        urls.appendTail(safe);
        Matcher credentials = INLINE_CREDENTIAL.matcher(safe);
        int cursor = 0;
        while (credentials.find()) {
            result.append(safe, cursor, credentials.start()).append("*****");
            cursor = credentials.end();
            maskedTail |= cursor == safe.length();
        }
        result.append(safe, cursor, safe.length());
        return maskedTail;
    }

    private static String stripEmbeddedUserInfo(String text) {
        Matcher schemes = URI_SCHEME.matcher(text);
        StringBuilder safe = new StringBuilder();
        int cursor = 0;
        while (schemes.find()) {
            if (schemes.start() < cursor) {
                continue;
            }
            int end = schemes.end();
            while (end < text.length() && !Character.isWhitespace(text.charAt(end))
                    && "/?#".indexOf(text.charAt(end)) < 0) {
                end++;
            }
            String authority = text.substring(schemes.end(), end);
            int at = authority.lastIndexOf('@');
            if (at < 0) {
                continue;
            }
            try {
                new URI(text.substring(schemes.start(), end));
            } catch (URISyntaxException ignored) {
                return "{}";
            }
            safe.append(text, cursor, schemes.end());
            cursor = schemes.end() + at + 1;
        }
        return safe.append(text, cursor, text.length()).toString();
    }

    private static boolean hasMalformedAuthority(String text) {
        Matcher schemes = URI_SCHEME.matcher(text);
        while (schemes.find()) {
            int end = schemes.end();
            while (end < text.length() && !Character.isWhitespace(text.charAt(end))
                    && "/?#".indexOf(text.charAt(end)) < 0) {
                end++;
            }
            String authority = text.substring(schemes.end(), end);
            if (schemes.start() > 0) {
                char quote = text.charAt(schemes.start() - 1);
                if ((quote == '\'' || quote == '"') && authority.endsWith(String.valueOf(quote))) {
                    authority = authority.substring(0, authority.length() - 1);
                }
            }
            if (authority.startsWith("[") || authority.contains("@")) {
                continue;
            }
            int colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                for (int i = colon + 1; i < authority.length(); i++) {
                    if (!Character.isDigit(authority.charAt(i))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean sanitizeSystemTags(String text, StringBuilder safe) {
        Matcher tags = SYSTEM_TAG.matcher(text);
        int cursor = 0;
        while (tags.find(cursor)) {
            if (!isCredential(tags.group(1))) {
                safe.append(text, cursor, tags.end());
                cursor = tags.end();
                continue;
            }
            safe.append(text, cursor, tags.end()).append("*****");
            cursor = tags.end();
            while (cursor < text.length() && text.charAt(cursor) != '\r' && text.charAt(cursor) != '\n') {
                cursor++;
            }
            if (cursor == text.length()) {
                return true;
            }
        }
        safe.append(text, cursor, text.length());
        return false;
    }

    private static String sanitizeEmbeddedJson(String text, int depth) {
        StringBuilder safe = new StringBuilder();
        int cursor = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '{' && c != '[') {
                continue;
            }
            int first = i + 1;
            while (first < text.length() && Character.isWhitespace(text.charAt(first))) {
                first++;
            }
            if (first == text.length() || (c == '{' ? "\"\\}" : "\"\\{[]-0123456789tfn").indexOf(text.charAt(first)) < 0) {
                continue;
            }
            int end = jsonEnd(text, i);
            if (end < 0) {
                appendPlainText(safe, text.substring(cursor, i), depth);
                return safe.append("{}").toString();
            }
            String candidate = text.substring(i, end + 1);
            if (isIpv6Literal(candidate)) {
                i = end;
                continue;
            }
            if (appendPlainText(safe, text.substring(cursor, i), depth)) {
                while (end + 1 < text.length() && text.charAt(end + 1) != '\r' && text.charAt(end + 1) != '\n') {
                    end++;
                }
            } else {
                safe.append(sanitizeEmbeddedCandidate(candidate, depth));
            }
            cursor = end + 1;
            i = end;
        }
        appendPlainText(safe, text.substring(cursor), depth);
        return safe.toString();
    }

    private static String sanitizeEmbeddedCandidate(String candidate, int depth) {
        try {
            JsonElement parsed = parseJson(candidate);
            JsonElement safe = sanitize(parsed, depth + 1);
            return safe.equals(parsed) ? candidate : safe.toString();
        } catch (JsonParseException ignored) {
            String decoded;
            try {
                decoded = parseJson("\"" + candidate + "\"").getAsString();
            } catch (JsonParseException invalid) {
                return malformedEmbeddedJson(candidate, depth);
            }
            try {
                JsonElement parsed = parseJson(decoded);
                return sanitize(parsed, depth + 1).toString();
            } catch (JsonParseException invalid) {
                return malformedEmbeddedJson(candidate, depth);
            }
        }
    }

    private static String malformedEmbeddedJson(String text, int depth) {
        boolean marker = text.contains("{") && text.indexOf(':') < 0
                && text.indexOf(',') < 0 && text.indexOf('=') < 0;
        if (hasJsonStructure(text) && !marker) {
            return "{}";
        }
        StringBuilder safe = new StringBuilder();
        safe.append(text.charAt(0));
        appendPlainText(safe, text.substring(1, text.length() - 1), depth);
        safe.append(text.charAt(text.length() - 1));
        return safe.toString();
    }

    private static boolean isIpv6Literal(String text) {
        if (!text.startsWith("[") || !text.endsWith("]")) {
            return false;
        }
        try {
            return new URI("http://" + text).getHost() != null;
        } catch (URISyntaxException ignored) {
            return false;
        }
    }

    private static int jsonEnd(String text, int start) {
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    quoted = false;
                }
            } else if (c == '"' && (i == start || text.charAt(i - 1) != '\\')) {
                quoted = true;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if ((c == '}' || c == ']') && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static String stripUriCredentials(String text, int depth) {
        try {
            URI uri = new URI(text);
            String authority = uri.getRawAuthority();
            if (authority == null) {
                return text.contains("@") ? "{}" : text;
            }
            int start = text.indexOf("://") + 3;
            int at = authority.lastIndexOf('@');
            String safe = text.substring(0, start) + authority.substring(at + 1)
                    + text.substring(start + authority.length());
            String rawFragment = uri.getRawFragment();
            if (rawFragment != null) {
                safe = safe.substring(0, safe.indexOf('#') + 1) + sanitizeText(rawFragment, depth + 1);
            }
            String query = uri.getRawQuery();
            if (query == null) {
                return safe;
            }
            String[] parameters = query.split("&", -1);
            StringBuilder safeQuery = new StringBuilder();
            for (String parameter : parameters) {
                String filtered = sanitizeQueryParameter(parameter, depth);
                if (filtered == null) {
                    continue;
                }
                if (safeQuery.length() > 0) {
                    safeQuery.append('&');
                }
                safeQuery.append(filtered);
            }
            int question = safe.indexOf('?');
            int fragment = safe.indexOf('#', question);
            return safe.substring(0, question) + (safeQuery.length() == 0 ? "" : "?" + safeQuery)
                    + (fragment < 0 ? "" : safe.substring(fragment));
        } catch (URISyntaxException ignored) {
            return text.contains("@") || text.contains("?") ? "{}" : text;
        }
    }

    private static String sanitizeQueryParameter(String parameter, int depth) {
        String[] pair = parameter.split("=", 2);
        if (isCredentialQueryKey(pair[0])) {
            return null;
        }
        if (pair.length == 1) {
            return parameter;
        }
        if (URI_IN_TEXT.matcher(pair[1]).lookingAt()) {
            return pair[0] + "=" + sanitizeText(pair[1], depth + 1);
        }
        String decoded = decodeUrlComponent(pair[1]);
        if (decoded == null) {
            return pair[0] + "={}";
        }
        String safe = sanitizeText(decoded, depth + 1);
        if (safe.equals(decoded)) {
            return parameter;
        }
        try {
            return pair[0] + "=" + URLEncoder.encode(safe, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isCredentialQueryKey(String key) {
        String decoded = decodeUrlComponent(key);
        return decoded == null || isCredential(decoded);
    }

    private static String decodeUrlComponent(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (IllegalArgumentException ignored) {
            return null;
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isCredential(String name) {
        String key = name.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
        return key.equals("session") || key.equals("sessionuuid") || key.equals("sessionid")
                || key.contains("password") || key.contains("passwd") || key.contains("secret") || key.contains("credential")
                || CREDENTIAL_SUFFIX.matcher(key).matches()
                || key.equals("authorization") || key.equals("cookie");
    }
}
