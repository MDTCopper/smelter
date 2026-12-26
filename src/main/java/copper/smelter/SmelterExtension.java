package copper.smelter;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

/**
 * Gradle DSL extension configured via {@code smelter { ... }}.
 */
public abstract class SmelterExtension {

    /**
     * Required Mindustry game version tag (e.g. {@code "v160.8"}).
     */
    public abstract Property<String> getGameVersion();

    /**
     * Required Copper Loader version or JitPack commit hash (e.g. {@code "7a6a312"}).
     */
    public abstract Property<String> getLoaderVersion();

    /**
     * Optional explicit Copper Mixin version override.
     * When unset, automatically resolved from {@code com.github.MDTCopper.loader:core:<loaderVersion>}.
     */
    public abstract Property<String> getMixinVersion();

    /**
     * Whether to add {@code com.github.Anuken.Arc:arc-core:<gameVersion>} to {@code compileOnly}.
     * Default {@code true}.
     */
    public abstract Property<Boolean> getIncludeArc();

    /**
     * Runtime directory passed to Mindustry via {@code -D} (default {@code .mindustry}).
     */
    public abstract DirectoryProperty getRunDir();

    /**
     * Additional JVM arguments passed to {@code runClient} and {@code runServer}.
     */
    public abstract ListProperty<String> getJvmArgs();

    /**
     * Additional game arguments passed after {@code --} to {@code runClient} and {@code runServer}.
     */
    public abstract ListProperty<String> getGameArgs();

    /**
     * Automatically pass {@code -XX:+AllowEnhancedClassRedefinition} when running on JetBrains Runtime (JBR).
     * Default {@code true}.
     */
    public abstract Property<Boolean> getAutoHotSwap();

    /**
     * Optional explicit path to {@code copper.mod.json} / {@code copper.mod.hjson}.
     * Auto-detected from project dir and main resource dirs when unset.
     */
    public abstract Property<String> getModMetaFile();

    /**
     * Whether to enforce Copper container visibility ({@code exports} / {@code imports}) on Copper mod JARs
     * in {@code modCompileOnly} at compile time and in IDEs.
     * Default {@code true}.
     */
    public abstract Property<Boolean> getEnforceVisibility();
}
