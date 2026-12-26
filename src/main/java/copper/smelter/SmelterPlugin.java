package copper.smelter;

import copper.smelter.task.PrepareSmelterRunTask;
import copper.smelter.task.RunMindustryTask;
import copper.smelter.task.TransformTweakedClasspathTask;
import copper.smelter.task.ValidateCopperModTask;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.DuplicatesStrategy;
import org.gradle.api.file.FileTree;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.jvm.tasks.Jar;

import javax.inject.Inject;
import java.io.File;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Gradle plugin ({@code com.github.MDTCopper.smelter}) for Copper / Mindustry mods.
 */
public class SmelterPlugin implements Plugin<Project> {

    public static final String EXTENSION_NAME = "smelter";
    public static final String DEFAULT_MIXIN_VERSION = "0.2.5";

    public static final String CONF_LOADER = "smelterLoader";
    public static final String CONF_GAME = "smelterGame";
    public static final String CONF_MOD_COMPILE_ONLY = "modCompileOnly";
    public static final String CONF_MOD_RUNTIME_ONLY = "modRuntimeOnly";
    public static final String CONF_INCLUDE = "smelterInclude";

    private final ArchiveOperations archiveOperations;

    @Inject
    public SmelterPlugin(ArchiveOperations archiveOperations) {
        this.archiveOperations = archiveOperations;
    }

    @Override
    public void apply(Project project) {
        project.getPlugins().apply("java-library");

        SmelterExtension ext = project.getExtensions().create(EXTENSION_NAME, SmelterExtension.class);
        ext.getIncludeArc().convention(true);
        ext.getRunDir().convention(project.getLayout().getProjectDirectory().dir(".mindustry"));
        ext.getAutoHotSwap().convention(true);
        ext.getEnforceVisibility().convention(true);

        configureRepositories(project);

        Configuration smelterLoader = project.getConfigurations().create(CONF_LOADER, cfg -> {
            cfg.setTransitive(false);
            cfg.setCanBeConsumed(false);
            cfg.setCanBeResolved(true);
            cfg.setDescription("Copper Loader standalone runtime JAR used by runClient / runServer / auditMixins.");
        });

        Configuration smelterGame = project.getConfigurations().create(CONF_GAME, cfg -> {
            cfg.setCanBeConsumed(false);
            cfg.setCanBeResolved(true);
            cfg.setDescription("Mindustry/Arc game JARs eligible for compile-time access widening and Mixin interface injection.");
        });

        Configuration modCompileOnly = project.getConfigurations().create(CONF_MOD_COMPILE_ONLY, cfg -> {
            cfg.setCanBeConsumed(false);
            cfg.setCanBeResolved(true);
            cfg.setDescription("Copper mods and vanilla Mindustry mod JARs available at compile time; eligible for visibility filtering, access widening, and Mixin interface injection.");
        });

        Configuration modRuntimeOnly = project.getConfigurations().create(CONF_MOD_RUNTIME_ONLY, cfg -> {
            cfg.setCanBeConsumed(false);
            cfg.setCanBeResolved(true);
            cfg.setDescription("Mod JARs staged into <runDir>/copper/mods/ for runClient / runServer / auditMixins debugging.");
        });

        Configuration smelterInclude = project.getConfigurations().create(CONF_INCLUDE, cfg -> {
            cfg.setCanBeConsumed(false);
            cfg.setCanBeResolved(true);
            cfg.setDescription("Dependencies to shade/merge into the output mod JAR (excluding signatures and module-info).");
        });

        // Raw modCompileOnly JARs are NOT added to compileOnly so unfiltered Copper mod classes never leak
        // onto compileClasspath or IDE indexing. Only transformed/filtered outputs from transformTask are added.
        project.getConfigurations().named("compileOnly").configure(cfg -> cfg.extendsFrom(smelterGame));

        SourceSetContainer sourceSets = project.getExtensions().getByType(JavaPluginExtension.class).getSourceSets();
        SourceSet mainSourceSet = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME);

        configureJarTask(project, smelterInclude);

        TaskProvider<TransformTweakedClasspathTask> transformTask = registerTransformTask(
                project, ext, mainSourceSet, smelterGame, modCompileOnly);
        TaskProvider<ValidateCopperModTask> validateTask = registerValidateTask(project, ext, mainSourceSet);
        TaskProvider<PrepareSmelterRunTask> prepareRunTask = registerPrepareRunTask(project, ext, modRuntimeOnly);

        registerRunTask(project, ext, mainSourceSet, smelterLoader, prepareRunTask, "runClient", false, false);
        registerRunTask(project, ext, mainSourceSet, smelterLoader, prepareRunTask, "runServer", true, false);
        registerRunTask(project, ext, mainSourceSet, smelterLoader, prepareRunTask, "auditMixins", false, true);

        project.getTasks().named("check").configure(t -> t.dependsOn(validateTask));

        FileTree tweakedJars = project.fileTree(
                transformTask.flatMap(TransformTweakedClasspathTask::getOutputDir),
                tree -> tree.include("*.jar"));
        project.getDependencies().add("compileOnly", tweakedJars);

        project.getTasks().named("compileJava", JavaCompile.class).configure(compileJava -> {
            compileJava.dependsOn(transformTask);
            compileJava.setClasspath(tweakedJars.plus(compileJava.getClasspath()));
        });

        // Also wire Kotlin compile task if kotlin-jvm is applied
        project.getTasks().matching(t -> "compileKotlin".equals(t.getName()))
                .configureEach(t -> t.dependsOn(transformTask));

        // Lazily attach Mixin annotationProcessor via Provider (never resolves during afterEvaluate / unrelated tasks)
        project.getDependencies().addProvider("annotationProcessor", project.provider(() -> {
            String explicitMixin = ext.getMixinVersion().getOrNull();
            if (explicitMixin != null && !explicitMixin.isBlank()) {
                return "com.github.MDTCopper:Mixin:" + explicitMixin + ":processor";
            }
            String loaderVersion = ext.getLoaderVersion().getOrNull();
            if (loaderVersion != null && !loaderVersion.isBlank()) {
                String resolvedMixin = resolveMixinVersion(project, loaderVersion);
                return "com.github.MDTCopper:Mixin:" + resolvedMixin + ":processor";
            }
            return null;
        }));

        project.afterEvaluate(p -> configureDependencies(p, ext, smelterLoader, smelterGame));
    }

    private static void configureRepositories(Project project) {
        project.getRepositories().mavenLocal();
        project.getRepositories().mavenCentral();
        project.getRepositories().maven(repo -> repo.setUrl(URI.create("https://www.jitpack.io")));
    }

    private static void configureDependencies(Project project,
                                              SmelterExtension ext,
                                              Configuration smelterLoader,
                                              Configuration smelterGame) {
        String loaderVersion = ext.getLoaderVersion().getOrNull();
        String gameVersion = ext.getGameVersion().getOrNull();

        if (loaderVersion != null && !loaderVersion.isBlank()) {
            project.getDependencies().add("compileOnly", "com.github.MDTCopper.loader:core:" + loaderVersion);
            project.getDependencies().add("compileOnly", "com.github.MDTCopper.loader:mod:" + loaderVersion);
            project.getDependencies().add(smelterLoader.getName(), "com.github.MDTCopper.loader:standalone:" + loaderVersion);
        } else {
            project.getLogger().warn(
                    "smelter.loaderVersion is not set; Copper Loader dependencies were not added.");
        }

        if (gameVersion != null && !gameVersion.isBlank()) {
            project.getDependencies().add(smelterGame.getName(), "com.github.Anuken.Mindustry:core:" + gameVersion);
            if (Boolean.TRUE.equals(ext.getIncludeArc().getOrElse(true))) {
                project.getDependencies().add(smelterGame.getName(), "com.github.Anuken.Arc:arc-core:" + gameVersion);
            }
        } else {
            project.getLogger().warn(
                    "smelter.gameVersion is not set; Mindustry/Arc compileOnly dependencies were not added.");
        }
    }

    private static String resolveMixinVersion(Project project, String loaderVersion) {
        try {
            Dependency coreDep = project.getDependencies()
                    .create("com.github.MDTCopper.loader:core:" + loaderVersion);
            Configuration detached = project.getConfigurations().detachedConfiguration(coreDep);
            detached.setTransitive(true);
            for (ResolvedComponentResult component : detached.getIncoming().getResolutionResult().getAllComponents()) {
                if (component.getId() instanceof ModuleComponentIdentifier mci
                        && "com.github.MDTCopper".equals(mci.getGroup())
                        && "Mixin".equals(mci.getModule())) {
                    String version = mci.getVersion();
                    if (version != null && !version.isBlank()) {
                        project.getLogger().info(
                                "Smelter auto-detected Mixin version {} from com.github.MDTCopper.loader:core:{}",
                                version, loaderVersion);
                        return version;
                    }
                }
            }
            project.getLogger().warn(
                    "Could not find com.github.MDTCopper:Mixin in transitive dependencies of "
                            + "com.github.MDTCopper.loader:core:{}; falling back to default {}.",
                    loaderVersion, DEFAULT_MIXIN_VERSION);
        } catch (Exception e) {
            project.getLogger().warn(
                    "Failed to auto-detect Mixin version from com.github.MDTCopper.loader:core:{} ({}); "
                            + "falling back to default {}.",
                    loaderVersion, e.getMessage(), DEFAULT_MIXIN_VERSION);
        }
        return DEFAULT_MIXIN_VERSION;
    }

    private void configureJarTask(Project project, Configuration smelterInclude) {
        ArchiveOperations archives = this.archiveOperations;
        project.getTasks().named("jar", Jar.class).configure(jar -> {
            jar.dependsOn(smelterInclude);
            jar.from(project.provider(() -> smelterInclude.getFiles().stream()
                    .map(file -> file.isDirectory() ? file : archives.zipTree(file))
                    .toList()), spec -> {
                spec.exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class");
            });
            jar.from(project.getProjectDir(), spec -> {
                spec.include("copper.mod.json", "copper.mod.hjson", "icon.png");
            });
            jar.setDuplicatesStrategy(DuplicatesStrategy.EXCLUDE);
        });
    }

    private static Set<File> collectCodeSourceRoots(SourceSet mainSourceSet) {
        Set<File> roots = new LinkedHashSet<>(mainSourceSet.getJava().getSrcDirs());
        Set<File> resDirs = mainSourceSet.getResources().getSrcDirs();
        for (File dir : mainSourceSet.getAllSource().getSrcDirs()) {
            if (!resDirs.contains(dir)) {
                roots.add(dir);
            }
        }
        return roots;
    }

    private static TaskProvider<TransformTweakedClasspathTask> registerTransformTask(
            Project project,
            SmelterExtension ext,
            SourceSet mainSourceSet,
            Configuration smelterGame,
            Configuration modCompileOnly) {
        return project.getTasks().register("transformTweakedClasspath", TransformTweakedClasspathTask.class, task -> {
            task.setGroup("smelter");
            task.setDescription("Applies compile-time visibility filtering, access widening, and auto-scanned Mixin interfaces to dependency JARs.");
            task.getProjectDirectory().set(project.getLayout().getProjectDirectory());
            task.getOutputDir().set(project.getLayout().getBuildDirectory().dir("smelter/tweaked"));
            task.getModMetaFilePath().set(ext.getModMetaFile());
            task.getEnforceVisibility().set(ext.getEnforceVisibility());

            task.getInputJars().from(smelterGame.filter(file -> file.getName().endsWith(".jar")));
            task.getModCompileOnlyJars().from(modCompileOnly);
            task.getSourceRoots().from(project.provider(() -> collectCodeSourceRoots(mainSourceSet)));
            task.getResourceDirs().from(mainSourceSet.getResources().getSrcDirs());
            // Narrow @InputFiles strictly to configured Mixin source files so edits to unrelated business classes preserve cache hits
            task.getSourceFiles().from(project.provider(() -> TweakerConfigCollector.locateAllMixinSources(
                    project.getProjectDir(),
                    collectCodeSourceRoots(mainSourceSet),
                    mainSourceSet.getResources().getSrcDirs(),
                    ext.getModMetaFile().getOrNull())));
            task.getConfigFiles().from(project.fileTree(project.getProjectDir(), f -> f.include("copper.mod.json", "copper.mod.hjson")));
            task.getConfigFiles().from(mainSourceSet.getResources().getAsFileTree().matching(f -> f.include("**/*.json", "**/*.hjson")));
        });
    }

    private static TaskProvider<ValidateCopperModTask> registerValidateTask(
            Project project,
            SmelterExtension ext,
            SourceSet mainSourceSet) {
        return project.getTasks().register("validateCopperMod", ValidateCopperModTask.class, task -> {
            task.setGroup("verification");
            task.setDescription("Validates copper.mod.json / copper.mod.hjson and referenced mixin configs.");
            task.getProjectDirectory().set(project.getLayout().getProjectDirectory());
            task.getResourceDirs().from(mainSourceSet.getResources().getSrcDirs());
            task.getModMetaFilePath().set(ext.getModMetaFile());
        });
    }

    private static TaskProvider<PrepareSmelterRunTask> registerPrepareRunTask(
            Project project,
            SmelterExtension ext,
            Configuration modRuntimeOnly) {
        TaskProvider<Jar> jarTask = project.getTasks().named("jar", Jar.class);
        return project.getTasks().register("prepareSmelterRun", PrepareSmelterRunTask.class, task -> {
            task.setGroup("smelter");
            task.setDescription("Copies the built mod JAR and modRuntimeOnly dependencies into <runDir>/copper/mods/.");
            task.dependsOn(jarTask);
            task.getModJar().set(jarTask.flatMap(Jar::getArchiveFile));
            task.getRuntimeModJars().from(modRuntimeOnly);
            task.getTargetModJar().set(ext.getRunDir().file("copper/mods/mod-to-debug.jar"));
        });
    }

    private static void registerRunTask(Project project,
                                        SmelterExtension ext,
                                        SourceSet mainSourceSet,
                                        Configuration smelterLoader,
                                        TaskProvider<PrepareSmelterRunTask> prepareRunTask,
                                        String taskName,
                                        boolean serverMode,
                                        boolean auditMode) {
        project.getTasks().register(taskName, RunMindustryTask.class, task -> {
            task.setGroup("smelter");
            if (auditMode) {
                task.setDescription("Audit all registered Mixins via Copper Loader (--mixin-audit) without launching the game GUI.");
            } else {
                task.setDescription(serverMode
                        ? "Runs a dedicated Mindustry server with Copper Loader and the current mod."
                        : "Runs the Mindustry client with Copper Loader and the current mod.");
            }
            task.dependsOn(prepareRunTask, project.getTasks().named("classes"));
            task.getGameVersion().set(ext.getGameVersion());
            task.getLoaderVersion().set(ext.getLoaderVersion());
            task.getServerMode().set(serverMode);
            task.getAudit().set(auditMode);
            task.getAutoHotSwap().set(ext.getAutoHotSwap());
            task.getExtraJvmArgs().set(ext.getJvmArgs());
            task.getExtraGameArgs().set(ext.getGameArgs());
            task.getRunDir().set(ext.getRunDir());
            task.getGradleUserHomeDir().set(project.getGradle().getGradleUserHomeDir());
            task.getMainClassesDir().set(project.provider(() -> {
                File dir = mainSourceSet.getJava().getDestinationDirectory().get().getAsFile();
                return project.getLayout().getProjectDirectory().dir(dir.getAbsolutePath());
            }));
            task.getLoaderClasspath().from(smelterLoader);
        });
    }
}
