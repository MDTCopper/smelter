package copper.smelter.visibility;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import copper.smelter.util.JsonSupport;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

/**
 * Compile-time container visibility filter matching Copper Loader's {@code ClassFilter}
 * and {@code WildcardPattern} semantics.
 *
 * <p>Each rule is a string in the form {@code "include <pattern>"} or {@code "exclude <pattern>"},
 * where the keyword is case-insensitive and the pattern supports wildcards:
 * {@code *} matches any sequence of characters (including empty) and {@code ?} matches exactly one character.
 * Rules are evaluated top-to-bottom; the first matching rule wins. If no rule matches, the default is deny.</p>
 */
public final class ContainerVisibilityFilter {

    private final List<Rule> rules;

    public ContainerVisibilityFilter() {
        this.rules = new ArrayList<>();
    }

    public ContainerVisibilityFilter(List<String> ruleStrings) {
        this.rules = new ArrayList<>();
        if (ruleStrings != null) {
            for (String rule : ruleStrings) {
                addRule(rule);
            }
        }
    }

    /**
     * Adds a rule string ({@code "include <pattern>"} or {@code "exclude <pattern>"}).
     *
     * @throws RuntimeException if the rule string is invalid
     */
    public void addRule(String txt) {
        rules.add(new Rule(txt));
    }

    /**
     * Adds all rules from another filter.
     */
    public void addAllRules(ContainerVisibilityFilter other) {
        if (other != null) {
            rules.addAll(other.rules);
        }
    }

    /**
     * Removes all rules.
     */
    public void clearRules() {
        rules.clear();
    }

    /**
     * Returns whether this filter has no rules.
     */
    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /**
     * Checks whether a class name passes this filter.
     *
     * @param className fully qualified class name (dots or slashes)
     * @return {@code true} if the class should be visible
     */
    public boolean check(String className) {
        if (rules.isEmpty() || className == null) {
            return false;
        }
        String normalized = className.replace('/', '.');
        for (Rule rule : rules) {
            if (rule.match(normalized)) {
                return rule.type == Rule.Type.Include;
            }
        }
        return false;
    }

    /**
     * Returns a new filter with the same rules.
     */
    public ContainerVisibilityFilter copy() {
        ContainerVisibilityFilter copy = new ContainerVisibilityFilter();
        copy.rules.addAll(this.rules);
        return copy;
    }

    /**
     * Returns whether a class in a Copper dependency JAR is visible to a consumer mod.
     */
    public static boolean isVisible(String className,
                                    ContainerVisibilityFilter exportFilter,
                                    ContainerVisibilityFilter extraImportFilter) {
        boolean exported = exportFilter != null && exportFilter.check(className);
        boolean imported = extraImportFilter != null && extraImportFilter.check(className);
        return exported || imported;
    }

    /**
     * Builds the export filter for a Copper mod from its {@code meta.id} and optional {@code meta.exports} array,
     * auto-appending {@code "include " + modId.replace(':', '.') + ".*"} at the end (matching {@code MetaReaderV1}).
     */
    public static ContainerVisibilityFilter buildExportFilter(String modId, List<String> exportRules) {
        if (modId == null || modId.isBlank()) {
            throw new IllegalArgumentException("Copper mod meta.id must not be empty");
        }
        ContainerVisibilityFilter filter = new ContainerVisibilityFilter();
        if (exportRules != null) {
            for (String rule : exportRules) {
                if (rule != null && !rule.isBlank()) {
                    filter.addRule(rule);
                }
            }
        }
        filter.addRule("include " + modId.trim().replace(':', '.') + ".*");
        return filter;
    }

    /**
     * Reads Copper mod metadata ({@code meta.id} and {@code meta.exports}) from a dependency JAR.
     *
     * @return dependency visibility metadata, or {@code null} if the JAR is not a Copper mod
     *         (no {@code copper.mod.json} / {@code copper.mod.hjson} at JAR root with {@code meta.id})
     */
    public static DependencyVisibility readDependencyModMetadata(File jarFile) throws IOException {
        if (jarFile == null || !jarFile.isFile()) {
            return null;
        }
        try (JarFile jar = new JarFile(jarFile, false, ZipFile.OPEN_READ, Runtime.version())) {
            JarEntry entry = jar.getJarEntry("copper.mod.json");
            boolean isHjson = false;
            if (entry == null) {
                entry = jar.getJarEntry("copper.mod.hjson");
                isHjson = true;
            }
            if (entry == null || entry.isDirectory()) {
                return null;
            }
            String raw;
            try (InputStream in = jar.getInputStream(entry)) {
                raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            JsonObject root = JsonSupport.parseString(raw, isHjson, jarFile.getName() + "!" + entry.getName());
            if (!root.has("meta") || !root.get("meta").isJsonObject()) {
                return null;
            }
            JsonObject meta = root.getAsJsonObject("meta");
            if (!meta.has("id") || !meta.get("id").isJsonPrimitive()) {
                return null;
            }
            String modId = meta.get("id").getAsString().trim();
            if (modId.isEmpty()) {
                return null;
            }
            List<String> exportRules = new ArrayList<>();
            if (meta.has("exports") && meta.get("exports").isJsonArray()) {
                JsonArray exports = meta.getAsJsonArray("exports");
                for (JsonElement item : exports) {
                    if (item != null && item.isJsonPrimitive()) {
                        exportRules.add(item.getAsString());
                    }
                }
            }
            return new DependencyVisibility(modId, buildExportFilter(modId, exportRules));
        }
    }

    /**
     * Reads {@code meta.imports} from the consumer project's {@code copper.mod.json} / {@code copper.mod.hjson}.
     * Each entry maps a dependency mod id to a single rule string or an array of rule strings.
     */
    public static Map<String, ContainerVisibilityFilter> readProjectImports(JsonObject modMeta) {
        if (modMeta == null || !modMeta.has("meta") || !modMeta.get("meta").isJsonObject()) {
            return Collections.emptyMap();
        }
        JsonObject meta = modMeta.getAsJsonObject("meta");
        if (!meta.has("imports") || !meta.get("imports").isJsonObject()) {
            return Collections.emptyMap();
        }
        Map<String, ContainerVisibilityFilter> result = new LinkedHashMap<>();
        JsonObject imports = meta.getAsJsonObject("imports");
        for (Map.Entry<String, JsonElement> entry : imports.entrySet()) {
            String depModId = entry.getKey();
            JsonElement val = entry.getValue();
            if (val == null || val.isJsonNull()) {
                continue;
            }
            ContainerVisibilityFilter filter = new ContainerVisibilityFilter();
            if (val.isJsonPrimitive()) {
                filter.addRule(val.getAsString());
            } else if (val.isJsonArray()) {
                for (JsonElement item : val.getAsJsonArray()) {
                    if (item != null && item.isJsonPrimitive()) {
                        filter.addRule(item.getAsString());
                    }
                }
            }
            if (!filter.isEmpty()) {
                result.put(depModId, filter);
            }
        }
        return result;
    }

    /**
     * Parsed visibility metadata for a Copper dependency mod JAR.
     */
    public static final class DependencyVisibility {
        private final String modId;
        private final ContainerVisibilityFilter exportFilter;

        public DependencyVisibility(String modId, ContainerVisibilityFilter exportFilter) {
            this.modId = modId;
            this.exportFilter = exportFilter;
        }

        public String getModId() {
            return modId;
        }

        public ContainerVisibilityFilter getExportFilter() {
            return exportFilter;
        }
    }

    /**
     * A single include/exclude rule matching {@code copper.loader.container.ClassFilter.Rule}.
     */
    static final class Rule {
        final Type type;
        final WildcardPattern pattern;

        Rule(String rule) {
            boolean valid = false;
            Type parsedType = null;
            WildcardPattern parsedPattern = null;
            try {
                if (rule != null) {
                    String[] parts = rule.trim().split(" ");
                    if (parts.length == 2 && !parts[0].isEmpty() && !parts[1].isEmpty()
                            && !parts[1].startsWith(".") && !parts[1].endsWith(".")) {
                        String keyword = Character.toUpperCase(parts[0].charAt(0))
                                + parts[0].substring(1).toLowerCase();
                        parsedType = Type.valueOf(keyword);
                        parsedPattern = new WildcardPattern(parts[1]);
                        valid = true;
                    }
                }
            } catch (Throwable ignored) {
                valid = false;
            }
            if (!valid) {
                throw new RuntimeException("invalid class filter rule: " + rule);
            }
            this.type = parsedType;
            this.pattern = parsedPattern;
        }

        boolean match(String name) {
            return pattern.match(name);
        }

        enum Type {
            Exclude,
            Include
        }
    }

    /**
     * Simple wildcard pattern matcher matching {@code copper.loader.util.WildcardPattern}.
     * Supports {@code *} (any sequence including empty) and {@code ?} (exactly one character).
     * Consecutive stars are compressed to a single star.
     */
    static final class WildcardPattern {
        private final String pattern;

        WildcardPattern(String pattern) {
            this.pattern = compress(pattern == null ? "" : pattern);
        }

        private static String compress(String pattern) {
            if (pattern.isEmpty()) {
                return pattern;
            }
            StringBuilder sb = new StringBuilder();
            boolean lastStar = false;
            for (int k = 0; k < pattern.length(); k++) {
                char c = pattern.charAt(k);
                if (c == '*') {
                    if (!lastStar) {
                        sb.append('*');
                        lastStar = true;
                    }
                } else {
                    sb.append(c);
                    lastStar = false;
                }
            }
            return sb.toString();
        }

        boolean match(String text) {
            if (text == null) {
                text = "";
            }
            final String p = this.pattern;
            int i = 0;
            int j = 0;
            int starIdx = -1;
            int matchIdx = 0;

            while (i < text.length()) {
                if (j < p.length() && (p.charAt(j) == '?' || p.charAt(j) == text.charAt(i))) {
                    i++;
                    j++;
                } else if (j < p.length() && p.charAt(j) == '*') {
                    starIdx = j;
                    matchIdx = i;
                    j++;
                } else if (starIdx != -1) {
                    j = starIdx + 1;
                    matchIdx++;
                    i = matchIdx;
                } else {
                    return false;
                }
            }

            while (j < p.length() && p.charAt(j) == '*') {
                j++;
            }
            return j == p.length();
        }
    }
}
