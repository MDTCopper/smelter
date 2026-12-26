package copper.smelter;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SmelterPluginFunctionalTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void pluginRegistersTasksAndConfiguresDependencies() throws IOException {
        File projectDir = temp.newFolder("sample-mod");
        Files.writeString(new File(projectDir, "settings.gradle").toPath(),
                "rootProject.name = 'sample-mod'\n", StandardCharsets.UTF_8);

        Files.writeString(new File(projectDir, "build.gradle").toPath(), """
                plugins {
                    id 'com.github.MDTCopper.smelter'
                }

                smelter {
                    gameVersion = 'v160.8'
                    loaderVersion = '7a6a312'
                }

                tasks.register('verifySmelterSetup') {
                    doLast {
                        ['transformTweakedClasspath', 'validateCopperMod', 'prepareSmelterRun', 'runClient', 'runServer', 'auditMixins'].each { name ->
                            if (tasks.findByName(name) == null) {
                                throw new GradleException("Missing task: $name")
                            }
                        }
                        def auditTask = tasks.named('auditMixins').get()
                        assert auditTask.audit.get() == true
                        assert auditTask.serverMode.get() == false
                        def compileDeps = configurations.compileOnly.allDependencies.collect { "${it.group}:${it.name}:${it.version}".toString() }
                        assert compileDeps.contains('com.github.MDTCopper.loader:core:7a6a312')
                        assert compileDeps.contains('com.github.MDTCopper.loader:mod:7a6a312')
                        assert compileDeps.contains('com.github.Anuken.Mindustry:core:v160.8')
                        assert compileDeps.contains('com.github.Anuken.Arc:arc-core:v160.8')
                        assert !configurations.compileOnly.extendsFrom.contains(configurations.modCompileOnly)
                        def apDeps = configurations.annotationProcessor.allDependencies.collect { "${it.group}:${it.name}:${it.version}".toString() }
                        assert apDeps.contains('com.github.MDTCopper:Mixin:0.2.5:processor') || apDeps.any { it.startsWith('com.github.MDTCopper:Mixin:0.2.5') }
                        assert smelter.autoHotSwap.get() == true
                        assert smelter.enforceVisibility.get() == true
                        assert !smelter.mixinVersion.present
                        println 'SMELTER_SETUP_OK'
                    }
                }
                """, StandardCharsets.UTF_8);

        BuildResult result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("verifySmelterSetup", "--stacktrace")
                .build();

        assertEquals(TaskOutcome.SUCCESS, result.task(":verifySmelterSetup").getOutcome());
        assertTrue(result.getOutput().contains("SMELTER_SETUP_OK"));
    }

    @Test
    public void validateCopperModSucceedsAndFailsProperly() throws IOException {
        File projectDir = temp.newFolder("validate-mod");
        File mixinDir = new File(projectDir, "src/main/resources/assets/copper/mixins");
        mixinDir.mkdirs();

        Files.writeString(new File(projectDir, "settings.gradle").toPath(),
                "rootProject.name = 'validate-mod'\n", StandardCharsets.UTF_8);
        Files.writeString(new File(projectDir, "build.gradle").toPath(), """
                plugins {
                    id 'com.github.MDTCopper.smelter'
                }

                smelter {
                    gameVersion = 'v160.8'
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(new File(projectDir, "copper.mod.json").toPath(), """
                {
                  "version": 1,
                  "meta": {
                    "id": "example:val",
                    "name": "Val Mod",
                    "author": "Dev",
                    "version": "1.0.0",
                    "main": "example.val.ValMod",
                    "mixins": {
                      "mindustry": "mixins/mindustry.json"
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(new File(mixinDir, "mindustry.json").toPath(), """
                {
                  "version": 1,
                  "config": {
                    "package": "example.mixin",
                    "mixins": []
                  }
                }
                """, StandardCharsets.UTF_8);

        BuildResult ok = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("validateCopperMod")
                .build();
        assertEquals(TaskOutcome.SUCCESS, ok.task(":validateCopperMod").getOutcome());

        // Break the referenced mixin config and expect failure
        Files.delete(new File(mixinDir, "mindustry.json").toPath());
        BuildResult fail = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("validateCopperMod")
                .buildAndFail();
        assertTrue(fail.getOutput().contains("referenced file not found: mixins/mindustry.json"));
    }

    @Test
    public void containerVisibilityFiltersCopperDepJarAndAllowsVanilla() throws IOException {
        File projectDir = temp.newFolder("visibility-mod");
        File libsDir = new File(projectDir, "libs");
        File srcDir = new File(projectDir, "src/main/java/app/consumer");
        libsDir.mkdirs();
        srcDir.mkdirs();

        // Build Copper dependency mod JAR with exports excluding dep.lib.internal.*
        File copperDepJar = new File(libsDir, "dep-lib.jar");
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(copperDepJar))) {
            jos.putNextEntry(new JarEntry("copper.mod.json"));
            jos.write("""
                    {
                      "version": 1,
                      "meta": {
                        "id": "dep:lib",
                        "name": "Dep Lib",
                        "author": "Dep",
                        "version": "1.0.0",
                        "main": "dep.lib.PublicApi",
                        "exports": [
                          "exclude dep.lib.internal.*",
                          "include dep.lib.*"
                        ]
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();

            addEmptyClass(jos, "dep/lib/PublicApi");
            addEmptyClass(jos, "dep/lib/internal/HiddenSecret");
            addEmptyClass(jos, "dep/lib/internal/ExtraImported");
        }

        // Build vanilla Mindustry mod JAR (no copper.mod.json/hjson)
        File vanillaDepJar = new File(libsDir, "vanilla-lib.jar");
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(vanillaDepJar))) {
            jos.putNextEntry(new JarEntry("mod.json"));
            jos.write("{\"name\": \"vanilla\"}".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            addEmptyClass(jos, "vanilla/mod/VanillaHelper");
        }

        Files.writeString(new File(projectDir, "settings.gradle").toPath(),
                "rootProject.name = 'visibility-mod'\n", StandardCharsets.UTF_8);

        Files.writeString(new File(projectDir, "copper.mod.json").toPath(), """
                {
                  "version": 1,
                  "meta": {
                    "id": "app:consumer",
                    "name": "Consumer",
                    "author": "App",
                    "version": "1.0.0",
                    "main": "app.consumer.Consumer",
                    "imports": {
                      "dep:lib": ["include dep.lib.internal.ExtraImported"]
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        String buildGradleTemplate = """
                plugins {
                    id 'com.github.MDTCopper.smelter'
                }

                smelter {
                    enforceVisibility = %s
                }

                configurations.compileOnly.exclude group: 'com.github.MDTCopper.loader'
                configurations.annotationProcessor.exclude group: 'com.github.MDTCopper'

                dependencies {
                    modCompileOnly files('libs/dep-lib.jar', 'libs/vanilla-lib.jar')
                }
                """;
        Files.writeString(new File(projectDir, "build.gradle").toPath(),
                buildGradleTemplate.formatted("true"), StandardCharsets.UTF_8);

        // Case 1: PublicApi + ExtraImported + VanillaHelper -> BUILD SUCCESSFUL
        Files.writeString(new File(srcDir, "Consumer.java").toPath(), """
                package app.consumer;

                import dep.lib.PublicApi;
                import dep.lib.internal.ExtraImported;
                import vanilla.mod.VanillaHelper;

                public class Consumer {
                    public Object useAllowed() {
                        return new Object[]{new PublicApi(), new ExtraImported(), new VanillaHelper()};
                    }
                }
                """, StandardCharsets.UTF_8);

        BuildResult allowed = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("compileJava", "--offline", "--stacktrace")
                .build();
        assertEquals(TaskOutcome.SUCCESS, allowed.task(":compileJava").getOutcome());

        // Case 2: Referencing HiddenSecret with enforceVisibility = true -> fails compileJava
        Files.writeString(new File(srcDir, "Consumer.java").toPath(), """
                package app.consumer;

                import dep.lib.internal.HiddenSecret;

                public class Consumer {
                    public Object useHidden() {
                        return new HiddenSecret();
                    }
                }
                """, StandardCharsets.UTF_8);

        BuildResult blocked = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("compileJava", "--offline")
                .buildAndFail();
        assertTrue(blocked.getOutput().contains("HiddenSecret"));

        // Case 3: Referencing HiddenSecret with enforceVisibility = false -> BUILD SUCCESSFUL
        Files.writeString(new File(projectDir, "build.gradle").toPath(),
                buildGradleTemplate.formatted("false"), StandardCharsets.UTF_8);

        BuildResult disabled = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("compileJava", "--offline", "--stacktrace")
                .build();
        assertEquals(TaskOutcome.SUCCESS, disabled.task(":compileJava").getOutcome());
    }

    private static void addEmptyClass(JarOutputStream jos, String internalName) throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        var mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();

        jos.putNextEntry(new JarEntry(internalName + ".class"));
        jos.write(cw.toByteArray());
        jos.closeEntry();
    }
}
