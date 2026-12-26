package copper.smelter.util;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses {@code .json} and {@code .hjson} configuration files into Gson {@link JsonObject} instances
 * without requiring an external HJSON runtime dependency.
 */
public final class JsonSupport {

    private static final Gson GSON = new Gson();
    private static final Pattern TRAILING_COMMA = Pattern.compile(",\\s*([}\\]])");
    private static final Pattern UNQUOTED_KEY_LINE = Pattern.compile(
            "^(\\s*)([A-Za-z_][A-Za-z0-9_.-]*)\\s*:(.*)$");
    private static final Pattern NUMBER_LITERAL = Pattern.compile(
            "^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$");

    private JsonSupport() {
    }

    public static JsonObject parseFile(File file) throws IOException {
        String raw = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        return parseString(raw, file.getName().toLowerCase().endsWith(".hjson"), file.getAbsolutePath());
    }

    public static JsonObject parseString(String raw, boolean hjsonHint, String sourceName) {
        String content = stripBom(raw);
        if (!hjsonHint) {
            try {
                return requireObject(JsonParser.parseString(content), sourceName);
            } catch (JsonSyntaxException ignored) {
                // Fall back to permissive HJSON cleanup below
            }
        }
        String normalized = normalizeHjson(content);
        try {
            return requireObject(JsonParser.parseString(normalized), sourceName);
        } catch (JsonSyntaxException e) {
            throw new IllegalArgumentException("Invalid JSON/HJSON in " + sourceName + ": " + e.getMessage(), e);
        }
    }

    private static JsonObject requireObject(JsonElement element, String sourceName) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("Expected a JSON object at root of " + sourceName);
        }
        return element.getAsJsonObject();
    }

    private static String stripBom(String text) {
        if (text != null && !text.isEmpty() && text.charAt(0) == '\uFEFF') {
            return text.substring(1);
        }
        return text == null ? "" : text;
    }

    static String normalizeHjson(String input) {
        String withoutTripleQuotes = replaceTripleQuotedStrings(input);
        String withoutComments = stripComments(withoutTripleQuotes);
        String normalizedLines = normalizeKeyValueLines(withoutComments);
        return TRAILING_COMMA.matcher(normalizedLines).replaceAll("$1");
    }

    private static String replaceTripleQuotedStrings(String input) {
        if (!input.contains("'''")) {
            return input;
        }
        StringBuilder out = new StringBuilder(input.length());
        int len = input.length();
        boolean inDoubleQuote = false;
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (inDoubleQuote) {
                out.append(c);
                if (c == '\\' && i + 1 < len) {
                    out.append(input.charAt(++i));
                } else if (c == '"') {
                    inDoubleQuote = false;
                }
                continue;
            }
            if (c == '"') {
                inDoubleQuote = true;
                out.append(c);
            } else if (c == '\'' && i + 2 < len && input.charAt(i + 1) == '\'' && input.charAt(i + 2) == '\'') {
                int end = input.indexOf("'''", i + 3);
                if (end < 0) {
                    out.append(input.substring(i));
                    break;
                }
                String body = input.substring(i + 3, end);
                if (body.startsWith("\r\n")) {
                    body = body.substring(2);
                } else if (body.startsWith("\n")) {
                    body = body.substring(1);
                }
                out.append(GSON.toJson(body));
                i = end + 2;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String stripComments(String input) {
        StringBuilder out = new StringBuilder(input.length());
        int len = input.length();
        boolean inString = false;
        char stringQuote = 0;

        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < len) {
                    out.append(input.charAt(++i));
                } else if (c == stringQuote) {
                    inString = false;
                }
                continue;
            }

            if (c == '"' || c == '\'') {
                inString = true;
                stringQuote = c;
                out.append(c);
            } else if (c == '/' && i + 1 < len && input.charAt(i + 1) == '/') {
                while (i + 1 < len && input.charAt(i + 1) != '\n') {
                    i++;
                }
            } else if (c == '#') {
                while (i + 1 < len && input.charAt(i + 1) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < len && input.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(input.charAt(i) == '*' && input.charAt(i + 1) == '/')) {
                    if (input.charAt(i) == '\n') {
                        out.append('\n');
                    }
                    i++;
                }
                i++; // consume '/'
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String normalizeKeyValueLines(String input) {
        String[] lines = input.split("\n", -1);
        StringBuilder out = new StringBuilder(input.length() + 32);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("\"")) {
                Matcher m = UNQUOTED_KEY_LINE.matcher(line);
                if (m.matches()) {
                    String indent = m.group(1);
                    String key = m.group(2);
                    String rest = m.group(3);
                    line = indent + "\"" + key + "\":" + normalizeValueTail(rest);
                }
            }
            out.append(line);
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static String normalizeValueTail(String rest) {
        String trimmed = rest.trim();
        if (trimmed.isEmpty()) {
            return rest;
        }
        boolean hasTrailingComma = trimmed.endsWith(",");
        String core = hasTrailingComma ? trimmed.substring(0, trimmed.length() - 1).trim() : trimmed;
        if (core.isEmpty()
                || core.startsWith("{")
                || core.startsWith("[")
                || core.startsWith("\"")
                || core.startsWith("'")
                || "true".equals(core)
                || "false".equals(core)
                || "null".equals(core)
                || NUMBER_LITERAL.matcher(core).matches()) {
            return rest;
        }
        return " " + GSON.toJson(core) + (hasTrailingComma ? "," : "");
    }
}
