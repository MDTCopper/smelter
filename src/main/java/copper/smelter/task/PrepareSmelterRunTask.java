package copper.smelter.task;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Copies the built mod JAR into {@code <runDir>/copper/mods/mod-to-debug.jar}
 * and stages any {@code modRuntimeOnly} JARs into the same directory.
 */
@DisableCachingByDefault(because = "Copies built mod JAR into local runtime debug directory")
public abstract class PrepareSmelterRunTask extends DefaultTask {

    private static final String RUNTIME_DEP_PREFIX = "smelter-dep-";

    @InputFile
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract RegularFileProperty getModJar();

    @InputFiles
    @Optional
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract ConfigurableFileCollection getRuntimeModJars();

    @OutputFile
    public abstract RegularFileProperty getTargetModJar();

    public static File debugModJarPath(File runDir) {
        return new File(runDir, "copper/mods/mod-to-debug.jar");
    }

    @TaskAction
    public void copyModJar() throws IOException {
        File source = getModJar().get().getAsFile();
        File target = getTargetModJar().get().getAsFile();
        Path modsDir = target.toPath().getParent();
        Files.createDirectories(modsDir);
        Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        getLogger().lifecycle("Prepared debug mod JAR -> {}", target.getAbsolutePath());

        // Sync modRuntimeOnly JARs (remove stale smelter-dep-*.jar entries first)
        try (Stream<Path> entries = Files.list(modsDir)) {
            entries.filter(p -> {
                String name = p.getFileName().toString();
                return name.startsWith(RUNTIME_DEP_PREFIX) && name.endsWith(".jar");
            }).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }

        Set<String> usedNames = new HashSet<>();
        for (File depJar : getRuntimeModJars().getFiles()) {
            if (depJar == null || !depJar.isFile() || !depJar.getName().endsWith(".jar")) {
                continue;
            }
            String fileName = uniqueName(RUNTIME_DEP_PREFIX + depJar.getName(), usedNames);
            Path dest = modsDir.resolve(fileName);
            Files.copy(depJar.toPath(), dest, StandardCopyOption.REPLACE_EXISTING);
            getLogger().lifecycle("Prepared runtime dependency mod JAR -> {}", dest.toAbsolutePath());
        }
    }

    private static String uniqueName(String desired, Set<String> usedNames) {
        if (usedNames.add(desired)) {
            return desired;
        }
        String base = desired.substring(0, desired.length() - 4);
        int i = 2;
        while (true) {
            String candidate = base + "-" + i + ".jar";
            if (usedNames.add(candidate)) {
                return candidate;
            }
            i++;
        }
    }
}
