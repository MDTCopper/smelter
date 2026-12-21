package copper.smelter;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.tweaker.AccessConfig;
import org.spongepowered.asm.tweaker.ClassTweaker;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class TweakerEndToEndTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void collectsAccessAndAutoScannedInterfacesAndTransformsJar() throws IOException {
        File projectDir = temp.newFolder("mod");
        File srcDir = new File(projectDir, "src/main/java");
        File resDir = new File(projectDir, "src/main/resources");
        File mixinDir = new File(srcDir, "com/example/mixin");
        File cfgDir = new File(resDir, "assets/copper/mixins");
        mixinDir.mkdirs();
        cfgDir.mkdirs();

        Files.writeString(new File(projectDir, "copper.mod.json").toPath(), """
                {
                  "version": 1,
                  "meta": {
                    "id": "example:testmod",
                    "name": "Test Mod",
                    "author": "Test",
                    "version": "1.0.0",
                    "main": "com.example.TestMod",
                    "mixins": {
                      "mindustry": "mixins/mindustry.json"
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(new File(cfgDir, "mindustry.json").toPath(), """
                {
                  "version": 1,
                  "config": {
                    "required": true,
                    "minVersion": "0.8",
                    "package": "com.example.mixin",
                    "access": {
                      "accessible": [
                        "com.target.SecretClass",
                        "com.target.SecretClass#secretField",
                        "com.target.SecretClass#secretMethod()V"
                      ],
                      "extendable": [
                        "com.target.SecretClass",
                        "com.target.SecretClass#secretMethod()V"
                      ],
                      "mutable": [
                        "com.target.SecretClass#secretField"
                      ]
                    },
                    "mixins": {
                      "*": [
                        "SecretMixin"
                      ]
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(new File(mixinDir, "SecretMixin.java").toPath(), """
                package com.example.mixin;

                import com.target.SecretClass;
                import com.example.api.AddedInterface;
                import org.spongepowered.asm.mixin.Mixin;

                @Mixin(SecretClass.class)
                public abstract class SecretMixin implements AddedInterface {
                }
                """, StandardCharsets.UTF_8);

        File inputJar = temp.newFile("target.jar");
        File outputJar = new File(temp.getRoot(), "target-tweaked.jar");
        createSecretClassJar(inputJar);

        AccessConfig config = TweakerConfigCollector.collect(
                projectDir,
                List.of(srcDir),
                List.of(resDir),
                null,
                List.of(),
                null);

        assertFalse("Expected non-empty AccessConfig", config.isEmpty());
        assertTrue(config.targetsClass("com/target/SecretClass"));

        ClassTweaker.applyToJar(inputJar.toPath(), outputJar.toPath(), config);
        assertTrue(outputJar.isFile());

        ClassNode transformed = readClassFromJar(outputJar, "com/target/SecretClass.class");
        assertNotNull(transformed);
        assertTrue("Class should be public", (transformed.access & Opcodes.ACC_PUBLIC) != 0);
        assertTrue("Class should not be final", (transformed.access & Opcodes.ACC_FINAL) == 0);
        assertTrue("Interface should be injected", transformed.interfaces.contains("com/example/api/AddedInterface"));

        FieldNode field = transformed.fields.stream()
                .filter(f -> f.name.equals("secretField"))
                .findFirst()
                .orElseThrow();
        assertTrue("Field should be public", (field.access & Opcodes.ACC_PUBLIC) != 0);
        assertTrue("Field should not be final", (field.access & Opcodes.ACC_FINAL) == 0);

        MethodNode method = transformed.methods.stream()
                .filter(m -> m.name.equals("secretMethod"))
                .findFirst()
                .orElseThrow();
        assertTrue("Method should be public", (method.access & Opcodes.ACC_PUBLIC) != 0);
        assertTrue("Method should not be final", (method.access & Opcodes.ACC_FINAL) == 0);
    }

    @Test
    public void vanillaMindustryModJarInModCompileOnlyIsSafelyScannedAndTransformed() throws IOException {
        File projectDir = temp.newFolder("copper-mod");
        File srcDir = new File(projectDir, "src/main/java");
        File resDir = new File(projectDir, "src/main/resources");
        File mixinDir = new File(srcDir, "com/example/mixin");
        File cfgDir = new File(resDir, "assets/copper/mixins");
        mixinDir.mkdirs();
        cfgDir.mkdirs();

        Files.writeString(new File(projectDir, "copper.mod.json").toPath(), """
                {
                  "version": 1,
                  "meta": {
                    "id": "example:coppermod",
                    "name": "Copper Mod",
                    "author": "Test",
                    "version": "1.0.0",
                    "main": "com.example.CopperMod",
                    "mixins": {
                      "mindustry": "mixins/mindustry.json"
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(new File(cfgDir, "mindustry.json").toPath(), """
                {
                  "version": 1,
                  "config": {
                    "required": true,
                    "minVersion": "0.8",
                    "package": "com.example.mixin",
                    "access": {
                      "accessible": [
                        "vanilla.mod.InternalBlock",
                        "vanilla.mod.InternalBlock#hiddenValue"
                      ],
                      "extendable": [
                        "vanilla.mod.InternalBlock"
                      ]
                    },
                    "mixins": {
                      "*": [
                        "VanillaBlockMixin"
                      ]
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(new File(mixinDir, "VanillaBlockMixin.java").toPath(), """
                package com.example.mixin;

                import vanilla.mod.InternalBlock;
                import com.example.api.VanillaBlockExt;
                import org.spongepowered.asm.mixin.Mixin;

                @Mixin(InternalBlock.class)
                public abstract class VanillaBlockMixin implements VanillaBlockExt {
                }
                """, StandardCharsets.UTF_8);

        // Plain vanilla Mindustry mod JAR: NO copper.mod.json, NO @Mixin classes
        File vanillaModJar = temp.newFile("vanilla-mod.jar");
        File outputJar = new File(temp.getRoot(), "vanilla-mod-tweaked.jar");
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_FINAL, "vanilla/mod/InternalBlock", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE, "hiddenValue", "I", null, 7).visitEnd();
        cw.visitEnd();
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(vanillaModJar))) {
            jos.putNextEntry(new JarEntry("mod.hjson"));
            jos.write("name: vanilla-mod\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("vanilla/mod/InternalBlock.class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
        }

        // Safely scan vanilla mod JAR directly (no @Mixin, no copper.mod.json)
        assertTrue("Vanilla mod JAR should yield no Mixin interfaces",
                MixinInterfaceScanner.scanModJar(vanillaModJar).isEmpty());

        AccessConfig config = TweakerConfigCollector.collect(
                projectDir,
                List.of(srcDir),
                List.of(resDir),
                null,
                List.of(vanillaModJar),
                null);

        assertFalse("Expected non-empty AccessConfig", config.isEmpty());
        assertTrue(config.targetsClass("vanilla/mod/InternalBlock"));

        ClassTweaker.applyToJar(vanillaModJar.toPath(), outputJar.toPath(), config);
        assertTrue(outputJar.isFile());

        ClassNode transformed = readClassFromJar(outputJar, "vanilla/mod/InternalBlock.class");
        assertNotNull(transformed);
        assertTrue("Vanilla class should be public", (transformed.access & Opcodes.ACC_PUBLIC) != 0);
        assertTrue("Vanilla class should not be final", (transformed.access & Opcodes.ACC_FINAL) == 0);
        assertTrue("Interface should be injected into vanilla mod class",
                transformed.interfaces.contains("com/example/api/VanillaBlockExt"));

        FieldNode field = transformed.fields.stream()
                .filter(f -> f.name.equals("hiddenValue"))
                .findFirst()
                .orElseThrow();
        assertTrue("Vanilla field should be public", (field.access & Opcodes.ACC_PUBLIC) != 0);
    }

    private static void createSecretClassJar(File jar) throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_FINAL, "com/target/SecretClass", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "secretField", "I", null, 42).visitEnd();
        cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "secretMethod", "()V", null, null).visitEnd();
        cw.visitEnd();

        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jar))) {
            jos.putNextEntry(new JarEntry("com/target/SecretClass.class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
        }
    }

    private static ClassNode readClassFromJar(File jar, String entryName) throws IOException {
        try (JarFile jf = new JarFile(jar)) {
            JarEntry entry = jf.getJarEntry(entryName);
            if (entry == null) {
                return null;
            }
            try (InputStream in = jf.getInputStream(entry)) {
                ClassReader cr = new ClassReader(in);
                ClassNode node = new ClassNode();
                cr.accept(node, 0);
                return node;
            }
        }
    }
}
