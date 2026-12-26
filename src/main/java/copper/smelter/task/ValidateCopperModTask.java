package copper.smelter.task;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import copper.smelter.TweakerConfigCollector;
import copper.smelter.util.JsonSupport;
import copper.smelter.visibility.ContainerVisibilityFilter;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Validates {@code copper.mod.json} / {@code copper.mod.hjson} and every referenced mixin config file.
 */
@DisableCachingByDefault(because = "Fast local metadata validation")
public abstract class ValidateCopperModTask extends DefaultTask {

    private static final String[] REQUIRED_STRING_FIELDS = {"id", "name", "author", "version"};

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getResourceDirs();

    @Input
    @Optional
    public abstract Property<String> getModMetaFilePath();

    @Internal
    public abstract DirectoryProperty getProjectDirectory();

    @TaskAction
    public void validate() throws IOException {
        File projectDir = getProjectDirectory().get().getAsFile();
        List<File> resourceDirs = new ArrayList<>(getResourceDirs().getFiles());

        File metaFile = TweakerConfigCollector.findModMetaFile(
                projectDir, resourceDirs, getModMetaFilePath().getOrNull());
        if (metaFile == null || !metaFile.isFile()) {
            throw new GradleException(
                    "Could not find copper.mod.json or copper.mod.hjson in " + projectDir.getAbsolutePath());
        }

        List<String> errors = new ArrayList<>();
        JsonObject root = JsonSupport.parseFile(metaFile);

        if (!root.has("version") || !root.get("version").isJsonPrimitive()
                || !root.get("version").getAsJsonPrimitive().isNumber()
                || root.get("version").getAsInt() != 1) {
            errors.add(metaFile.getName() + ": missing or invalid top-level 'version' (expected integer 1)");
        }

        if (!root.has("meta") || !root.get("meta").isJsonObject()) {
            errors.add(metaFile.getName() + ": missing 'meta' object");
        } else {
            JsonObject meta = root.getAsJsonObject("meta");
            validateMetaFields(meta, metaFile.getName(), errors);

            Map<String, String> mixinRefs = TweakerConfigCollector.extractMixinConfigRefs(root);
            for (Map.Entry<String, String> entry : mixinRefs.entrySet()) {
                String key = entry.getKey();
                String refPath = entry.getValue();
                File configFile = TweakerConfigCollector.resolveMixinConfigFile(projectDir, resourceDirs, refPath);
                if (configFile == null || !configFile.isFile()) {
                    errors.add("meta.mixins." + key + ": referenced file not found: " + refPath);
                    continue;
                }
                validateMixinConfig(configFile, refPath, errors);
            }
        }

        if (!errors.isEmpty()) {
            StringBuilder msg = new StringBuilder("Copper mod validation failed:\n");
            for (String err : errors) {
                msg.append("  - ").append(err).append('\n');
            }
            throw new GradleException(msg.toString().trim());
        }

        getLogger().lifecycle("Validated {}", metaFile.getName());
    }

    public static void validateMetaFields(JsonObject meta, String fileName, List<String> errors) {
        for (String field : REQUIRED_STRING_FIELDS) {
            JsonElement el = meta.get(field);
            if (el == null || !el.isJsonPrimitive() || el.getAsString().isBlank()) {
                errors.add(fileName + ": missing or blank 'meta." + field + "'");
            }
        }

        String modId = null;
        JsonElement idEl = meta.get("id");
        if (idEl != null && idEl.isJsonPrimitive() && !idEl.getAsString().isBlank()) {
            modId = idEl.getAsString().trim();
            if (!isValidCopperModId(modId)) {
                errors.add(fileName + ": invalid 'meta.id': '" + modId + "' (expected 'author:modname')");
                modId = null;
            }
        }

        validateMainField(meta, modId, fileName, errors);

        if (meta.has("custom")) {
            JsonElement customEl = meta.get("custom");
            if (!customEl.isJsonObject()) {
                errors.add(fileName + ": 'meta.custom' must be a JSON object");
            } else {
                for (Map.Entry<String, JsonElement> entry : customEl.getAsJsonObject().entrySet()) {
                    String ns = entry.getKey().trim();
                    if (!isValidCopperModId(ns)) {
                        errors.add(fileName + ": invalid namespace key in 'meta.custom': '"
                                + entry.getKey() + "' (expected 'author:modname')");
                    }
                }
            }
        }

        if (meta.has("languageAdapters")) {
            JsonElement laEl = meta.get("languageAdapters");
            if (!laEl.isJsonObject()) {
                errors.add(fileName + ": 'meta.languageAdapters' must be a JSON object");
            } else {
                for (Map.Entry<String, JsonElement> entry : laEl.getAsJsonObject().entrySet()) {
                    String name = entry.getKey().trim();
                    if (name.isEmpty()) {
                        errors.add(fileName + ": empty key in 'meta.languageAdapters'");
                        continue;
                    }
                    if ("default".equals(name)) {
                        errors.add(fileName + ": cannot override reserved language adapter 'default'");
                        continue;
                    }
                    JsonElement val = entry.getValue();
                    if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()
                            || val.getAsString().isBlank() || containsWhitespace(val.getAsString().trim())) {
                        errors.add(fileName + ": invalid class name in 'meta.languageAdapters." + name + "'");
                    }
                }
            }
        }

        if (meta.has("entrypoints")) {
            JsonElement epEl = meta.get("entrypoints");
            if (!epEl.isJsonObject()) {
                errors.add(fileName + ": 'meta.entrypoints' must be a JSON object");
            } else {
                for (Map.Entry<String, JsonElement> entry : epEl.getAsJsonObject().entrySet()) {
                    String key = entry.getKey().trim();
                    if (key.isEmpty()) {
                        errors.add(fileName + ": empty key in 'meta.entrypoints'");
                        continue;
                    }
                    JsonElement val = entry.getValue();
                    if (val.isJsonArray()) {
                        for (JsonElement item : val.getAsJsonArray()) {
                            validateEntrypointItem(fileName, key, item, errors);
                        }
                    } else {
                        validateEntrypointItem(fileName, key, val, errors);
                    }
                }
            }
        }

        if (meta.has("extensions")) {
            JsonElement extEl = meta.get("extensions");
            if (!extEl.isJsonArray()) {
                errors.add(fileName + ": 'meta.extensions' must be a JSON array");
            } else {
                for (JsonElement item : extEl.getAsJsonArray()) {
                    if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                        errors.add(fileName + ": invalid entry in 'meta.extensions' (expected package string)");
                        continue;
                    }
                    String pkg = item.getAsString().trim();
                    if (pkg.isEmpty() || containsWhitespace(pkg) || pkg.contains("/") || pkg.contains("*")) {
                        errors.add(fileName + ": invalid extension package in 'meta.extensions': '" + pkg + "'");
                    }
                }
            }
        }

        if (meta.has("exports")) {
            JsonElement exportsEl = meta.get("exports");
            if (!exportsEl.isJsonArray()) {
                errors.add(fileName + ": 'meta.exports' must be a JSON array");
            } else {
                ContainerVisibilityFilter validator = new ContainerVisibilityFilter();
                for (JsonElement item : exportsEl.getAsJsonArray()) {
                    if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                        errors.add(fileName + ": invalid entry in 'meta.exports' (expected rule string)");
                        continue;
                    }
                    validateFilterRule(validator, fileName, "meta.exports", item.getAsString(), errors);
                }
            }
        }

        if (meta.has("imports")) {
            JsonElement importsEl = meta.get("imports");
            if (!importsEl.isJsonObject()) {
                errors.add(fileName + ": 'meta.imports' must be a JSON object");
            } else {
                ContainerVisibilityFilter validator = new ContainerVisibilityFilter();
                for (Map.Entry<String, JsonElement> entry : importsEl.getAsJsonObject().entrySet()) {
                    String fieldPath = "meta.imports." + entry.getKey();
                    JsonElement val = entry.getValue();
                    if (val == null || val.isJsonNull()) {
                        continue;
                    }
                    if (val.isJsonPrimitive() && val.getAsJsonPrimitive().isString()) {
                        validateFilterRule(validator, fileName, fieldPath, val.getAsString(), errors);
                    } else if (val.isJsonArray()) {
                        for (JsonElement item : val.getAsJsonArray()) {
                            if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                                errors.add(fileName + ": invalid rule in '" + fieldPath + "'");
                                continue;
                            }
                            validateFilterRule(validator, fileName, fieldPath, item.getAsString(), errors);
                        }
                    } else {
                        errors.add(fileName + ": '" + fieldPath + "' must be a rule string or array");
                    }
                }
            }
        }
    }

    private static void validateFilterRule(ContainerVisibilityFilter validator,
                                           String fileName,
                                           String fieldPath,
                                           String rule,
                                           List<String> errors) {
        try {
            validator.addRule(rule);
        } catch (RuntimeException e) {
            errors.add(fileName + ": invalid class filter rule in '" + fieldPath + "': '" + rule + "'");
        }
    }

    private static void validateMainField(JsonObject meta, String modId, String fileName, List<String> errors) {
        JsonElement el = meta.get("main");
        if (el == null) {
            errors.add(fileName + ": missing or blank 'meta.main'");
            return;
        }
        String defaultMainDef = null;
        String fieldPath = "meta.main";
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            String main = el.getAsString().trim();
            if (main.isEmpty()) {
                errors.add(fileName + ": missing or blank 'meta.main'");
            } else {
                defaultMainDef = main;
            }
        } else if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            String adapter = "default";
            if (obj.has("adapter")) {
                JsonElement a = obj.get("adapter");
                if (!a.isJsonPrimitive() || !a.getAsJsonPrimitive().isString() || a.getAsString().isBlank()) {
                    errors.add(fileName + ": 'meta.main.adapter' must be a non-blank string");
                    return;
                }
                adapter = a.getAsString().trim();
            }
            JsonElement v = obj.get("value");
            if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString() || v.getAsString().isBlank()) {
                errors.add(fileName + ": missing or blank 'meta.main.value'");
                return;
            }
            if ("default".equals(adapter)) {
                defaultMainDef = v.getAsString().trim();
                fieldPath = "meta.main.value";
            }
        } else {
            errors.add(fileName + ": 'meta.main' must be a string or an object with 'value'");
            return;
        }

        if (defaultMainDef != null) {
            int before = errors.size();
            validateDefaultDefinition(fileName, fieldPath, defaultMainDef, errors);
            if (errors.size() == before && modId != null) {
                int sep = defaultMainDef.indexOf("::");
                String className = sep < 0 ? defaultMainDef : defaultMainDef.substring(0, sep);
                String expectedPrefix = modId.replace(':', '.') + ".";
                if (!className.startsWith(expectedPrefix)) {
                    errors.add(fileName + ": '" + fieldPath + "' class '" + className
                            + "' must start with '" + expectedPrefix + "'");
                }
            }
        }
    }

    private static void validateEntrypointItem(String fileName, String key, JsonElement item, List<String> errors) {
        String fieldPath = "meta.entrypoints." + key;
        if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
            validateDefaultDefinition(fileName, fieldPath, item.getAsString().trim(), errors);
        } else if (item.isJsonObject()) {
            JsonObject obj = item.getAsJsonObject();
            String adapter = "default";
            if (obj.has("adapter")) {
                JsonElement a = obj.get("adapter");
                if (!a.isJsonPrimitive() || !a.getAsJsonPrimitive().isString() || a.getAsString().isBlank()) {
                    errors.add(fileName + ": '" + fieldPath + "' adapter must be a non-blank string");
                    return;
                }
                adapter = a.getAsString().trim();
            }
            JsonElement v = obj.get("value");
            if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString() || v.getAsString().isBlank()) {
                errors.add(fileName + ": '" + fieldPath + "' object entry missing non-blank 'value'");
                return;
            }
            if ("default".equals(adapter)) {
                validateDefaultDefinition(fileName, fieldPath, v.getAsString().trim(), errors);
            }
        } else {
            errors.add(fileName + ": '" + fieldPath + "' must be a string, object, or array");
        }
    }

    static boolean isValidCopperModId(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        String[] parts = id.split(":", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return false;
        }
        if (id.contains(" ") || id.contains(".") || id.contains("-") || id.contains(",")) {
            return false;
        }
        return !id.startsWith("mindustry:") && !id.equals("mindustry")
                && !id.startsWith("loader:") && !id.equals("loader");
    }

    private static void validateDefaultDefinition(String fileName, String fieldPath, String def, List<String> errors) {
        if (def.isEmpty()) {
            errors.add(fileName + ": empty definition in '" + fieldPath + "'");
            return;
        }
        if (containsWhitespace(def)) {
            errors.add(fileName + ": invalid definition in '" + fieldPath + "': " + def);
            return;
        }
        int sep = def.indexOf("::");
        if (sep >= 0 && (sep == 0 || sep + 2 >= def.length() || def.indexOf("::", sep + 2) >= 0)) {
            errors.add(fileName + ": invalid member reference in '" + fieldPath + "': " + def);
        }
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static void validateMixinConfig(File configFile, String refPath, List<String> errors) {
        JsonObject json;
        try {
            json = JsonSupport.parseFile(configFile);
        } catch (Exception e) {
            errors.add(refPath + ": invalid JSON (" + e.getMessage() + ")");
            return;
        }
        if (!json.has("version") || !json.get("version").isJsonPrimitive()
                || !json.get("version").getAsJsonPrimitive().isNumber()
                || json.get("version").getAsInt() != 1) {
            errors.add(refPath + ": missing or invalid 'version' (expected integer 1)");
        }
        if (!json.has("config") || !json.get("config").isJsonObject()) {
            errors.add(refPath + ": missing 'config' object");
        }
    }
}
