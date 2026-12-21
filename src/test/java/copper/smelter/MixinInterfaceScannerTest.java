package copper.smelter;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MixinInterfaceScannerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void scanSourceSingleTargetWithImportsAndGenerics() {
        String source = """
                package com.example.mixin;

                import mindustry.gen.Building;
                import com.example.api.CustomCap;
                import com.example.api.Container;
                import org.spongepowered.asm.mixin.Mixin;

                // comment with implements Fake
                @Mixin(Building.class)
                public abstract class BuildingMixin implements CustomCap, Container<String> {
                    /* implements AnotherFake */
                }
                """;

        Map<String, List<String>> result = MixinInterfaceScanner.scanSourceText(source, List.of());
        assertEquals(List.of("com.example.api.CustomCap", "com.example.api.Container"),
                result.get("mindustry.gen.Building"));
    }

    @Test
    public void scanSourceMultipleTargetsAndInnerClass() {
        String source = """
                package com.example.mixin;

                import com.example.Outer;
                import org.spongepowered.asm.mixin.Mixin;

                @Mixin(value = {Outer.class}, targets = {"pkg.Target$Inner", "other.Second"})
                public class MultiMixin extends Object implements Outer.Marker, SamePkgIface {
                }
                """;

        Map<String, List<String>> result = MixinInterfaceScanner.scanSourceText(source, List.of());
        List<String> expected = List.of("com.example.Outer$Marker", "com.example.mixin.SamePkgIface");
        assertEquals(expected, result.get("com.example.Outer"));
        assertEquals(expected, result.get("pkg.Target$Inner"));
        assertEquals(expected, result.get("other.Second"));
    }

    @Test
    public void scanModJarFindsMixinInterfacesViaAsm() throws IOException {
        File jar = temp.newFile("dep-mod.jar");
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jar))) {
            // Class annotated with @Mixin(value = {mindustry.world.Tile.class}, targets = {"mindustry.gen.Unit"})
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                    "dep/mod/mixin/TileMixin", null, "java/lang/Object",
                    new String[]{"dep/mod/api/TileAccess"});

            AnnotationVisitor av = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
            AnnotationVisitor valueArr = av.visitArray("value");
            valueArr.visit(null, Type.getType("Lmindustry/world/Tile;"));
            valueArr.visitEnd();
            AnnotationVisitor targetsArr = av.visitArray("targets");
            targetsArr.visit(null, "mindustry.gen.Unit");
            targetsArr.visitEnd();
            av.visitEnd();
            cw.visitEnd();

            jos.putNextEntry(new JarEntry("dep/mod/mixin/TileMixin.class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
        }

        Map<String, List<String>> result = MixinInterfaceScanner.scanModJar(jar);
        assertEquals(List.of("dep.mod.api.TileAccess"), result.get("mindustry.world.Tile"));
        assertEquals(List.of("dep.mod.api.TileAccess"), result.get("mindustry.gen.Unit"));
        assertTrue(result.size() == 2);
    }
}
