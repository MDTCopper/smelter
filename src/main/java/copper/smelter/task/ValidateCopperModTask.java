package copper.smelter.task;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import copper.smelter.TweakerConfigCollector;
import copper.smelter.util.JsonSupport;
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

    private static final String[] REQUIRED_META_FIELDS = {"id", "name", "author", "main", "version"};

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
        File projectDir = getProjectDirectory().isPresent()
                ? getProjectDirectory().get().getAsFile()
                : getProject().getProjectDir();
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
            for (String field : REQUIRED_META_FIELDS) {
                JsonElement el = meta.get(field);
                if (el == null || !el.isJsonPrimitive() || el.getAsString().isBlank()) {
                    errors.add(metaFile.getName() + ": missing or blank 'meta." + field + "'");
                }
            }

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
