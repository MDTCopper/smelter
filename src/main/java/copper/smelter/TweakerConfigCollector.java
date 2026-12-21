package copper.smelter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import copper.smelter.util.JsonSupport;
import org.spongepowered.asm.tweaker.AccessConfig;
import org.spongepowered.asm.tweaker.ClassTweaker;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Collects {@code access} rules and auto-scanned {@code interfaces} rules from a mod's
 * {@code copper.mod.json} / {@code copper.mod.hjson}, unified mixin config files, Java sources,
 * and {@code modCompileOnly} dependency JARs (both Copper mods and vanilla Mindustry mods;
 * vanilla mod JARs without {@code @Mixin} classes are safely scanned with 0 errors).
 */
public final class TweakerConfigCollector {

    private TweakerConfigCollector() {
    }

    /**
     * Auto-detects {@code copper.mod.json} or {@code copper.mod.hjson}.
     */
    public static File findModMetaFile(File projectDir, Collection<File> resourceDirs, String explicitPath) {
        if (explicitPath != null && !explicitPath.isBlank()) {
            File f = new File(explicitPath);
            if (!f.isAbsolute()) {
                f = new File(projectDir, explicitPath);
            }
            return f.isFile() ? f : null;
        }
        for (String name : new String[]{"copper.mod.json", "copper.mod.hjson"}) {
            File direct = new File(projectDir, name);
            if (direct.isFile()) {
                return direct;
            }
        }
        if (resourceDirs != null) {
            for (File resDir : resourceDirs) {
                for (String name : new String[]{"copper.mod.json", "copper.mod.hjson"}) {
                    File f = new File(resDir, name);
                    if (f.isFile()) {
                        return f;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Extracts referenced mixin config paths from {@code meta.mixins} in {@code copper.mod.json}.
     */
    public static Map<String, String> extractMixinConfigRefs(JsonObject modMeta) {
        Map<String, String> refs = new LinkedHashMap<>();
        if (modMeta == null || !modMeta.has("meta") || !modMeta.get("meta").isJsonObject()) {
            return refs;
        }
        JsonObject meta = modMeta.getAsJsonObject("meta");
        if (!meta.has("mixins") || meta.get("mixins").isJsonNull()) {
            return refs;
        }
        JsonElement mixinsEl = meta.get("mixins");
        if (mixinsEl.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : mixinsEl.getAsJsonObject().entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                    refs.put(entry.getKey(), entry.getValue().getAsString());
                }
            }
        }
        return refs;
    }

    /**
     * Resolves a mixin config path declared in {@code copper.mod.json} against project and resource dirs.
     */
    public static File resolveMixinConfigFile(File projectDir, Collection<File> resourceDirs, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return null;
        }
        File direct = new File(relativePath);
        if (direct.isAbsolute()) {
            return direct.isFile() ? direct : null;
        }
        if (resourceDirs != null) {
            for (File resDir : resourceDirs) {
                File[] candidates = {
                        new File(resDir, "assets/copper/" + relativePath),
                        new File(resDir, "assets/" + relativePath),
                        new File(resDir, relativePath)
                };
                for (File c : candidates) {
                    if (c.isFile()) {
                        return c;
                    }
                }
            }
        }
        File fromRoot = new File(projectDir, relativePath);
        if (fromRoot.isFile()) {
            return fromRoot;
        }
        File fromRootAssets = new File(projectDir, "assets/copper/" + relativePath);
        return fromRootAssets.isFile() ? fromRootAssets : null;
    }

    /**
     * Collects a merged {@link AccessConfig} from the mod metadata, unified mixin configs,
     * mod Java mixin sources, and dependency mod JARs.
     */
    public static AccessConfig collect(File projectDir,
                                       Collection<File> sourceRoots,
                                       Collection<File> resourceDirs,
                                       String explicitModMetaPath,
                                       Collection<File> modCompileOnlyJars,
                                       Set<String> activeSides) throws IOException {
        AccessConfig combined = AccessConfig.EMPTY;
        Set<File> mixinSourceFiles = new LinkedHashSet<>();

        File metaFile = findModMetaFile(projectDir, resourceDirs, explicitModMetaPath);
        if (metaFile != null) {
            JsonObject metaJson = JsonSupport.parseFile(metaFile);
            Map<String, String> refs = extractMixinConfigRefs(metaJson);
            for (String refPath : refs.values()) {
                File configFile = resolveMixinConfigFile(projectDir, resourceDirs, refPath);
                if (configFile == null || !configFile.isFile()) {
                    continue;
                }
                JsonObject envelope = JsonSupport.parseFile(configFile);
                JsonObject configObj = envelope.has("config") && envelope.get("config").isJsonObject()
                        ? envelope.getAsJsonObject("config")
                        : envelope;

                JsonObject accessObj = configObj.has("access") && configObj.get("access").isJsonObject()
                        ? configObj.getAsJsonObject("access")
                        : null;
                JsonObject interfacesObj = configObj.has("interfaces") && configObj.get("interfaces").isJsonObject()
                        ? configObj.getAsJsonObject("interfaces")
                        : null;

                if (accessObj != null || interfacesObj != null) {
                    AccessConfig parsed = ClassTweaker.parseSections(accessObj, interfacesObj, activeSides);
                    combined = combined.merge(parsed);
                }

                mixinSourceFiles.addAll(locateMixinSources(configObj, sourceRoots));
            }
        }

        if (!mixinSourceFiles.isEmpty()) {
            Map<String, List<String>> scannedFromSources =
                    MixinInterfaceScanner.scanSourceFiles(mixinSourceFiles, sourceRoots);
            if (!scannedFromSources.isEmpty()) {
                combined = combined.withAddedInterfaces(scannedFromSources);
            }
        }

        if (modCompileOnlyJars != null) {
            for (File jar : modCompileOnlyJars) {
                if (jar != null && jar.isFile() && jar.getName().endsWith(".jar")) {
                    Map<String, List<String>> scannedFromJar = MixinInterfaceScanner.scanModJar(jar);
                    if (!scannedFromJar.isEmpty()) {
                        combined = combined.withAddedInterfaces(scannedFromJar);
                    }
                }
            }
        }

        return combined;
    }

    static List<File> locateMixinSources(JsonObject configObj, Collection<File> sourceRoots) {
        List<File> files = new ArrayList<>();
        if (sourceRoots == null || sourceRoots.isEmpty()) {
            return files;
        }
        String pkg = configObj.has("package") && configObj.get("package").isJsonPrimitive()
                ? configObj.get("package").getAsString().trim()
                : "";
        if (!configObj.has("mixins") || configObj.get("mixins").isJsonNull()) {
            return files;
        }

        Set<String> classNames = new LinkedHashSet<>();
        JsonElement mixinsEl = configObj.get("mixins");
        if (mixinsEl.isJsonArray()) {
            addStringArray(mixinsEl.getAsJsonArray(), classNames);
        } else if (mixinsEl.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : mixinsEl.getAsJsonObject().entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonArray()) {
                    addStringArray(entry.getValue().getAsJsonArray(), classNames);
                }
            }
        }

        for (String name : classNames) {
            String fullName = pkg.isEmpty() ? name : (name.startsWith(pkg + ".") ? name : pkg + "." + name);
            String relPath = fullName.replace('.', '/') + ".java";
            for (File root : sourceRoots) {
                File candidate = new File(root, relPath);
                if (candidate.isFile()) {
                    files.add(candidate);
                    break;
                }
            }
        }
        return files;
    }

    private static void addStringArray(JsonArray array, Set<String> out) {
        for (JsonElement el : array) {
            if (el != null && el.isJsonPrimitive()) {
                String val = el.getAsString().trim();
                if (!val.isEmpty()) {
                    out.add(val);
                }
            }
        }
    }
}
