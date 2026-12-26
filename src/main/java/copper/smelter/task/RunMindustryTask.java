package copper.smelter.task;

import copper.smelter.GameCacheManager;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.Optional;
import org.gradle.work.DisableCachingByDefault;

import javax.inject.Inject;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Launches Copper Loader with cached game/loader JARs and debug mod arguments.
 */
@DisableCachingByDefault(because = "Launches interactive Mindustry client/server process")
public abstract class RunMindustryTask extends JavaExec {

    public RunMindustryTask() {
        getAudit().convention(false);
    }

    @Inject
    protected abstract ObjectFactory getObjects();

    @Input
    public abstract Property<String> getGameVersion();

    @Input
    public abstract Property<String> getLoaderVersion();

    @Input
    public abstract Property<Boolean> getServerMode();

    @Input
    public abstract Property<Boolean> getAudit();

    @Input
    public abstract Property<Boolean> getAutoHotSwap();

    @Input
    @Optional
    public abstract ListProperty<String> getExtraJvmArgs();

    @Input
    @Optional
    public abstract ListProperty<String> getExtraGameArgs();

    @Internal
    public abstract DirectoryProperty getRunDir();

    @Internal
    public abstract DirectoryProperty getMainClassesDir();

    @Internal
    public abstract DirectoryProperty getGradleUserHomeDir();

    @Classpath
    public abstract ConfigurableFileCollection getLoaderClasspath();

    @Override
    public void exec() {
        String gameVersion = getGameVersion().getOrNull();
        if (gameVersion == null || gameVersion.isBlank()) {
            throw new GradleException("smelter.gameVersion must be set (e.g. gameVersion = 'v160.9')");
        }
        String loaderVersion = getLoaderVersion().getOrNull();
        if (loaderVersion == null || loaderVersion.isBlank()) {
            throw new GradleException("smelter.loaderVersion must be set (e.g. loaderVersion = '<commit-hash>')");
        }
        boolean server = Boolean.TRUE.equals(getServerMode().getOrElse(false));
        boolean audit = Boolean.TRUE.equals(getAudit().getOrElse(false));

        GameCacheManager cache = new GameCacheManager(getGradleUserHomeDir().get().getAsFile());
        File standaloneJar = getLoaderClasspath().getFiles().stream()
                .filter(f -> f.isFile() && f.getName().endsWith(".jar"))
                .findFirst()
                .orElse(null);

        File cachedLoader = cache.ensureLoaderCached(standaloneJar, loaderVersion, getLogger());
        File cachedGame = cache.ensureGameJarCached(gameVersion, server, getLogger());
        File runDir = getRunDir().get().getAsFile();
        runDir.mkdirs();

        File debugModJar = PrepareSmelterRunTask.debugModJarPath(runDir);
        File classesDir = getMainClassesDir().get().getAsFile();

        setClasspath(getObjects().fileCollection().from(cachedLoader));
        setWorkingDir(runDir);

        List<String> jvmArgsList = new ArrayList<>();
        jvmArgsList.add("--enable-native-access=ALL-UNNAMED");
        if (!audit && Boolean.TRUE.equals(getAutoHotSwap().getOrElse(true)) && isJetBrainsRuntime()) {
            jvmArgsList.add("-XX:+AllowEnhancedClassRedefinition");
        }
        if (getExtraJvmArgs().isPresent()) {
            jvmArgsList.addAll(getExtraJvmArgs().get());
        }
        jvmArgs(jvmArgsList);

        List<String> appArgs = new ArrayList<>();
        appArgs.add("-G");
        appArgs.add(cachedGame.getAbsolutePath());
        appArgs.add("-D");
        appArgs.add(runDir.getAbsolutePath());
        appArgs.add("--mod-debug-jar");
        appArgs.add(debugModJar.getAbsolutePath());
        appArgs.add("--mod-debug-classpath");
        appArgs.add(classesDir.getAbsolutePath());

        if (audit) {
            appArgs.add("--mixin-audit");
        } else {
            List<String> gameArgs = getExtraGameArgs().isPresent() ? getExtraGameArgs().get() : List.of();
            if (!gameArgs.isEmpty()) {
                appArgs.add("--");
                appArgs.addAll(gameArgs);
            }
        }
        setArgs(appArgs);

        if (server) {
            setStandardInput(System.in);
        }

        super.exec();
    }

    private static boolean isJetBrainsRuntime() {
        String vendor = System.getProperty("java.vendor", "");
        String vmVendor = System.getProperty("java.vm.vendor", "");
        String vmName = System.getProperty("java.vm.name", "");
        String combined = (vendor + " " + vmVendor + " " + vmName).toLowerCase();
        return combined.contains("jetbrains") || combined.contains("jbr") || combined.contains("dcevm");
    }
}
