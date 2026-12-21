package copper.smelter.task;

import com.google.gson.JsonObject;
import copper.smelter.TweakerConfigCollector;
import copper.smelter.util.JsonSupport;
import copper.smelter.visibility.ContainerVisibilityFilter;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.spongepowered.asm.tweaker.AccessConfig;
import org.spongepowered.asm.tweaker.ClassTweaker;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/**
 * Applies compile-time container visibility filtering ({@code exports} / {@code imports}) to
 * Copper mod JARs in {@code modCompileOnly}, as well as {@code access} ({@code accessible},
 * {@code extendable}, {@code mutable}) and auto-scanned Mixin {@code interfaces} rules to
 * {@code Mindustry:core}, {@code Arc:arc-core}, and {@code modCompileOnly} JARs, placing output
 * JARs under {@code build/smelter/tweaked/}.
 */
@CacheableTask
public abstract class TransformTweakedClasspathTask extends DefaultTask {

    @InputFiles
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract ConfigurableFileCollection getInputJars();

    @InputFiles
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract ConfigurableFileCollection getModCompileOnlyJars();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceRoots();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getResourceDirs();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceFiles();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getConfigFiles();

    @Input
    @Optional
    public abstract Property<String> getModMetaFilePath();

    @Input
    public abstract Property<Boolean> getEnforceVisibility();

    @Internal
    public abstract DirectoryProperty getProjectDirectory();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDir();

    @TaskAction
    public void transform() throws IOException {
        File outDir = getOutputDir().get().getAsFile();
        cleanDirectory(outDir.toPath());
        Files.createDirectories(outDir.toPath());

        File projectDir = getProjectDirectory().isPresent()
                ? getProjectDirectory().get().getAsFile()
                : getProject().getProjectDir();

        Set<File> sourceRoots = getSourceRoots().getFiles();
        Set<File> resourceDirs = getResourceDirs().getFiles();
        String explicitModMetaPath = getModMetaFilePath().getOrNull();
        Set<File> modJars = getModCompileOnlyJars().getFiles();
        boolean enforceVisibility = Boolean.TRUE.equals(getEnforceVisibility().getOrElse(true));

        AccessConfig config = TweakerConfigCollector.collect(
                projectDir,
                sourceRoots,
                resourceDirs,
                explicitModMetaPath,
                modJars,
                null);

        Map<String, ContainerVisibilityFilter> importsByMod = Collections.emptyMap();
        if (enforceVisibility) {
            File metaFile = TweakerConfigCollector.findModMetaFile(projectDir, resourceDirs, explicitModMetaPath);
            if (metaFile != null) {
                JsonObject metaJson = JsonSupport.parseFile(metaFile);
                importsByMod = ContainerVisibilityFilter.readProjectImports(metaJson);
            }
        }

        Set<String> targetClasses = config.getTargetClasses();
        Set<String> usedOutputNames = new HashSet<>();
        int transformedGameCount = 0;
        int filteredModCount = 0;

        // 1. Game JARs (Mindustry / Arc): only emit when access/interface tweaks apply.
        if (!config.isEmpty()) {
            for (File jar : getInputJars().getFiles()) {
                if (jar == null || !jar.isFile() || !jar.getName().endsWith(".jar")) {
                    continue;
                }
                if (!jarContainsAnyTarget(jar, targetClasses)) {
                    continue;
                }
                String outName = uniqueOutputName(jar.getName(), usedOutputNames);
                File outputJar = new File(outDir, outName);
                ClassTweaker.applyToJar(jar.toPath(), outputJar.toPath(), config);
                transformedGameCount++;
                getLogger().lifecycle("Smelter tweaked {} -> {}", jar.getName(), outName);
            }
        }

        // 2. modCompileOnly JARs: always emit into outputDir (since compileOnly no longer extends modCompileOnly).
        for (File jar : modJars) {
            if (jar == null || !jar.isFile() || !jar.getName().endsWith(".jar")) {
                continue;
            }
            String outName = uniqueOutputName("mod-" + jar.getName(), usedOutputNames);
            File outputJar = new File(outDir, outName);

            ContainerVisibilityFilter.DependencyVisibility depVisibility =
                    enforceVisibility ? ContainerVisibilityFilter.readDependencyModMetadata(jar) : null;
            boolean needsTweak = !config.isEmpty() && jarContainsAnyTarget(jar, targetClasses);

            if (depVisibility != null) {
                ContainerVisibilityFilter extraImportFilter = importsByMod.get(depVisibility.getModId());
                if (needsTweak) {
                    Path tempFiltered = Files.createTempFile("smelter-filtered-", ".jar");
                    try {
                        filterJar(jar.toPath(), tempFiltered, depVisibility.getExportFilter(), extraImportFilter);
                        ClassTweaker.applyToJar(tempFiltered, outputJar.toPath(), config);
                    } finally {
                        Files.deleteIfExists(tempFiltered);
                    }
                    getLogger().lifecycle("Smelter filtered & tweaked {} ({}) -> {}",
                            jar.getName(), depVisibility.getModId(), outName);
                } else {
                    filterJar(jar.toPath(), outputJar.toPath(), depVisibility.getExportFilter(), extraImportFilter);
                    getLogger().lifecycle("Smelter filtered {} ({}) -> {}",
                            jar.getName(), depVisibility.getModId(), outName);
                }
                filteredModCount++;
            } else {
                if (needsTweak) {
                    ClassTweaker.applyToJar(jar.toPath(), outputJar.toPath(), config);
                    getLogger().lifecycle("Smelter tweaked {} -> {}", jar.getName(), outName);
                } else {
                    Files.copy(jar.toPath(), outputJar.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    getLogger().info("Smelter passed through {} -> {}", jar.getName(), outName);
                }
            }
        }

        if (transformedGameCount == 0 && filteredModCount == 0 && config.isEmpty()) {
            getLogger().info("No Smelter access/interface tweaks or Copper visibility filters applied.");
        }
    }

    private static String uniqueOutputName(String desired, Set<String> usedNames) {
        if (usedNames.add(desired)) {
            return desired;
        }
        String base = desired.endsWith(".jar") ? desired.substring(0, desired.length() - 4) : desired;
        int i = 2;
        while (true) {
            String candidate = base + "-" + i + ".jar";
            if (usedNames.add(candidate)) {
                return candidate;
            }
            i++;
        }
    }

    private static void filterJar(Path sourceJar,
                                  Path destJar,
                                  ContainerVisibilityFilter exportFilter,
                                  ContainerVisibilityFilter extraImportFilter) throws IOException {
        try (JarFile jar = new JarFile(sourceJar.toFile());
             OutputStream outStream = Files.newOutputStream(destJar);
             JarOutputStream jos = new JarOutputStream(outStream)) {
            byte[] buffer = new byte[8192];
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".class")) {
                    String internalName = name.substring(0, name.length() - 6);
                    if (!ContainerVisibilityFilter.isVisible(internalName, exportFilter, extraImportFilter)) {
                        continue;
                    }
                }
                JarEntry outEntry = new JarEntry(name);
                jos.putNextEntry(outEntry);
                if (!entry.isDirectory()) {
                    try (InputStream in = jar.getInputStream(entry)) {
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            jos.write(buffer, 0, read);
                        }
                    }
                }
                jos.closeEntry();
            }
        }
    }

    private static boolean jarContainsAnyTarget(File jarFile, Set<String> targetInternalNames) throws IOException {
        if (targetInternalNames.isEmpty()) {
            return false;
        }
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".class")) {
                    String internalName = name.substring(0, name.length() - 6);
                    if (targetInternalNames.contains(internalName)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void cleanDirectory(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .filter(p -> !p.equals(dir))
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                        }
                    });
        }
    }
}
