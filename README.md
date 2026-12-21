# Smelter

Standalone Gradle plugin (`copper.smelter`) for **Copper / Mindustry** mods.

## Usage

```groovy
plugins {
    id 'copper.smelter' version '0.1.0'
}

smelter {
    gameVersion = 'v160.8'
    loaderVersion = '0.2.0' // default
    // mixinVersion is auto-detected from loaderVersion (override only if needed)
    includeArc = true       // default
    runDir = layout.projectDirectory.dir('.mindustry') // default
    autoHotSwap = true      // default
    jvmArgs = []
    gameArgs = []
}
```

## Configurations

- `modCompileOnly`: Both Copper mods and vanilla Mindustry mod JARs available at compile time; eligible for compile-time `access` widening and Mixin interface injection (Copper mods are also scanned via ASM for `@Mixin` interfaces).
- `smelterInclude`: Dependencies merged into the output mod JAR (excluding `META-INF/*.SF`, `META-INF/*.DSA`, `META-INF/*.RSA`, and `module-info.class`).
- `smelterLoader`: Non-transitive configuration for `com.github.MDTCopper.loader:standalone`.

## Tasks

- `transformTweakedClasspath`: Applies `config.access` (`accessible`, `extendable`, `mutable`) and auto-scanned Mixin `interfaces` rules via `ClassTweaker.applyToJar` into `build/smelter/tweaked/` ahead of `compileJava.classpath`.
- `validateCopperMod`: Validates `copper.mod.json` / `copper.mod.hjson` and every referenced unified mixin config (`version: 1`, `config` object). Wired into `check`.
- `prepareSmelterRun`: Copies the built mod JAR to `<runDir>/copper/mods/mod-to-debug.jar`.
- `runClient` / `runServer`: Launches Copper Loader using version-keyed cached JARs under `$GRADLE_USER_HOME/caches/smelter/`.
