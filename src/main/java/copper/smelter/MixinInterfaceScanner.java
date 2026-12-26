package copper.smelter;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Discovers Mixin-injected interfaces from both Java/JVM source files and dependency mod JARs
 * so mod authors do not have to duplicate {@code interfaces} lists in JSON.
 */
public final class MixinInterfaceScanner {

    private static final String MIXIN_DESCRIPTOR = "Lorg/spongepowered/asm/mixin/Mixin;";

    private static final Pattern PACKAGE_PATTERN = Pattern.compile("\\bpackage\\s+([A-Za-z_][A-Za-z0-9_.]*)\\s*;");
    private static final Pattern IMPORT_PATTERN = Pattern.compile("\\bimport\\s+(static\\s+)?([A-Za-z_][A-Za-z0-9_.*]*)\\s*;");
    private static final Pattern MIXIN_ANNOTATION_START = Pattern.compile("@(?:org\\.spongepowered\\.asm\\.mixin\\.)?Mixin\\s*\\(");
    private static final Pattern TYPE_DECL_PATTERN = Pattern.compile(
            "\\b(class|enum|interface)\\s+[A-Za-z_][A-Za-z0-9_]*(?:\\s*<[^{]*?>)?(?:\\s+extends\\s+([^{]+?))?(?:\\s+implements\\s+([^{]+?))?\\s*\\{",
            Pattern.DOTALL);
    private static final Pattern CLASS_LITERAL_PATTERN = Pattern.compile("([A-Za-z_][A-Za-z0-9_.$]*)\\s*\\.\\s*class\\b");
    private static final Pattern TARGETS_ARRAY_PATTERN = Pattern.compile("\\btargets\\s*=\\s*\\{([^}]*)}");
    private static final Pattern TARGETS_SINGLE_PATTERN = Pattern.compile("\\btargets\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern STRING_LITERAL_PATTERN = Pattern.compile("\"([^\"]+)\"");

    private MixinInterfaceScanner() {
    }

    /**
     * Scans Mixin Java source files without extra source roots for same-package resolution.
     */
    public static Map<String, List<String>> scanSourceFiles(Collection<File> sourceFiles) throws IOException {
        return scanSourceFiles(sourceFiles, Collections.emptyList(), Collections.emptyList());
    }

    /**
     * Scans Mixin Java source files and resolves simple type names using imports, package,
     * and optional {@code sourceRoots}.
     */
    public static Map<String, List<String>> scanSourceFiles(Collection<File> sourceFiles,
                                                            Collection<File> sourceRoots) throws IOException {
        return scanSourceFiles(sourceFiles, sourceRoots, Collections.emptyList());
    }

    /**
     * Scans Mixin Java source files and resolves simple type names using imports, package,
     * {@code sourceRoots}, and {@code classpathJars} (for wildcard imports into game/dependency JARs).
     */
    public static Map<String, List<String>> scanSourceFiles(Collection<File> sourceFiles,
                                                            Collection<File> sourceRoots,
                                                            Collection<File> classpathJars) throws IOException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (sourceFiles == null || sourceFiles.isEmpty()) {
            return result;
        }
        Set<String> classpathClasses = indexJarClassNames(classpathJars);
        for (File file : sourceFiles) {
            if (file == null || !file.isFile()) {
                continue;
            }
            String raw = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            Map<String, List<String>> fileMap = scanSourceText(raw, sourceRoots, classpathClasses);
            mergeInto(result, fileMap);
        }
        return result;
    }

    /**
     * Scans a single Java source file's content.
     */
    public static Map<String, List<String>> scanSourceText(String rawSource, Collection<File> sourceRoots) {
        return scanSourceText(rawSource, sourceRoots, Collections.emptySet());
    }

    /**
     * Scans a single Java source file's content with optional indexed classpath class names
     * (dot-separated, e.g. {@code "mindustry.world.Block"}) for wildcard import resolution.
     */
    public static Map<String, List<String>> scanSourceText(String rawSource,
                                                           Collection<File> sourceRoots,
                                                           Set<String> classpathClasses) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (rawSource == null || rawSource.isEmpty()) {
            return result;
        }

        String cleanWithStrings = stripCommentsOnly(rawSource);

        String pkg = "";
        Matcher pkgMatcher = PACKAGE_PATTERN.matcher(cleanWithStrings);
        if (pkgMatcher.find()) {
            pkg = pkgMatcher.group(1);
        }

        Map<String, String> explicitImports = new LinkedHashMap<>();
        List<String> wildcardImports = new ArrayList<>();
        Matcher importMatcher = IMPORT_PATTERN.matcher(cleanWithStrings);
        while (importMatcher.find()) {
            if (importMatcher.group(1) != null) {
                continue; // skip static imports
            }
            String imported = importMatcher.group(2);
            if (imported.endsWith(".*")) {
                wildcardImports.add(imported.substring(0, imported.length() - 2));
            } else {
                int lastDot = imported.lastIndexOf('.');
                if (lastDot >= 0) {
                    explicitImports.put(imported.substring(lastDot + 1), imported);
                }
            }
        }

        // Scan every @Mixin(...) declaration in the file (supports top-level, inner, enum, and interface mixins)
        Matcher startMatcher = MIXIN_ANNOTATION_START.matcher(cleanWithStrings);
        while (startMatcher.find()) {
            int openParen = startMatcher.end() - 1;
            int closeParen = findMatchingParen(cleanWithStrings, openParen);
            if (closeParen < 0) {
                continue;
            }
            String args = cleanWithStrings.substring(openParen + 1, closeParen);
            List<String> targets = extractTargetsFromArgs(args, pkg, explicitImports, wildcardImports, sourceRoots, classpathClasses);
            if (targets.isEmpty()) {
                continue;
            }

            String tailNoStrings = stripStringLiterals(cleanWithStrings.substring(closeParen + 1));
            List<String> interfaces = extractImplementedInterfaces(
                    tailNoStrings, pkg, explicitImports, wildcardImports, sourceRoots, classpathClasses);
            if (interfaces.isEmpty()) {
                continue;
            }

            for (String target : targets) {
                List<String> list = result.computeIfAbsent(target, k -> new ArrayList<>());
                for (String iface : interfaces) {
                    if (!list.contains(iface)) {
                        list.add(iface);
                    }
                }
            }
        }
        return result;
    }

    /**
     * Scans a compiled mod JAR using ASM to find {@code @Mixin}-annotated classes and their
     * implemented interfaces.
     */
    public static Map<String, List<String>> scanModJar(File jarFile) throws IOException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (jarFile == null || !jarFile.isFile()) {
            return result;
        }
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode node = new ClassNode();
                try (InputStream in = jar.getInputStream(entry)) {
                    ClassReader reader = new ClassReader(in);
                    reader.accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                }
                if (node.interfaces == null || node.interfaces.isEmpty()) {
                    continue;
                }
                List<String> targets = extractAsmMixinTargets(node);
                if (targets.isEmpty()) {
                    continue;
                }
                List<String> ifaces = new ArrayList<>(node.interfaces.size());
                for (String iface : node.interfaces) {
                    ifaces.add(iface.replace('/', '.'));
                }
                for (String target : targets) {
                    List<String> list = result.computeIfAbsent(target, k -> new ArrayList<>());
                    for (String iface : ifaces) {
                        if (!list.contains(iface)) {
                            list.add(iface);
                        }
                    }
                }
            }
        }
        return result;
    }

    public static Map<String, List<String>> mergeInterfaces(Map<String, List<String>> first,
                                                            Map<String, List<String>> second) {
        Map<String, List<String>> merged = new LinkedHashMap<>();
        mergeInto(merged, first);
        mergeInto(merged, second);
        return merged;
    }

    private static Set<String> indexJarClassNames(Collection<File> classpathJars) throws IOException {
        if (classpathJars == null || classpathJars.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> classes = new HashSet<>();
        for (File jarFile : classpathJars) {
            if (jarFile == null || !jarFile.isFile() || !jarFile.getName().endsWith(".jar")) {
                continue;
            }
            try (JarFile jar = new JarFile(jarFile)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!entry.isDirectory() && name.endsWith(".class")) {
                        classes.add(name.substring(0, name.length() - 6).replace('/', '.'));
                    }
                }
            }
        }
        return classes;
    }

    private static void mergeInto(Map<String, List<String>> dest, Map<String, List<String>> src) {
        if (src == null || src.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : src.entrySet()) {
            String key = entry.getKey();
            List<String> targetList = dest.computeIfAbsent(key, k -> new ArrayList<>());
            for (String iface : entry.getValue()) {
                if (!targetList.contains(iface)) {
                    targetList.add(iface);
                }
            }
        }
    }

    private static List<String> extractAsmMixinTargets(ClassNode node) {
        List<AnnotationNode> all = new ArrayList<>();
        if (node.visibleAnnotations != null) {
            all.addAll(node.visibleAnnotations);
        }
        if (node.invisibleAnnotations != null) {
            all.addAll(node.invisibleAnnotations);
        }
        Set<String> targets = new LinkedHashSet<>();
        for (AnnotationNode ann : all) {
            if (!MIXIN_DESCRIPTOR.equals(ann.desc) || ann.values == null) {
                continue;
            }
            for (int i = 0; i + 1 < ann.values.size(); i += 2) {
                String name = (String) ann.values.get(i);
                Object value = ann.values.get(i + 1);
                if ("value".equals(name) && value instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Type type) {
                            targets.add(type.getClassName());
                        }
                    }
                } else if ("targets".equals(name) && value instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof String s && !s.isBlank()) {
                            targets.add(s.trim().replace('/', '.'));
                        }
                    }
                }
            }
        }
        return new ArrayList<>(targets);
    }

    private static List<String> extractTargetsFromArgs(String args,
                                                       String pkg,
                                                       Map<String, String> explicitImports,
                                                       List<String> wildcardImports,
                                                       Collection<File> sourceRoots,
                                                       Set<String> classpathClasses) {
        Set<String> targets = new LinkedHashSet<>();
        Matcher classLit = CLASS_LITERAL_PATTERN.matcher(args);
        while (classLit.find()) {
            String rawType = classLit.group(1).trim();
            targets.add(resolveTypeName(rawType, pkg, explicitImports, wildcardImports, sourceRoots, classpathClasses));
        }

        Matcher arrTargets = TARGETS_ARRAY_PATTERN.matcher(args);
        while (arrTargets.find()) {
            Matcher str = STRING_LITERAL_PATTERN.matcher(arrTargets.group(1));
            while (str.find()) {
                targets.add(str.group(1).trim().replace('/', '.'));
            }
        }
        Matcher singleTarget = TARGETS_SINGLE_PATTERN.matcher(args);
        while (singleTarget.find()) {
            targets.add(singleTarget.group(1).trim().replace('/', '.'));
        }

        return new ArrayList<>(targets);
    }

    private static List<String> extractImplementedInterfaces(String tailAfterMixin,
                                                             String pkg,
                                                             Map<String, String> explicitImports,
                                                             List<String> wildcardImports,
                                                             Collection<File> sourceRoots,
                                                             Set<String> classpathClasses) {
        Matcher m = TYPE_DECL_PATTERN.matcher(tailAfterMixin);
        if (!m.find()) {
            return Collections.emptyList();
        }
        String kind = m.group(1);
        String clause = "interface".equals(kind) ? m.group(2) : m.group(3);
        if (clause == null || clause.isBlank()) {
            return Collections.emptyList();
        }
        List<String> parts = splitTopLevelCommas(clause);
        Set<String> result = new LinkedHashSet<>();
        for (String part : parts) {
            String stripped = stripGenerics(part).trim();
            if (stripped.isEmpty()) {
                continue;
            }
            stripped = stripped.replaceAll("@[A-Za-z0-9_.$]+(?:\\([^)]*\\))?\\s*", "").trim();
            if (!stripped.isEmpty()) {
                result.add(resolveTypeName(stripped, pkg, explicitImports, wildcardImports, sourceRoots, classpathClasses));
            }
        }
        return new ArrayList<>(result);
    }

    private static String resolveTypeName(String rawType,
                                          String pkg,
                                          Map<String, String> explicitImports,
                                          List<String> wildcardImports,
                                          Collection<File> sourceRoots,
                                          Set<String> classpathClasses) {
        String type = rawType.trim();
        if (type.contains("$")) {
            return type.replace('/', '.');
        }
        if (type.contains(".")) {
            int firstDot = type.indexOf('.');
            String firstSeg = type.substring(0, firstDot);
            if (explicitImports.containsKey(firstSeg)) {
                return explicitImports.get(firstSeg) + "$" + type.substring(firstDot + 1).replace('.', '$');
            }
            return type;
        }
        if (explicitImports.containsKey(type)) {
            return explicitImports.get(type);
        }
        if (sourceRoots != null && !sourceRoots.isEmpty()) {
            if (!pkg.isEmpty() && existsInSourceRoots(pkg, type, sourceRoots)) {
                return pkg + "." + type;
            }
            for (String wildPkg : wildcardImports) {
                if (existsInSourceRoots(wildPkg, type, sourceRoots)) {
                    return wildPkg + "." + type;
                }
            }
        }
        if (classpathClasses != null && !classpathClasses.isEmpty()) {
            if (!pkg.isEmpty() && classpathClasses.contains(pkg + "." + type)) {
                return pkg + "." + type;
            }
            for (String wildPkg : wildcardImports) {
                String candidate = wildPkg + "." + type;
                if (classpathClasses.contains(candidate)) {
                    return candidate;
                }
            }
        }
        if (!pkg.isEmpty()) {
            return pkg + "." + type;
        }
        return type;
    }

    private static boolean existsInSourceRoots(String pkg, String simpleName, Collection<File> sourceRoots) {
        String base = pkg.replace('.', '/') + "/" + simpleName;
        for (File root : sourceRoots) {
            if (root != null && (new File(root, base + ".java").isFile() || new File(root, base + ".kt").isFile())) {
                return true;
            }
        }
        return false;
    }

    private static int findMatchingParen(String s, int openIndex) {
        int depth = 0;
        boolean inString = false;
        for (int i = openIndex; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < s.length()) {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static List<String> splitTopLevelCommas(String text) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '<' || c == '(') {
                depth++;
            } else if (c == '>' || c == ')') {
                depth = Math.max(0, depth - 1);
            } else if (c == ',' && depth == 0) {
                parts.add(text.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(text.substring(start));
        return parts;
    }

    private static String stripGenerics(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth = Math.max(0, depth - 1);
            } else if (depth == 0) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String stripCommentsOnly(String input) {
        StringBuilder out = new StringBuilder(input.length());
        int len = input.length();
        boolean inString = false;
        boolean inChar = false;

        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < len) {
                    out.append(input.charAt(++i));
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                out.append(c);
                if (c == '\\' && i + 1 < len) {
                    out.append(input.charAt(++i));
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
            } else if (c == '\'') {
                inChar = true;
                out.append(c);
            } else if (c == '/' && i + 1 < len && input.charAt(i + 1) == '/') {
                while (i + 1 < len && input.charAt(i + 1) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < len && input.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(input.charAt(i) == '*' && input.charAt(i + 1) == '/')) {
                    if (input.charAt(i) == '\n') {
                        out.append('\n');
                    }
                    i++;
                }
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String stripStringLiterals(String input) {
        StringBuilder out = new StringBuilder(input.length());
        boolean inString = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < input.length()) {
                    i++;
                } else if (c == '"') {
                    inString = false;
                    out.append("\"\"");
                }
            } else if (c == '"') {
                inString = true;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
