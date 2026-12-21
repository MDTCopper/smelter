package copper.smelter.task;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Copies the built mod JAR into {@code <runDir>/copper/mods/mod-to-debug.jar}.
 */
@DisableCachingByDefault(because = "Copies built mod JAR into local runtime debug directory")
public abstract class PrepareSmelterRunTask extends DefaultTask {

    @InputFile
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract RegularFileProperty getModJar();

    @OutputFile
    public abstract RegularFileProperty getTargetModJar();

    public static File debugModJarPath(File runDir) {
        return new File(runDir, "copper/mods/mod-to-debug.jar");
    }

    @TaskAction
    public void copyModJar() throws IOException {
        File source = getModJar().get().getAsFile();
        File target = getTargetModJar().get().getAsFile();
        Files.createDirectories(target.toPath().getParent());
        Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        getLogger().lifecycle("Prepared debug mod JAR -> {}", target.getAbsolutePath());
    }
}
