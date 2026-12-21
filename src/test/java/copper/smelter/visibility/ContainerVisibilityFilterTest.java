package copper.smelter.visibility;

import com.google.gson.JsonObject;
import copper.smelter.util.JsonSupport;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ContainerVisibilityFilterTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void ruleOrderAndDefaultDeny() {
        ContainerVisibilityFilter filter = new ContainerVisibilityFilter(List.of(
                "exclude dep.lib.internal.*",
                "include dep.lib.*"
        ));
        assertTrue(filter.check("dep.lib.PublicApi"));
        assertTrue(filter.check("dep/lib/PublicApi"));
        assertFalse(filter.check("dep.lib.internal.Secret"));
        assertFalse(filter.check("dep/lib/internal/Secret"));
        assertFalse(filter.check("other.pkg.Foo"));
    }

    @Test
    public void caseInsensitiveKeywordsAndWildcards() {
        ContainerVisibilityFilter filter = new ContainerVisibilityFilter(List.of(
                "INCLUDE com.example.api.?",
                "exclude com.example.api.*",
                "ExClUdE com.example.internal.**",
                "include com.example.*"
        ));
        assertTrue(filter.check("com.example.api.A"));
        assertFalse(filter.check("com.example.api.AB"));
        assertFalse(filter.check("com.example.internal.sub.Hidden"));
        assertTrue(filter.check("com.example.Foo"));
        assertFalse(filter.check("org.other.Bar"));
    }

    @Test(expected = RuntimeException.class)
    public void invalidRuleThrows() {
        ContainerVisibilityFilter filter = new ContainerVisibilityFilter();
        filter.addRule("allow com.example.*");
    }

    @Test(expected = RuntimeException.class)
    public void leadingDotPatternThrows() {
        ContainerVisibilityFilter filter = new ContainerVisibilityFilter();
        filter.addRule("include .com.example.*");
    }

    @Test
    public void defaultExportRuleAppendedAutomatically() {
        ContainerVisibilityFilter filter = ContainerVisibilityFilter.buildExportFilter("dep:lib", List.of(
                "exclude dep.lib.internal.*"
        ));
        assertTrue(filter.check("dep.lib.PublicApi"));
        assertFalse(filter.check("dep.lib.internal.Secret"));
        assertFalse(filter.check("other.lib.Foo"));

        ContainerVisibilityFilter noExports = ContainerVisibilityFilter.buildExportFilter("my:mod", null);
        assertTrue(noExports.check("my.mod.Main"));
        assertTrue(noExports.check("my.mod.sub.Helper"));
        assertFalse(noExports.check("my.other.Main"));
    }

    @Test
    public void importsOverrideExports() {
        JsonObject consumerMeta = JsonSupport.parseString("""
                {
                  "version": 1,
                  "meta": {
                    "id": "app:consumer",
                    "imports": {
                      "dep:lib": [
                        "include dep.lib.internal.ExtraImported"
                      ],
                      "other:mod": "include other.mod.secret.*"
                    }
                  }
                }
                """, false, "copper.mod.json");

        Map<String, ContainerVisibilityFilter> imports = ContainerVisibilityFilter.readProjectImports(consumerMeta);
        assertTrue(imports.containsKey("dep:lib"));
        assertTrue(imports.containsKey("other:mod"));

        ContainerVisibilityFilter exportFilter = ContainerVisibilityFilter.buildExportFilter("dep:lib", List.of(
                "exclude dep.lib.internal.*",
                "include dep.lib.*"
        ));
        ContainerVisibilityFilter depImports = imports.get("dep:lib");

        assertTrue(ContainerVisibilityFilter.isVisible("dep.lib.PublicApi", exportFilter, depImports));
        assertTrue(ContainerVisibilityFilter.isVisible("dep.lib.internal.ExtraImported", exportFilter, depImports));
        assertFalse(ContainerVisibilityFilter.isVisible("dep.lib.internal.HiddenSecret", exportFilter, depImports));

        ContainerVisibilityFilter otherImports = imports.get("other:mod");
        assertTrue(otherImports.check("other.mod.secret.Key"));
        assertFalse(otherImports.check("other.mod.other.Key"));
    }

    @Test
    public void readsCopperModJsonAndHjsonAndReturnsNullForVanilla() throws IOException {
        File copperJsonJar = createJarWithEntry("copper-json.jar", "copper.mod.json", """
                {
                  "version": 1,
                  "meta": {
                    "id": "dep:lib",
                    "exports": ["exclude dep.lib.internal.*"]
                  }
                }
                """);
        ContainerVisibilityFilter.DependencyVisibility jsonVis =
                ContainerVisibilityFilter.readDependencyModMetadata(copperJsonJar);
        assertNotNull(jsonVis);
        assertTrue("dep:lib".equals(jsonVis.getModId()));
        assertTrue(jsonVis.getExportFilter().check("dep.lib.PublicApi"));
        assertFalse(jsonVis.getExportFilter().check("dep.lib.internal.Secret"));

        File copperHjsonJar = createJarWithEntry("copper-hjson.jar", "copper.mod.hjson", """
                {
                  // HJSON comment
                  version: 1,
                  meta: {
                    id: "dep:hjson",
                    exports: [
                      "exclude dep.hjson.priv.*",
                    ]
                  }
                }
                """);
        ContainerVisibilityFilter.DependencyVisibility hjsonVis =
                ContainerVisibilityFilter.readDependencyModMetadata(copperHjsonJar);
        assertNotNull(hjsonVis);
        assertTrue("dep:hjson".equals(hjsonVis.getModId()));
        assertTrue(hjsonVis.getExportFilter().check("dep.hjson.Api"));
        assertFalse(hjsonVis.getExportFilter().check("dep.hjson.priv.Hidden"));

        File vanillaJar = createJarWithEntry("vanilla.jar", "mod.json", "{\"name\": \"vanilla\"}");
        assertNull(ContainerVisibilityFilter.readDependencyModMetadata(vanillaJar));
    }

    private File createJarWithEntry(String jarName, String entryName, String content) throws IOException {
        File jarFile = temp.newFile(jarName);
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jarFile))) {
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(content.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return jarFile;
    }
}
