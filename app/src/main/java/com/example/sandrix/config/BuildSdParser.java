package com.example.sandrix.config;

import com.example.sandrix.config.GradleScript.Arg;
import com.example.sandrix.config.GradleScript.Node;
import com.example.sandrix.config.GradleScript.Stmt;
import com.example.sandrix.config.GradleScript.Tok;
import com.example.sandrix.config.GradleScript.TokType;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads Sandrix project configuration into a typed {@link BuildSdConfig}.
 *
 * <p>Two dialects are understood by one engine:</p>
 * <ul>
 *   <li><b>{@code build.sd}</b> - the lightweight Sandrix format ({@code minSdk 24},
 *       {@code implementation "g:a:v"}, ...). Typos are reported as warnings.</li>
 *   <li><b>Gradle</b> - real {@code build.gradle} / {@code build.gradle.kts} files such as the
 *       Sandrix Studio IDE's own {@code app/build.gradle}: {@code plugins {}}, {@code import}s,
 *       {@code def} variables, {@code ext {}}, {@code if/else}, expressions like
 *       {@code Integer.parseInt((project.findProperty('x') ?: '1').toString())}, GStrings,
 *       {@code gradle.properties}, version catalogs, {@code fileTree(...)}, {@code debugImplementation},
 *       custom Maven repositories and {@code settings.gradle}. Constructs that only matter to the
 *       real Gradle (tasks, signing from env vars, AGP transforms, classes) are skipped quietly;
 *       constructs that change the build result but are unsupported (Kotlin, product flavors,
 *       {@code project(':x')}, annotation processors...) produce a warning.</li>
 * </ul>
 *
 * <p>The scripts are never executed; they are evaluated statically, so the parser is safe to run on
 * untrusted projects.</p>
 */
public final class BuildSdParser {

    private BuildSdParser() {}

    // =====================================================================================
    // Public API
    // =====================================================================================

    /** Parses the configuration of a project directory (project root or module directory). */
    public static BuildSdConfig parseProjectConfig(File projectRoot) throws IOException {
        return parseProjectConfig(projectRoot, null);
    }

    /**
     * Same as {@link #parseProjectConfig(File)} with extra Gradle properties, the equivalent of
     * {@code -PappVersionCode=7 -PappVersionName=1.2.0}.
     */
    public static BuildSdConfig parseProjectConfig(File projectRoot, Map<String, String> propertyOverrides)
            throws IOException {
        if (projectRoot == null) {
            return parseString("");
        }
        File buildFile = resolveBuildFile(projectRoot);
        if (buildFile == null) {
            return parseString("");
        }
        return parse(buildFile, propertyOverrides);
    }

    public static BuildSdConfig parse(File buildFile) throws IOException {
        return parse(buildFile, null);
    }

    /** Parses one build file ({@code build.sd}, {@code build.gradle} or {@code build.gradle.kts}). */
    public static BuildSdConfig parse(File buildFile, Map<String, String> propertyOverrides) throws IOException {
        if (buildFile == null || !buildFile.exists()) {
            throw new IOException("build.sd not found: " + (buildFile != null ? buildFile.getAbsolutePath() : "null"));
        }
        String content = readUtf8(buildFile);
        File moduleDir = buildFile.getAbsoluteFile().getParentFile();
        File rootDir = findRootDir(moduleDir);
        boolean sd = buildFile.getName().endsWith(".sd");

        Collector c = new Collector();
        c.env.projectDir = moduleDir;
        c.env.rootDir = rootDir;
        c.env.env.putAll(safeEnv());
        loadProperties(new File(rootDir, "gradle.properties"), c.env.props);
        if (!rootDir.equals(moduleDir)) loadProperties(new File(moduleDir, "gradle.properties"), c.env.props);
        if (propertyOverrides != null) c.env.props.putAll(propertyOverrides);
        c.env.catalog = VersionCatalog.loadFrom(rootDir);
        c.sourceFile = buildFile.getName();

        if (!sd) {
            // Context first: settings.gradle (repositories) and the root build script (ext, allprojects).
            File settings = firstExisting(rootDir, "settings.gradle", "settings.gradle.kts");
            if (settings != null) c.run(readUtf8(settings), settings.getName() + ": ", Role.SETTINGS, true);
            File rootBuild = firstExisting(rootDir, "build.gradle", "build.gradle.kts");
            if (rootBuild != null && !rootBuild.getAbsoluteFile().equals(buildFile.getAbsoluteFile())) {
                c.run(readUtf8(rootBuild), rootBuild.getName() + ": ", Role.ROOT, true);
            }
        }
        if (content.trim().isEmpty()) {
            c.warn(1, buildFile.getName() + " is empty; using Sandrix default SDK configuration.");
            return c.build();
        }
        c.run(content, "", Role.MODULE, !sd || looksLikeGradle(content));
        return c.build();
    }

    public static BuildSdConfig parseString(String rawContent) {
        return parseString(rawContent, null);
    }

    public static BuildSdConfig parseString(String rawContent, Map<String, String> properties) {
        Collector c = new Collector();
        if (properties != null) c.env.props.putAll(properties);
        c.env.env.putAll(safeEnv());
        if (rawContent == null || rawContent.trim().isEmpty()) {
            c.warn(1, "build.sd is empty; using Sandrix default SDK configuration.");
            return c.build();
        }
        c.run(rawContent, "", Role.MODULE, looksLikeGradle(rawContent));
        return c.build();
    }

    /**
     * Finds the build file that configures the Android application of a project folder:
     * {@code build.sd}, then a Gradle script that contains an {@code android {}} block, then
     * {@code app/} (or any direct child folder) with the same rules. Falls back to the root
     * Gradle script, and returns null if there is no build file at all.
     */
    public static File resolveBuildFile(File projectRoot) {
        if (projectRoot == null) return null;
        File sd = new File(projectRoot, "build.sd");
        if (sd.isFile()) return sd;
        File rootGradle = firstExisting(projectRoot, "build.gradle", "build.gradle.kts");
        if (rootGradle != null && isAndroidModuleScript(rootGradle)) return rootGradle;

        File appDir = new File(projectRoot, "app");
        File[] candidates = projectRoot.listFiles();
        List<File> dirs = new ArrayList<>();
        if (appDir.isDirectory()) dirs.add(appDir);
        if (candidates != null) {
            Arrays.sort(candidates);
            for (File f : candidates) {
                if (f.isDirectory() && !f.equals(appDir) && !f.getName().startsWith(".")
                        && !f.getName().equals("build")) dirs.add(f);
            }
        }
        for (File d : dirs) {
            File dsd = new File(d, "build.sd");
            if (dsd.isFile()) return dsd;
            File g = firstExisting(d, "build.gradle", "build.gradle.kts");
            if (g != null && isAndroidModuleScript(g)) return g;
        }
        return rootGradle;
    }

    public static String normalizeJavaVersionToken(String raw) {
        if (raw == null) return null;
        String token = raw.trim()
                .replace("\"", "")
                .replace("'", "")
                .trim();
        if (token.isEmpty()) return null;
        String upper = token.toUpperCase(Locale.ROOT);
        if (upper.equals("1.8") || upper.equals("8") || upper.endsWith("VERSION_1_8") || upper.endsWith("VERSION_8")) {
            return "1.8";
        }
        if (upper.equals("11") || upper.endsWith("VERSION_11")) {
            return "11";
        }
        if (upper.equals("17") || upper.endsWith("VERSION_17")) {
            return "17";
        }
        if (upper.startsWith("JAVAVERSION.VERSION_")) {
            String suffix = upper.substring("JAVAVERSION.VERSION_".length()).replace('_', '.');
            return normalizeJavaVersionToken(suffix);
        }
        if (upper.startsWith("VERSION_")) {
            String suffix = upper.substring("VERSION_".length()).replace('_', '.');
            return normalizeJavaVersionToken(suffix);
        }
        try {
            int ver = Integer.parseInt(token);
            if (ver >= 9 && ver <= 17) {
                return String.valueOf(ver);
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    // =====================================================================================
    // Self-update support: bump versionCode / versionName
    // =====================================================================================

    /**
     * Raises the app version so a self-built APK can be installed over the running one (Android only
     * accepts an update with a higher {@code versionCode}). Works for every way the version can be
     * declared: a literal in the build file, or a Gradle property such as {@code appVersionCode}
     * in {@code gradle.properties}. Pass {@code newCode <= 0} / {@code newName == null} to leave a
     * part unchanged.
     *
     * @return a human readable list of what was changed (empty if nothing was)
     */
    public static List<String> bumpVersion(File projectRoot, int newCode, String newName) throws IOException {
        List<String> changes = new ArrayList<>();
        File buildFile = resolveBuildFile(projectRoot);
        if (buildFile == null) return changes;
        BuildSdConfig cfg = parse(buildFile);
        Extras ex = cfg.extras;
        File moduleDir = buildFile.getAbsoluteFile().getParentFile();
        File rootDir = findRootDir(moduleDir);

        if (newCode > 0) {
            if (ex.versionCodeProperty != null) {
                File pf = propertiesFileFor(moduleDir, rootDir, ex.versionCodeProperty);
                setGradleProperty(pf, ex.versionCodeProperty, String.valueOf(newCode));
                changes.add(pf.getName() + ": " + ex.versionCodeProperty + "=" + newCode);
            } else if (ex.versionCodeLine > 0 && replaceLiteralOnLine(buildFile, ex.versionCodeLine, true,
                    String.valueOf(newCode))) {
                changes.add(buildFile.getName() + ":" + ex.versionCodeLine + " versionCode " + newCode);
            }
        }
        if (newName != null && !newName.trim().isEmpty()) {
            if (ex.versionNameProperty != null) {
                File pf = propertiesFileFor(moduleDir, rootDir, ex.versionNameProperty);
                setGradleProperty(pf, ex.versionNameProperty, newName.trim());
                changes.add(pf.getName() + ": " + ex.versionNameProperty + "=" + newName.trim());
            } else if (ex.versionNameLine > 0 && replaceLiteralOnLine(buildFile, ex.versionNameLine, false,
                    newName.trim())) {
                changes.add(buildFile.getName() + ":" + ex.versionNameLine + " versionName " + newName.trim());
            }
        }
        return changes;
    }

    /** Sets {@code key=value} in a {@code .properties} file, keeping every other line untouched. */
    public static void setGradleProperty(File propsFile, String key, String value) throws IOException {
        String existing = propsFile.isFile() ? readUtf8(propsFile) : "";
        String[] lines = existing.isEmpty() ? new String[0] : existing.split("\\r?\\n", -1);
        List<String> out = new ArrayList<>();
        boolean replaced = false;
        Pattern keyLine = Pattern.compile("^\\s*" + Pattern.quote(key) + "\\s*[=:].*$");
        for (String l : lines) {
            if (!replaced && keyLine.matcher(l).matches()) {
                out.add(key + "=" + value);
                replaced = true;
            } else {
                out.add(l);
            }
        }
        if (!replaced) {
            while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
            out.add(key + "=" + value);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        writeUtf8(propsFile, GradleScript.join(out, "\n") + "\n");
    }

    private static File propertiesFileFor(File moduleDir, File rootDir, String key) throws IOException {
        File module = new File(moduleDir, "gradle.properties");
        File root = new File(rootDir, "gradle.properties");
        Map<String, String> probe = new LinkedHashMap<>();
        if (module.isFile()) {
            loadProperties(module, probe);
            if (probe.containsKey(key)) return module;
        }
        return root.isFile() || !module.isFile() ? root : module;
    }

    private static boolean replaceLiteralOnLine(File file, int line, boolean numeric, String value) throws IOException {
        String[] lines = readUtf8(file).split("\\r?\\n", -1);
        if (line < 1 || line > lines.length) return false;
        String l = lines[line - 1];
        String replaced;
        if (numeric) {
            replaced = l.replaceFirst("(version[Cc]ode\\s*[=(]?\\s*)\\d+", "$1" + Matcher.quoteReplacement(value));
        } else {
            replaced = l.replaceFirst("(version[Nn]ame\\s*[=(]?\\s*)([\"'])[^\"']*([\"'])",
                    "$1$2" + Matcher.quoteReplacement(value) + "$3");
        }
        if (replaced.equals(l)) return false;
        lines[line - 1] = replaced;
        writeUtf8(file, GradleScript.join(Arrays.asList(lines), "\n"));
        return true;
    }

    // =====================================================================================
    // Dependency editing (Dependency Manager dialog)
    // =====================================================================================

    /**
     * Adds or updates a dependency inside the module's {@code dependencies { }} block. Only the
     * module-level block is touched: {@code buildscript { dependencies { classpath ... } }} is left alone.
     */
    public static void addOrUpdateDependency(File buildSdFile, String configuration, String coordinate) throws IOException {
        String existing = buildSdFile.exists() ? readUtf8(buildSdFile) : "";
        String config = (configuration == null || configuration.trim().isEmpty()) ? "implementation" : configuration.trim();
        String newLine = "    " + config + "(\"" + coordinate.trim() + "\")";

        String[] ga = coordinate.trim().split(":");
        String gaPrefix = (ga.length >= 2) ? (ga[0] + ":" + ga[1] + ":") : coordinate.trim();

        String[] lines = existing.split("\\r?\\n", -1);
        int[] span = locateDependenciesBlock(existing);
        List<String> out = new ArrayList<>(Arrays.asList(lines));

        if (span != null && span[1] > span[0]) {
            // lines are 1-based; block body is (span[0], span[1]) exclusive
            for (int i = span[0]; i < span[1] - 1 && i < out.size(); i++) {
                String t = out.get(i).trim();
                if (!t.isEmpty() && t.contains(gaPrefix) && !isTestConfiguration(t)) {
                    out.set(i, newLine);
                    writeUtf8(buildSdFile, GradleScript.join(out, "\n") + (existing.endsWith("\n") ? "" : "\n"));
                    return;
                }
            }
            out.add(span[1] - 1, newLine);
        } else {
            if (!existing.isEmpty() && !existing.endsWith("\n")) out.add("");
            // drop the trailing empty element produced by split() on a final newline
            while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
            out.add("");
            out.add("dependencies {");
            out.add(newLine);
            out.add("}");
        }
        writeUtf8(buildSdFile, GradleScript.join(out, "\n") + "\n");
    }

    /** Removes the first dependency line that matches a Maven coordinate (or its group:artifact). */
    public static boolean removeDependency(File buildSdFile, String coordinate) throws IOException {
        if (!buildSdFile.exists() || coordinate == null) return false;
        String content = readUtf8(buildSdFile);
        String[] lines = content.split("\\r?\\n", -1);
        int[] span = locateDependenciesBlock(content);
        int from = span != null ? span[0] : 0;
        int to = span != null ? span[1] - 1 : lines.length;

        String[] ga = coordinate.trim().split(":");
        String gaPrefix = ga.length >= 2 ? ga[0] + ":" + ga[1] + ":" : null;
        int hit = -1;
        for (int i = from; i < to && i < lines.length; i++) {
            if (lines[i].contains(coordinate)) { hit = i; break; }
        }
        if (hit < 0 && gaPrefix != null) {
            for (int i = from; i < to && i < lines.length; i++) {
                if (lines[i].contains(gaPrefix)) { hit = i; break; }
            }
        }
        if (hit < 0) return false;
        List<String> out = new ArrayList<>(lines.length);
        for (int i = 0; i < lines.length; i++) if (i != hit) out.add(lines[i]);
        writeUtf8(buildSdFile, GradleScript.join(out, "\n") + "\n");
        return true;
    }

    private static boolean isTestConfiguration(String trimmedLine) {
        return trimmedLine.startsWith("test") || trimmedLine.startsWith("androidTest");
    }

    /**
     * Returns {1-based line of the "dependencies {" line, 1-based line of its closing brace} for the
     * module-level dependencies block, or null if there is none.
     */
    private static int[] locateDependenciesBlock(String content) {
        List<String> errors = new ArrayList<>();
        List<Node> tree = GradleScript.parseTree(GradleScript.lex(content, false), errors);
        for (Node n : tree) {
            if (n.hasBlock && n.head.size() >= 1 && n.head.get(0).isIdent("dependencies") && n.head.size() == 1) {
                return new int[]{n.line, n.endLine};
            }
        }
        return null;
    }

    // =====================================================================================
    // File helpers
    // =====================================================================================

    private static File firstExisting(File dir, String... names) {
        for (String n : names) {
            File f = new File(dir, n);
            if (f.isFile()) return f;
        }
        return null;
    }

    /** The Gradle root: nearest folder (module, parent, grandparent) that has a settings script. */
    private static File findRootDir(File moduleDir) {
        File d = moduleDir;
        for (int i = 0; i < 3 && d != null; i++) {
            if (firstExisting(d, "settings.gradle", "settings.gradle.kts") != null) return d;
            d = d.getParentFile();
        }
        return moduleDir;
    }

    private static boolean isAndroidModuleScript(File gradleFile) {
        try {
            String content = readUtf8(gradleFile);
            List<String> errs = new ArrayList<>();
            List<Node> tree = GradleScript.parseTree(GradleScript.lex(content, false), errs);
            for (Node n : tree) {
                if (n.hasBlock && n.head.size() == 1 && n.head.get(0).isIdent("android")) return true;
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean looksLikeGradle(String content) {
        String[] markers = {"plugins {", "plugins{", "android {", "android{", "buildscript", "apply plugin",
                "project.", "rootProject", "System.getenv", "defaultConfig", "ext {", "ext{"};
        for (String m : markers) if (content.contains(m)) return true;
        for (String line : content.split("\\r?\\n")) {
            String t = line.trim();
            if (t.startsWith("import ") || t.startsWith("def ") || t.startsWith("val ")) return true;
        }
        return false;
    }

    private static Map<String, String> safeEnv() {
        try {
            return new LinkedHashMap<>(System.getenv());
        } catch (RuntimeException e) {
            return Collections.emptyMap();
        }
    }

    private static void loadProperties(File f, Map<String, String> into) {
        if (f == null || !f.isFile()) return;
        try {
            java.util.Properties p = new java.util.Properties();
            try (FileInputStream in = new FileInputStream(f)) {
                p.load(in);
            }
            for (String k : p.stringPropertyNames()) into.put(k, p.getProperty(k));
        } catch (IOException ignored) {
            // an unreadable gradle.properties just means fewer known properties
        }
    }

    private static String readUtf8(File file) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static void writeUtf8(File file, String content) throws IOException {
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.exists()) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    // =====================================================================================
    // Collector: walks the statement tree and fills in the configuration
    // =====================================================================================

    private enum Role { MODULE, ROOT, SETTINGS }

    private static final Set<String> BUILTIN_REPOS = new HashSet<>(Arrays.asList(
            "google", "mavencentral", "jcenter", "mavenlocal", "gradleplugin portal", "gradlepluginportal"));

    /** Blocks whose children carry configuration we read. */
    private static final Set<String> PASS_BLOCKS = new HashSet<>(Arrays.asList(
            "android", "defaultconfig", "buildtypes", "debug", "release", "compileoptions", "packaging",
            "packagingoptions", "resources", "jnilibs", "ndk", "buildfeatures", "plugins", "dependencies",
            "repositories", "allprojects", "subprojects", "java", "toolchain", "ext", "extra",
            "dependencyresolutionmanagement", "compilesdk", "maven", "flatdir"));

    /** Blocks that never influence an on-device build; skipped without a warning. */
    private static final Set<String> QUIET_BLOCKS = new HashSet<>(Arrays.asList(
            "lint", "lintoptions", "aaptoptions", "androidresources", "dexoptions", "testoptions", "signingconfigs",
            "tasks", "task", "configurations", "afterevaluate", "gradle", "publishing", "signing", "jacoco",
            "credentials", "content", "authentication", "bundle", "installation", "viewbinding", "buildscript",
            "pluginmanagement", "versioncatalogs", "constraints", "exclusivecontent", "filtering", "subprojects0"));

    /** Blocks that change the build result but that the Sandrix engine does not implement. */
    private static final Map<String, String> UNSUPPORTED_BLOCKS = new LinkedHashMap<>();
    static {
        UNSUPPORTED_BLOCKS.put("productflavors", "productFlavors are not supported; only the debug and release build types are built.");
        UNSUPPORTED_BLOCKS.put("flavordimensions", "flavorDimensions are not supported by the Sandrix build engine.");
        UNSUPPORTED_BLOCKS.put("splits", "ABI/density splits are not supported; a single APK is built.");
        UNSUPPORTED_BLOCKS.put("externalnativebuild", "externalNativeBuild (CMake / ndk-build) is not supported.");
        UNSUPPORTED_BLOCKS.put("sourcesets", "Custom sourceSets are ignored; the standard src/main layout is used.");
        UNSUPPORTED_BLOCKS.put("kotlinoptions", "Kotlin is not compiled by the Sandrix build engine (Java only).");
        UNSUPPORTED_BLOCKS.put("kotlin", "Kotlin is not compiled by the Sandrix build engine (Java only).");
        UNSUPPORTED_BLOCKS.put("composeoptions", "Jetpack Compose is not supported by the Sandrix build engine.");
        UNSUPPORTED_BLOCKS.put("dynamicfeatures", "Dynamic feature modules are not supported.");
        UNSUPPORTED_BLOCKS.put("androidcomponents",
                "androidComponents { } hooks (e.g. AGP bytecode transforms) are not executed by the Sandrix build engine.");
    }

    /** Settings that are valid in Gradle scripts but never change what the engine builds. */
    private static final Set<String> SILENT_KEYS = new HashSet<>(Arrays.asList(
            "testinstrumentationrunner", "excludes0", "crunchpngs", "iscrunchpngs", "useandroidx", "includeinapk",
            "debuggable", "isdebuggable", "signingconfig", "manifestplaceholders", "resconfigs",
            "resourceconfigurations", "buildtoolsversion", "ndkversion", "uselegacypackaging", "buildconfig",
            "vectordrawables", "usesupportlibrary", "generatedensities", "testcoverageenabled", "jniDebuggable",
            "isjnidebuggable", "renderscriptdebuggable", "pseudolocalesenabled", "ispseudolocalesenabled",
            "zipalignenabled", "iszipalignenabled", "checkreleasebuilds", "abortonerror", "disable", "enable",
            "checkdependencies", "warningsaserrors", "lintconfig", "baseline", "id", "version", "apply", "alias",
            "mlmodelbinding", "aidl", "renderscript", "shaders", "prefab", "resvalues", "buildconfigfield0",
            "enablev1signing", "enablev2signing", "datalanguage", "unitests", "name", "description", "group",
            "archivesbasename", "compilesdkpreview", "targetsdkpreview", "minsdkpreview", "extractnativelibs",
            "ignoreassetspattern", "nonres", "initwith", "matchingfallbacks"));

    private static final Set<String> SD_SILENT_KEYS = new HashSet<>(Arrays.asList(
            "testInstrumentationRunner", "excludes", "isCrunchPngs", "viewBinding", "buildConfig",
            "useAndroidX", "includeInApk", "id", "apply"));

    private static final Set<String> NAMED_FACTORIES = new HashSet<>(Arrays.asList(
            "getbyname", "create", "named", "register", "maybecreate", "creating", "getting", "registering"));

    private static final Set<String> DEP_CONFIGS = new HashSet<>(Arrays.asList(
            "implementation", "api", "compileonly", "runtimeonly", "compile", "runtime", "provided",
            "compileonlyapi", "implementationnovariant"));

    private static final Set<String> UNSUPPORTED_DEP_CONFIGS = new HashSet<>(Arrays.asList(
            "annotationprocessor", "kapt", "ksp", "corelibrarydesugaring"));

    private static final Pattern TEST_CONFIG = Pattern.compile("^(test|androidtest|testfixtures|kapttest|kaptandroidtest|"
            + "ksptest|kspandroidtest|annotationprocessortest|annotationprocessorandroidtest|debugandroidtest).*$");

    private static final class Collector {
        final GradleScript.Env env = new GradleScript.Env();
        final GradleScript.Evaluator ev = new GradleScript.Evaluator(env);

        boolean gradle;
        Role role = Role.MODULE;
        String label = "";
        String sourceFile = "";

        int compileSdk = 36;
        int minSdk = 24;
        int targetSdk = 34;
        int versionCode = 1;
        String versionName = "1.0";
        String namespace = "";
        String applicationId = "";
        boolean multiDexEnabled = true;
        String javaVersion = "1.8";
        String srcCompat;
        String tgtCompat;
        String debugAppIdSuffix = "";
        String debugVersionSuffix = "";
        String releaseAppIdSuffix = "";
        String releaseVersionSuffix = "";
        boolean debugMinifyEnabled = false;
        boolean releaseMinifyEnabled = false;
        boolean releaseShrinkResources = false;
        boolean optimizeEnabled = true;
        final List<String> proguardFiles = new ArrayList<>();
        final List<DependencySpec> dependencies = new ArrayList<>();
        final List<LocalFileSpec> localFiles = new ArrayList<>();
        final Set<String> repositories = new LinkedHashSet<>();
        final List<BuildConfigFieldSpec> buildConfigFields = new ArrayList<>();
        final List<ParseWarning> warnings = new ArrayList<>();
        final List<String> plugins = new ArrayList<>();
        final List<String> abiFilters = new ArrayList<>();
        final List<String> packagingExcludes = new ArrayList<>();
        final List<String> packagingPickFirsts = new ArrayList<>();
        final Set<String> warnedOnce = new HashSet<>();
        final List<String> flatDirs = new ArrayList<>();

        String versionCodeProp;
        String versionNameProp;
        int versionCodeLine = -1;
        int versionNameLine = -1;

        // ---- running a script --------------------------------------------------------------

        void run(String content, String fileLabel, Role r, boolean gradleDialect) {
            this.label = fileLabel;
            this.role = r;
            this.gradle = gradleDialect;
            List<String> errors = new ArrayList<>();
            List<Node> tree = GradleScript.parseTree(GradleScript.lex(content, !gradleDialect), errors);
            for (String e : errors) warn(1, e);
            walk(tree, new ArrayList<String>());
        }

        void warn(int line, String message) {
            warnings.add(new ParseWarning(line, label + message));
        }

        void warnOnce(String key, int line, String message) {
            if (warnedOnce.add(key)) warn(line, message);
        }

        // ---- tree walking ---------------------------------------------------------------

        void walk(List<Node> nodes, List<String> ctx) {
            for (Node n : nodes) {
                try {
                    visit(n, ctx);
                } catch (RuntimeException e) {
                    warn(n.line, "Skipped line that could not be parsed: " + n.headText());
                }
            }
        }

        void visit(Node n, List<String> ctx) {
            Stmt s = GradleScript.analyze(n.head);
            switch (s.kind) {
                case EMPTY:
                case IMPORT:
                case CLASS:
                    return;
                case DECL:
                    if (!n.hasBlock) {
                        Object v = s.rhs == null || s.rhs.isEmpty() ? null : ev.eval(s.rhs);
                        env.vars.put(s.declName, v);
                    }
                    return;
                case ASSIGN:
                    assign(ctx, s, n);
                    return;
                case CALL:
                    if (n.hasBlock) block(ctx, s, n); else call(ctx, s, n);
                    return;
                default:
                    if (!gradle && !n.head.isEmpty()) warn(n.line, "Unrecognized build.sd directive: " + n.headText());
            }
        }

        // ---- blocks ---------------------------------------------------------------------

        void block(List<String> ctx, Stmt s, Node n) {
            List<String> path = stripProject(s.path);
            if (path.isEmpty()) return;
            String last = lower(path.get(path.size() - 1));
            if (path.size() == 1 && last.equals("if")) { ifChain(ctx, n); return; }
            if (last.equals("else")) return;

            List<String> newCtx = new ArrayList<>(ctx);
            for (int i = 0; i < path.size() - 1; i++) newCtx.add(lower(path.get(i)));
            String blockName = last;
            if (NAMED_FACTORIES.contains(last) && !s.args.isEmpty()) {
                Object nm = ev.eval(s.args.get(0).expr);
                if (nm instanceof String) blockName = lower((String) nm);
            }

            if (blockName.equals("buildscript")) {
                // only variables declared there (ext { kotlin_version = ... }) are useful to us
                for (Node child : n.body) {
                    Stmt cs = GradleScript.analyze(child.head);
                    boolean isExt = cs.kind == Stmt.Kind.CALL && child.hasBlock
                            && (cs.name().equals("ext") || cs.name().equals("extra"));
                    if (isExt || cs.kind == Stmt.Kind.DECL || cs.kind == Stmt.Kind.ASSIGN) {
                        List<Node> single = Collections.singletonList(child);
                        walk(single, new ArrayList<String>());
                    }
                }
                return;
            }
            if (UNSUPPORTED_BLOCKS.containsKey(blockName)) {
                // empty blocks are harmless
                if (blockName.equals("androidcomponents") || !n.body.isEmpty()) {
                    warnOnce("block:" + blockName, n.line, UNSUPPORTED_BLOCKS.get(blockName));
                }
                return;
            }
            if (QUIET_BLOCKS.contains(blockName)) return;

            if (role != Role.MODULE) {
                boolean allowed = blockName.equals("allprojects") || blockName.equals("subprojects")
                        || blockName.equals("repositories") || blockName.equals("ext") || blockName.equals("extra")
                        || blockName.equals("dependencyresolutionmanagement") || blockName.equals("maven")
                        || blockName.equals("flatdir") || blockName.equals("java");
                if (!allowed) return;
                if (blockName.equals("java")) return;
            }
            if (blockName.equals("dependencies") && newCtx.contains("constraints")) return;

            if (PASS_BLOCKS.contains(blockName)) {
                newCtx.add(blockName);
                if (blockName.equals("debug") || blockName.equals("release")) {
                    // build types other than debug/release are not built
                }
                walk(n.body, newCtx);
                return;
            }

            // Custom build types such as "staging" inside buildTypes {}
            if (!newCtx.isEmpty() && newCtx.get(newCtx.size() - 1).equals("buildtypes")) {
                warnOnce("buildtype:" + blockName, n.line, "Build type '" + blockName
                        + "' is ignored; only 'debug' and 'release' are built.");
                return;
            }
            if (!newCtx.isEmpty() && newCtx.get(newCtx.size() - 1).equals("dependencies")) {
                // dependency with a configuration closure: implementation('x') { exclude ... }
                call(ctx, s, n);
                return;
            }
            if (!gradle) {
                warn(n.line, "Unrecognized build.sd directive: " + n.headText());
            }
        }

        void ifChain(List<String> ctx, Node n) {
            Node cur = n;
            boolean first = true;
            while (cur != null) {
                boolean isElse = cur.head.get(0).isIdent("else");
                boolean hasCond = !isElse || (cur.head.size() > 1 && cur.head.get(1).isIdent("if"));
                if (!hasCond) {
                    walk(cur.body, ctx);
                    return;
                }
                int condStart = isElse ? 2 : 1;
                List<Tok> condToks = cur.head.subList(Math.min(condStart, cur.head.size()), cur.head.size());
                Object cond;
                if (!condToks.isEmpty() && condToks.get(0).isOp("(")) {
                    int close = GradleScript.matching(condToks, 0);
                    cond = ev.eval(condToks.subList(1, Math.max(1, close)));
                } else {
                    cond = GradleScript.UNKNOWN;
                }
                if (cond == GradleScript.UNKNOWN) return; // cannot decide: stay out of every branch
                if (GradleScript.truthy(cond)) {
                    walk(cur.body, ctx);
                    return;
                }
                cur = cur.elseNode;
                first = false;
            }
        }

        // ---- assignments and calls --------------------------------------------------------

        void assign(List<String> ctx, Stmt s, Node n) {
            List<String> path = stripProject(s.path);
            if (path.isEmpty()) return;
            String first = lower(path.get(0));
            if (first.equals("ext") || first.equals("extra")) {
                if (path.size() >= 2) env.vars.put(path.get(path.size() - 1), ev.eval(s.rhs));
                return;
            }
            for (String seg : path) {
                if (lower(seg).equals("sourcesets")) {
                    warnOnce("block:sourcesets", n.line, UNSUPPORTED_BLOCKS.get("sourcesets"));
                    return;
                }
            }
            List<String> c2 = new ArrayList<>(ctx);
            for (int i = 0; i < path.size() - 1; i++) c2.add(lower(path.get(i)));
            String key = path.get(path.size() - 1);
            if (!c2.isEmpty() && (c2.get(c2.size() - 1).equals("ext") || c2.get(c2.size() - 1).equals("extra"))) {
                Object v = ev.eval(s.rhs);
                if (s.op != null && s.op.equals("+=")) {
                    Object old = env.vars.get(key);
                    v = (old instanceof List && v instanceof List) ? concat((List<?>) old, (List<?>) v) : v;
                }
                env.vars.put(key, v);
                return;
            }
            Object v = s.rhs == null ? null : ev.eval(s.rhs);
            Setting st = new Setting(key, n, s.rhs);
            st.assignOp = s.op;
            st.positional.add(v);
            setting(c2, st);
        }

        void call(List<String> ctx, Stmt s, Node n) {
            List<String> path = stripProject(s.path);
            if (path.isEmpty()) return;
            String first = lower(path.get(0));
            String name = path.get(path.size() - 1);

            if ((first.equals("ext") || first.equals("extra")) && lower(name).equals("set") && s.args.size() == 2) {
                Object k = ev.eval(s.args.get(0).expr);
                if (k instanceof String) env.vars.put((String) k, ev.eval(s.args.get(1).expr));
                return;
            }
            if (path.size() == 1 && lower(name).equals("apply")) {
                for (Arg a : s.args) {
                    if ("plugin".equals(a.name)) addPlugin(ev.eval(a.expr), n.line);
                }
                return;
            }
            List<String> c2 = new ArrayList<>(ctx);
            for (int i = 0; i < path.size() - 1; i++) c2.add(lower(path.get(i)));

            String scope = c2.isEmpty() ? "" : c2.get(c2.size() - 1);
            if (c2.contains("dependencies") && role == Role.MODULE && !c2.contains("constraints")
                    && !c2.contains("buildscript")) {
                dependency(name, s, n, c2);
                return;
            }
            if (scope.equals("plugins") && role == Role.MODULE) {
                plugin(name, s, n);
                return;
            }
            if (c2.contains("repositories") || (scope.equals("allprojects") && lower(name).equals("repositories"))) {
                repository(name, s, n, c2);
                return;
            }
            if (role != Role.MODULE) return;

            Setting st = new Setting(name, n, null);
            for (Arg a : s.args) {
                Object v = ev.eval(a.expr);
                if (a.name != null) st.named.put(a.name, v); else st.positional.add(v);
                st.rawArgs.add(a);
            }
            setting(c2, st);
        }

        // ---- settings -------------------------------------------------------------------

        final class Setting {
            final String key;
            final Node node;
            final List<Tok> rhs;
            final List<Object> positional = new ArrayList<>();
            final Map<String, Object> named = new LinkedHashMap<>();
            final List<Arg> rawArgs = new ArrayList<>();
            String assignOp;

            Setting(String key, Node node, List<Tok> rhs) {
                this.key = key;
                this.node = node;
                this.rhs = rhs;
            }

            Object first() { return positional.isEmpty() ? null : positional.get(0); }
            boolean unknown() {
                for (Object o : positional) if (o == GradleScript.UNKNOWN) return true;
                return false;
            }
            String text() { return node.headText(); }
        }

        @SuppressWarnings("unchecked")
        void setting(List<String> ctx, Setting st) {
            String scope = scopeOf(ctx);
            String key = st.key;
            if (key.length() > 2 && key.startsWith("is") && Character.isUpperCase(key.charAt(2))) {
                key = Character.toLowerCase(key.charAt(2)) + key.substring(3); // Kotlin: isMinifyEnabled
            }
            String lk = lower(key);
            int line = st.node.line;
            Object v = st.first();

            // list mutation helpers: abiFilters.add('x'), excludes.add('x'), abiFilters += [...]
            String parent = ctx.isEmpty() ? "" : ctx.get(ctx.size() - 1);
            if ((lk.equals("add") || lk.equals("addall") || lk.equals("plusassign"))
                    && (parent.equals("abifilters") || parent.equals("excludes") || parent.equals("pickfirsts"))) {
                List<String> target = parent.equals("abifilters") ? abiFilters
                        : parent.equals("excludes") ? packagingExcludes : packagingPickFirsts;
                addStrings(target, st.positional);
                return;
            }

            switch (lk) {
                case "namespace": {
                    String s = stringOf(v, st, "namespace");
                    if (s != null) namespace = s;
                    return;
                }
                case "applicationid": {
                    String s = stringOf(v, st, "applicationId");
                    if (s != null) applicationId = s;
                    return;
                }
                case "compilesdk": case "compilesdkversion": case "version": {
                    if (lk.equals("version") && !scope.equals("compilesdk")) break;
                    Integer i = intOf(v, st, "compileSdk");
                    if (i != null) compileSdk = i;
                    return;
                }
                case "minsdk": case "minsdkversion": {
                    Integer i = intOf(v, st, "minSdk");
                    if (i != null) minSdk = i;
                    return;
                }
                case "targetsdk": case "targetsdkversion": {
                    Integer i = intOf(v, st, "targetSdk");
                    if (i != null) targetSdk = i;
                    return;
                }
                case "versioncode": {
                    Integer i = intOf(v, st, "versionCode");
                    if (i != null) {
                        versionCode = i;
                        trackVersionSource(st, true);
                    }
                    return;
                }
                case "versionname": {
                    String s = stringOf(v, st, "versionName");
                    if (s != null) {
                        versionName = s;
                        trackVersionSource(st, false);
                    }
                    return;
                }
                case "multidexenabled": {
                    Boolean b = boolOf(v);
                    if (b != null) multiDexEnabled = b;
                    return;
                }
                case "applicationidsuffix": {
                    String s = stringOf(v, st, "applicationIdSuffix");
                    if (s != null) {
                        if (scope.equals("debug")) debugAppIdSuffix = s;
                        else if (scope.equals("release")) releaseAppIdSuffix = s;
                    }
                    return;
                }
                case "versionnamesuffix": {
                    String s = stringOf(v, st, "versionNameSuffix");
                    if (s != null) {
                        if (scope.equals("debug")) debugVersionSuffix = s;
                        else if (scope.equals("release")) releaseVersionSuffix = s;
                    }
                    return;
                }
                case "javaversion": case "sourcecompatibility": case "targetcompatibility": case "languageversion": {
                    if (lk.equals("languageversion") && !scope.equals("toolchain")) break;
                    if (v == GradleScript.UNKNOWN) {
                        warn(line, "Unsupported Java version directive: " + st.text());
                        return;
                    }
                    String parsed = normalizeJavaVersionToken(v == null ? null : GradleScript.str(v));
                    if (parsed == null) {
                        warn(line, "Unsupported Java version directive: " + st.text());
                        return;
                    }
                    if (lk.equals("sourcecompatibility")) srcCompat = parsed;
                    else if (lk.equals("targetcompatibility")) tgtCompat = parsed;
                    else javaVersion = parsed;
                    return;
                }
                case "minifyenabled": {
                    Boolean b = boolOf(v);
                    if (b == null) { cannotEvaluate(st, "minifyEnabled"); return; }
                    if (scope.equals("debug")) debugMinifyEnabled = b; else releaseMinifyEnabled = b;
                    return;
                }
                case "shrinkresources": {
                    Boolean b = boolOf(v);
                    if (b == null) { cannotEvaluate(st, "shrinkResources"); return; }
                    if (scope.equals("release") || scope.isEmpty() || scope.equals("android")) releaseShrinkResources = b;
                    return;
                }
                case "optimizeenabled": case "r8fullmode": {
                    Boolean b = boolOf(v);
                    if (b != null) optimizeEnabled = b;
                    return;
                }
                case "proguardfiles": case "proguardfile": case "consumerproguardfiles": case "consumerproguardfile": {
                    for (Object o : flatten(st.positional)) {
                        if (o == null || o == GradleScript.UNKNOWN) continue;
                        String path = GradleScript.str(o).trim();
                        if (path.isEmpty()) continue;
                        if (path.contains("proguard-android-optimize.txt")) { optimizeEnabled = true; continue; }
                        if (path.contains("proguard-android.txt")) { optimizeEnabled = false; continue; }
                        if (path.startsWith("proguard-android")) continue;
                        if (!proguardFiles.contains(path)) proguardFiles.add(path);
                    }
                    return;
                }
                case "buildconfigfield": {
                    if (st.positional.size() < 3 || st.positional.contains(GradleScript.UNKNOWN)) {
                        cannotEvaluate(st, "buildConfigField");
                        return;
                    }
                    String bt = scope.equals("debug") ? "debug" : scope.equals("release") ? "release" : "";
                    buildConfigFields.add(new BuildConfigFieldSpec(
                            GradleScript.str(st.positional.get(0)).trim(),
                            GradleScript.str(st.positional.get(1)).trim(),
                            GradleScript.str(st.positional.get(2)).trim(), bt));
                    return;
                }
                case "abifilters": {
                    addStrings(abiFilters, st.positional);
                    return;
                }
                case "excludes": case "exclude": {
                    if (isPackagingScope(scope)) { addStrings(packagingExcludes, st.positional); return; }
                    break;
                }
                case "pickfirsts": case "pickfirst": {
                    if (isPackagingScope(scope)) { addStrings(packagingPickFirsts, st.positional); return; }
                    break;
                }
                case "url": case "seturl": {
                    if (scope.equals("maven")) { addRepoUrl(v); return; }
                    break;
                }
                case "dirs": case "dir": {
                    if (scope.equals("flatdir")) { for (Object o : flatten(st.positional)) if (o != null) flatDirs.add(GradleScript.str(o)); return; }
                    break;
                }
                case "viewbinding": case "databinding": case "compose": {
                    if (scope.equals("buildfeatures") && Boolean.TRUE.equals(boolOf(v))) {
                        warnOnce("feature:" + lk, line, "buildFeatures." + key
                                + " is not supported by the Sandrix build engine; generated binding classes will be missing.");
                    }
                    return;
                }
                case "optimizeenabled0":
                    return;
                default:
                    break;
            }

            if (SILENT_KEYS.contains(lk)) return;
            if (!gradle) {
                if (SD_SILENT_KEYS.contains(st.key)) return;
                if (isPackagingScope(scope) || scope.equals("compileoptions") || scope.equals("signingconfigs")
                        || scope.equals("lint") || scope.equals("lintoptions")) return;
                if (v instanceof Number) warn(line, "Unknown numeric property '" + st.key + "'");
                else if (v instanceof String) warn(line, "Unknown string property '" + st.key + "'");
                else warn(line, "Unrecognized build.sd directive: " + st.text());
            }
        }

        void cannotEvaluate(Setting st, String key) {
            warn(st.node.line, "Could not evaluate '" + key + "' (" + st.text() + "); keeping the previous value.");
        }

        String stringOf(Object v, Setting st, String key) {
            if (v == GradleScript.UNKNOWN) { cannotEvaluate(st, key); return null; }
            if (v == null) return null;
            return GradleScript.str(v);
        }

        Integer intOf(Object v, Setting st, String key) {
            if (v == GradleScript.UNKNOWN) { cannotEvaluate(st, key); return null; }
            if (v instanceof Number) return ((Number) v).intValue();
            if (v instanceof String) {
                Matcher m = Pattern.compile("(\\d+)").matcher((String) v);
                if (m.find()) return Integer.parseInt(m.group(1)); // 'android-34'
            }
            if (v != null) cannotEvaluate(st, key);
            return null;
        }

        Boolean boolOf(Object v) {
            if (v == GradleScript.UNKNOWN || v == null) return null;
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof String) return "true".equalsIgnoreCase(((String) v).trim());
            return GradleScript.truthy(v);
        }

        void trackVersionSource(Setting st, boolean code) {
            // Re-evaluate to learn which gradle properties feed the value (appVersionCode, ...).
            env.touchedProps.clear();
            List<Tok> toks = st.rhs;
            if (toks == null && !st.rawArgs.isEmpty()) toks = st.rawArgs.get(0).expr;
            if (toks != null) ev.eval(toks);
            String prop = env.touchedProps.isEmpty() ? null : env.touchedProps.get(0);
            int literalLine = -1;
            if (prop == null && toks != null && toks.size() == 1
                    && (toks.get(0).type == TokType.NUM || (toks.get(0).type == TokType.STR && !toks.get(0).text.contains("$")))) {
                literalLine = toks.get(0).line;
            }
            if (code) { versionCodeProp = prop; versionCodeLine = literalLine; }
            else { versionNameProp = prop; versionNameLine = literalLine; }
            env.touchedProps.clear();
        }

        // ---- plugins ---------------------------------------------------------------------

        void plugin(String name, Stmt s, Node n) {
            String lname = lower(name);
            if (lname.equals("alias")) return;
            String id = null;
            if (lname.equals("id")) {
                if (s.args.isEmpty()) return;
                List<Tok> expr = s.args.get(0).expr;
                // "id 'x' version 'y' apply false" -> only the first expression matters
                boolean applyFalse = false;
                for (int i = 0; i + 1 < expr.size(); i++) {
                    if (expr.get(i).isIdent("apply") && expr.get(i + 1).isIdent("false")) applyFalse = true;
                }
                Object v = ev.eval(expr);
                if (applyFalse || v == null || v == GradleScript.UNKNOWN) return;
                id = GradleScript.str(v);
            } else if (lname.equals("kotlin") && !s.args.isEmpty()) {
                Object v = ev.eval(s.args.get(0).expr);
                if (v instanceof String) id = "org.jetbrains.kotlin." + v;
            } else if (s.args.isEmpty()) {
                id = name; // `java-library` / application style plugin
            }
            if (id != null) addPlugin(id, n.line);
        }

        void addPlugin(Object idObj, int line) {
            if (idObj == null || idObj == GradleScript.UNKNOWN) return;
            String id = GradleScript.str(idObj).trim();
            if (id.isEmpty() || plugins.contains(id)) return;
            plugins.add(id);
            if (id.contains("kotlin")) {
                warnOnce("plugin:kotlin", line, "Kotlin plugin '" + id
                        + "' detected: the Sandrix build engine compiles Java only, .kt sources are not built.");
            }
        }

        // ---- repositories ----------------------------------------------------------------

        void repository(String name, Stmt s, Node n, List<String> ctx) {
            String lname = lower(name);
            if (BUILTIN_REPOS.contains(lname) || lname.equals("jitpack")) return;
            if ((lname.equals("url") || lname.equals("seturl")) && !s.args.isEmpty()) {
                addRepoUrl(ev.eval(s.args.get(0).expr)); // inside maven { url 'x' }
                return;
            }
            if (lname.equals("dirs") || lname.equals("dir")) {
                for (Arg a : s.args) {
                    Object v = ev.eval(a.expr);
                    if (v != null && v != GradleScript.UNKNOWN) flatDirs.add(GradleScript.str(v));
                }
                return;
            }
            if (lname.equals("maven") || lname.equals("ivy")) {
                // maven("https://..") / maven(url = "...") / maven url: '...'
                for (Arg a : s.args) {
                    if (a.name == null || a.name.equals("url")) addRepoUrl(ev.eval(a.expr));
                }
                return;
            }
            if (lname.equals("flatdir")) return;
            if (!gradle) warn(n.line, "Unrecognized repository entry: " + n.headText());
        }

        void addRepoUrl(Object v) {
            if (v == null || v == GradleScript.UNKNOWN) return;
            String url = GradleScript.str(v).trim();
            if (!url.isEmpty()) repositories.add(url);
        }

        // ---- dependencies ----------------------------------------------------------------

        void dependency(String configName, Stmt s, Node n, List<String> ctx) {
            String lc = lower(configName);
            int line = n.line;
            if (TEST_CONFIG.matcher(lc).matches()) return;
            if (UNSUPPORTED_DEP_CONFIGS.contains(lc)) {
                warnOnce("dep:" + lc, line, "'" + configName + "' is not supported by the Sandrix build engine and was ignored"
                        + (lc.equals("annotationprocessor") || lc.equals("kapt") || lc.equals("ksp")
                        ? " (annotation processing does not run on-device)." : "."));
                return;
            }
            String variant = "";
            String base = lc;
            if (lc.startsWith("debug") && DEP_CONFIGS.contains(lc.substring(5))) { variant = "debug"; base = lc.substring(5); }
            else if (lc.startsWith("release") && DEP_CONFIGS.contains(lc.substring(7))) { variant = "release"; base = lc.substring(7); }
            if (!DEP_CONFIGS.contains(base)) {
                if (!gradle) warn(line, "Unrecognized dependency entry: " + n.headText());
                return;
            }
            String configuration = base.equals("compile") ? "implementation"
                    : base.equals("provided") ? "compileOnly"
                    : base.equals("runtime") ? "runtimeOnly" : configName.substring(variant.length() == 0 ? 0 : variant.length());
            if (variant.length() > 0) {
                // restore the original casing of the base configuration
                configuration = Character.toLowerCase(configName.charAt(variant.length())) + configName.substring(variant.length() + 1);
            }

            // Map notation: implementation group: 'g', name: 'a', version: 'v'
            Map<String, Object> named = new LinkedHashMap<>();
            List<Object> positional = new ArrayList<>();
            for (Arg a : s.args) {
                Object v = ev.eval(a.expr);
                if (a.name != null) named.put(a.name, v); else positional.add(v);
            }
            if (!named.isEmpty()) positional.add(new GradleScript.MapDep(named));
            if (positional.isEmpty()) {
                if (!gradle) warn(line, "Unrecognized dependency entry: " + n.headText());
                return;
            }
            for (Object o : positional) addDependencyValue(o, configuration, variant, line, n);
        }

        @SuppressWarnings("unchecked")
        void addDependencyValue(Object o, String configuration, String variant, int line, Node n) {
            if (o == null) return;
            if (o == GradleScript.UNKNOWN) {
                warn(line, "Could not evaluate dependency '" + n.headText() + "'; it was skipped.");
                return;
            }
            if (o instanceof List) {
                for (Object x : (List<Object>) o) addDependencyValue(x, configuration, variant, line, n);
                return;
            }
            if (o instanceof GradleScript.CatalogRef) {
                GradleScript.CatalogRef ref = (GradleScript.CatalogRef) o;
                Object r = env.catalog == null ? null : env.catalog.resolve(ref.catalog, ref.segments);
                if (r == null) {
                    warn(line, "Unknown version catalog entry '" + ref.catalog + "." + GradleScript.join(ref.segments, ".") + "'.");
                } else {
                    addDependencyValue(r, configuration, variant, line, n);
                }
                return;
            }
            if (o instanceof GradleScript.ProjectRef) {
                warnOnce("dep:" + o, line, "Module dependency " + o + " is not supported; only external libraries and libs/ files are resolved.");
                return;
            }
            if (o instanceof GradleScript.PlatformRef) {
                warnOnce("dep:platform", line, "platform()/BOM dependencies are not supported; libraries without a version resolve to the latest release.");
                addDependencyValue(((GradleScript.PlatformRef) o).inner, configuration, variant, line, n);
                return;
            }
            if (o instanceof GradleScript.FileDep) {
                GradleScript.FileDep fd = (GradleScript.FileDep) o;
                for (String p : fd.paths) {
                    if (!p.trim().isEmpty()) localFiles.add(new LocalFileSpec(p.trim(), configuration, line, fd.tree, variant));
                }
                if (fd.paths.isEmpty()) warn(line, fd.tree ? "Could not parse directory in fileTree(...): " + n.headText()
                        : "Empty files(...) dependency declaration.");
                return;
            }
            if (o instanceof GradleScript.MapDep) {
                Map<String, Object> m = ((GradleScript.MapDep) o).map;
                Object group = m.get("group");
                Object nm = m.get("name");
                Object ver = m.get("version");
                Object ext = m.get("ext");
                if (group == GradleScript.UNKNOWN || nm == GradleScript.UNKNOWN || ver == GradleScript.UNKNOWN) {
                    warn(line, "Could not evaluate dependency '" + n.headText() + "'; it was skipped.");
                    return;
                }
                if (group == null && nm != null && ext != null) { // flatDir style: name: 'x', ext: 'aar'
                    String dir = flatDirs.isEmpty() ? "libs" : flatDirs.get(0);
                    localFiles.add(new LocalFileSpec(dir + "/" + GradleScript.str(nm) + "." + GradleScript.str(ext),
                            configuration, line, false, variant));
                    return;
                }
                if (group == null || nm == null) {
                    warn(line, "Unsupported dependency notation: " + n.headText());
                    return;
                }
                String coord = GradleScript.str(group) + ":" + GradleScript.str(nm)
                        + (ver != null ? ":" + GradleScript.str(ver) : "")
                        + (ext != null && !GradleScript.str(ext).equals("jar") ? "@" + GradleScript.str(ext) : "");
                addCoordinate(coord, configuration, variant, line);
                return;
            }
            addCoordinate(GradleScript.str(o), configuration, variant, line);
        }

        void addCoordinate(String coordinate, String configuration, String variant, int line) {
            String trimmed = coordinate.trim();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".jar") || lower.endsWith(".aar")) {
                localFiles.add(new LocalFileSpec(trimmed, configuration, line, false, variant));
                return;
            }
            DependencySpec spec = DependencySpec.parse(trimmed, line, configuration, variant);
            if (spec != null) dependencies.add(spec);
            else warn(line, "Malformed Maven coordinate '" + coordinate + "'. Expected group:artifact:version.");
        }

        // ---- final result ----------------------------------------------------------------

        BuildSdConfig build() {
            String jv = javaVersion;
            if (srcCompat != null || tgtCompat != null) {
                if (srcCompat != null && tgtCompat != null) jv = javaOrdinal(srcCompat) >= javaOrdinal(tgtCompat) ? srcCompat : tgtCompat;
                else jv = srcCompat != null ? srcCompat : tgtCompat;
            }
            if (minSdk > targetSdk) {
                warnings.add(new ParseWarning(1, "minSdk (" + minSdk + ") is greater than targetSdk (" + targetSdk + ")."));
            }
            if (targetSdk > compileSdk) {
                warnings.add(new ParseWarning(1, "targetSdk (" + targetSdk + ") exceeds compileSdk (" + compileSdk + ")."));
            }
            Map<String, String> props = new LinkedHashMap<>(env.props);
            Extras extras = new Extras(plugins, abiFilters, packagingExcludes, packagingPickFirsts,
                    versionCodeProp, versionNameProp, versionCodeLine, versionNameLine, props, sourceFile, gradle);
            return new BuildSdConfig(compileSdk, minSdk, targetSdk, versionCode, versionName, namespace,
                    applicationId, multiDexEnabled, jv, debugAppIdSuffix, debugVersionSuffix,
                    releaseAppIdSuffix, releaseVersionSuffix, debugMinifyEnabled, releaseMinifyEnabled,
                    releaseShrinkResources, optimizeEnabled, proguardFiles, dependencies, localFiles,
                    new ArrayList<>(repositories), buildConfigFields, warnings, extras);
        }

        // ---- small helpers ---------------------------------------------------------------

        private int javaOrdinal(String v) {
            return v.equals("1.8") ? 8 : Integer.parseInt(v);
        }

        private boolean isPackagingScope(String scope) {
            return scope.equals("packaging") || scope.equals("packagingoptions") || scope.equals("resources")
                    || scope.equals("jnilibs") || scope.equals("excludes") || scope.equals("pickfirsts");
        }

        private String scopeOf(List<String> ctx) {
            for (int i = ctx.size() - 1; i >= 0; i--) {
                String c = ctx.get(i);
                if (PASS_BLOCKS.contains(c) || c.equals("abifilters") || c.equals("excludes") || c.equals("pickfirsts")) return c;
            }
            return "";
        }

        private void addStrings(List<String> target, List<Object> values) {
            for (Object o : flatten(values)) {
                if (o == null || o == GradleScript.UNKNOWN) continue;
                String s = GradleScript.str(o).trim();
                if (!s.isEmpty() && !target.contains(s)) target.add(s);
            }
        }

        @SuppressWarnings("unchecked")
        private List<Object> flatten(List<Object> values) {
            List<Object> out = new ArrayList<>();
            for (Object o : values) {
                if (o instanceof List) out.addAll(flatten((List<Object>) o)); else out.add(o);
            }
            return out;
        }

        private List<Object> concat(List<?> a, List<?> b) {
            List<Object> out = new ArrayList<>(a);
            out.addAll(b);
            return out;
        }

        private static String lower(String s) {
            return s.toLowerCase(Locale.ROOT);
        }

        private static List<String> stripProject(List<String> path) {
            int i = 0;
            while (i < path.size() - 1 && (path.get(i).equals("project") || path.get(i).equals("rootProject")
                    || path.get(i).equals("this"))) i++;
            return i == 0 ? path : new ArrayList<>(path.subList(i, path.size()));
        }
    }

    public static final class BuildConfigFieldSpec {
        public final String type;
        public final String name;
        public final String value;
        /** "" = every build type, otherwise "debug" or "release". */
        public final String buildType;

        public BuildConfigFieldSpec(String type, String name, String value) {
            this(type, name, value, "");
        }

        public BuildConfigFieldSpec(String type, String name, String value, String buildType) {
            this.type = type;
            this.name = name;
            this.value = value;
            this.buildType = buildType != null ? buildType : "";
        }
    }

    public static final class LocalFileSpec {
        public final String path;
        public final String configuration;
        public final int lineNumber;
        public final boolean isDirectoryTree;
        /** "" = every build, otherwise "debug" or "release" (debugImplementation / releaseImplementation). */
        public final String variant;

        public LocalFileSpec(String path, String configuration, int lineNumber, boolean isDirectoryTree) {
            this(path, configuration, lineNumber, isDirectoryTree, "");
        }

        public LocalFileSpec(String path, String configuration, int lineNumber, boolean isDirectoryTree, String variant) {
            this.path = path;
            this.configuration = configuration != null ? configuration : "implementation";
            this.lineNumber = lineNumber;
            this.isDirectoryTree = isDirectoryTree;
            this.variant = variant != null ? variant : "";
        }

        public boolean isCompileOnly() {
            return "compileOnly".equals(configuration);
        }
    }

    public static final class DependencySpec {
        public final String group;
        public final String artifact;
        public final String version;
        public final String rawCoordinate;
        public final int lineNumber;
        public final String configuration;
        public final String packagingOverride;
        /** "" = every build, otherwise "debug" or "release". */
        public final String variant;

        public DependencySpec(String group, String artifact, String version, String rawCoordinate, int lineNumber) {
            this(group, artifact, version, rawCoordinate, lineNumber, "implementation", null);
        }

        public DependencySpec(
                String group,
                String artifact,
                String version,
                String rawCoordinate,
                int lineNumber,
                String configuration,
                String packagingOverride) {
            this(group, artifact, version, rawCoordinate, lineNumber, configuration, packagingOverride, "");
        }

        public DependencySpec(
                String group,
                String artifact,
                String version,
                String rawCoordinate,
                int lineNumber,
                String configuration,
                String packagingOverride,
                String variant) {
            this.variant = variant != null ? variant : "";
            this.group = group;
            this.artifact = artifact;
            this.version = version;
            this.rawCoordinate = rawCoordinate;
            this.lineNumber = lineNumber;
            this.configuration = configuration != null ? configuration : "implementation";
            this.packagingOverride = packagingOverride;
        }

        public boolean isCompileOnly() {
            return "compileOnly".equals(configuration);
        }

        public static DependencySpec parse(String coordinate, int lineNumber) {
            return parse(coordinate, lineNumber, "implementation");
        }

        public static DependencySpec parse(String coordinate, int lineNumber, String configuration) {
            return parse(coordinate, lineNumber, configuration, "");
        }

        public static DependencySpec parse(String coordinate, int lineNumber, String configuration, String variant) {
            String trimmed = coordinate.trim();
            String pkgOverride = null;
            int atIdx = trimmed.indexOf('@');
            if (atIdx > 0) {
                pkgOverride = trimmed.substring(atIdx + 1).trim();
                trimmed = trimmed.substring(0, atIdx).trim();
            }
            String[] parts = trimmed.split(":");
            if (parts.length < 2 || parts[0].trim().isEmpty() || parts[1].trim().isEmpty()) {
                return null;
            }
            String ver = parts.length >= 3 && !parts[2].trim().isEmpty() ? parts[2].trim() : "latest";
            return new DependencySpec(parts[0].trim(), parts[1].trim(), ver, coordinate, lineNumber,
                    configuration, pkgOverride, variant);
        }

        public String toJarFileName() {
            return group.replace('.', '_') + "-" + artifact + "-" + version + ".jar";
        }
    }

    public static final class ParseWarning {
        public final int lineNumber;
        public final String message;

        public ParseWarning(int lineNumber, String message) {
            this.lineNumber = lineNumber;
            this.message = message;
        }
    }

    public static final class BuildSdConfig {
        public final int compileSdk;
        public final int minSdk;
        public final int targetSdk;
        public final int versionCode;
        public final String versionName;
        public final String namespace;
        public final String applicationId;
        public final boolean multiDexEnabled;
        public final String javaVersion;
        public final String debugApplicationIdSuffix;
        public final String debugVersionNameSuffix;
        public final String releaseApplicationIdSuffix;
        public final String releaseVersionNameSuffix;
        public final boolean debugMinifyEnabled;
        public final boolean releaseMinifyEnabled;
        public final boolean releaseShrinkResources;
        public final boolean optimizeEnabled;
        public final List<String> proguardFiles;
        public final List<DependencySpec> dependencies;
        public final List<LocalFileSpec> localFiles;
        public final List<String> repositories;
        public final List<BuildConfigFieldSpec> buildConfigFields;
        public final List<ParseWarning> warnings;
        /** Extra information that only Gradle-style scripts provide (plugins, ABI filters, version sources...). */
        public final Extras extras;

        public BuildSdConfig(
                int compileSdk,
                int minSdk,
                int targetSdk,
                int versionCode,
                String versionName,
                String namespace,
                String applicationId,
                List<DependencySpec> dependencies,
                List<ParseWarning> warnings) {
            this(compileSdk, minSdk, targetSdk, versionCode, versionName, namespace, applicationId,
                    true, "17", "", "", "", "", false, false, false, true, Collections.emptyList(),
                    dependencies, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), warnings);
        }

        public BuildSdConfig(
                int compileSdk,
                int minSdk,
                int targetSdk,
                int versionCode,
                String versionName,
                String namespace,
                String applicationId,
                List<DependencySpec> dependencies,
                List<String> repositories,
                List<ParseWarning> warnings) {
            this(compileSdk, minSdk, targetSdk, versionCode, versionName, namespace, applicationId,
                    true, "17", "", "", "", "", false, false, false, true, Collections.emptyList(),
                    dependencies, Collections.emptyList(), repositories, Collections.emptyList(), warnings);
        }

        public BuildSdConfig(
                int compileSdk,
                int minSdk,
                int targetSdk,
                int versionCode,
                String versionName,
                String namespace,
                String applicationId,
                List<DependencySpec> dependencies,
                List<LocalFileSpec> localFiles,
                List<String> repositories,
                List<ParseWarning> warnings) {
            this(compileSdk, minSdk, targetSdk, versionCode, versionName, namespace, applicationId,
                    true, "17", "", "", "", "", false, false, false, true, Collections.emptyList(),
                    dependencies, localFiles, repositories, Collections.emptyList(), warnings);
        }

        public BuildSdConfig(
                int compileSdk,
                int minSdk,
                int targetSdk,
                int versionCode,
                String versionName,
                String namespace,
                String applicationId,
                boolean multiDexEnabled,
                String debugApplicationIdSuffix,
                String debugVersionNameSuffix,
                String releaseApplicationIdSuffix,
                String releaseVersionNameSuffix,
                boolean releaseMinifyEnabled,
                List<DependencySpec> dependencies,
                List<LocalFileSpec> localFiles,
                List<String> repositories,
                List<BuildConfigFieldSpec> buildConfigFields,
                List<ParseWarning> warnings) {
            this(compileSdk, minSdk, targetSdk, versionCode, versionName, namespace, applicationId,
                    multiDexEnabled, "17", debugApplicationIdSuffix, debugVersionNameSuffix,
                    releaseApplicationIdSuffix, releaseVersionNameSuffix,
                    false, releaseMinifyEnabled, false, true, Collections.emptyList(),
                    dependencies, localFiles, repositories, buildConfigFields, warnings);
        }

        public BuildSdConfig(
                int compileSdk,
                int minSdk,
                int targetSdk,
                int versionCode,
                String versionName,
                String namespace,
                String applicationId,
                boolean multiDexEnabled,
                String javaVersion,
                String debugApplicationIdSuffix,
                String debugVersionNameSuffix,
                String releaseApplicationIdSuffix,
                String releaseVersionNameSuffix,
                boolean debugMinifyEnabled,
                boolean releaseMinifyEnabled,
                boolean releaseShrinkResources,
                boolean optimizeEnabled,
                List<String> proguardFiles,
                List<DependencySpec> dependencies,
                List<LocalFileSpec> localFiles,
                List<String> repositories,
                List<BuildConfigFieldSpec> buildConfigFields,
                List<ParseWarning> warnings) {
            this(compileSdk, minSdk, targetSdk, versionCode, versionName, namespace, applicationId,
                    multiDexEnabled, javaVersion, debugApplicationIdSuffix, debugVersionNameSuffix,
                    releaseApplicationIdSuffix, releaseVersionNameSuffix, debugMinifyEnabled,
                    releaseMinifyEnabled, releaseShrinkResources, optimizeEnabled, proguardFiles,
                    dependencies, localFiles, repositories, buildConfigFields, warnings, Extras.EMPTY);
        }

        public BuildSdConfig(
                int compileSdk,
                int minSdk,
                int targetSdk,
                int versionCode,
                String versionName,
                String namespace,
                String applicationId,
                boolean multiDexEnabled,
                String javaVersion,
                String debugApplicationIdSuffix,
                String debugVersionNameSuffix,
                String releaseApplicationIdSuffix,
                String releaseVersionNameSuffix,
                boolean debugMinifyEnabled,
                boolean releaseMinifyEnabled,
                boolean releaseShrinkResources,
                boolean optimizeEnabled,
                List<String> proguardFiles,
                List<DependencySpec> dependencies,
                List<LocalFileSpec> localFiles,
                List<String> repositories,
                List<BuildConfigFieldSpec> buildConfigFields,
                List<ParseWarning> warnings,
                Extras extras) {
            this.extras = extras != null ? extras : Extras.EMPTY;
            this.compileSdk = compileSdk;
            this.minSdk = minSdk;
            this.targetSdk = targetSdk;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.namespace = namespace;
            this.applicationId = applicationId;
            this.multiDexEnabled = multiDexEnabled;
            this.javaVersion = (javaVersion != null && !javaVersion.isEmpty()) ? javaVersion : "17";
            this.debugApplicationIdSuffix = debugApplicationIdSuffix != null ? debugApplicationIdSuffix : "";
            this.debugVersionNameSuffix = debugVersionNameSuffix != null ? debugVersionNameSuffix : "";
            this.releaseApplicationIdSuffix = releaseApplicationIdSuffix != null ? releaseApplicationIdSuffix : "";
            this.releaseVersionNameSuffix = releaseVersionNameSuffix != null ? releaseVersionNameSuffix : "";
            this.debugMinifyEnabled = debugMinifyEnabled;
            this.releaseMinifyEnabled = releaseMinifyEnabled;
            this.releaseShrinkResources = releaseShrinkResources;
            this.optimizeEnabled = optimizeEnabled;
            this.proguardFiles = Collections.unmodifiableList(new ArrayList<>(
                    proguardFiles != null ? proguardFiles : Collections.emptyList()));
            this.dependencies = Collections.unmodifiableList(new ArrayList<>(dependencies));
            this.localFiles = Collections.unmodifiableList(new ArrayList<>(localFiles));
            this.repositories = Collections.unmodifiableList(new ArrayList<>(repositories));
            this.buildConfigFields = Collections.unmodifiableList(new ArrayList<>(
                    buildConfigFields != null ? buildConfigFields : Collections.emptyList()));
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        }

        /**
         * Returns a copy that only contains what applies to one build type: dependencies declared as
         * {@code debugImplementation}/{@code releaseImplementation} and {@code buildConfigField}s
         * declared inside {@code debug {}} / {@code release {}} are filtered, and a build-type specific
         * field overrides a default field of the same name.
         */
        public BuildSdConfig forVariant(boolean releaseBuild) {
            String want = releaseBuild ? "release" : "debug";
            List<DependencySpec> deps = new ArrayList<>();
            for (DependencySpec d : dependencies) {
                if (d.variant.isEmpty() || d.variant.equals(want)) deps.add(d);
            }
            List<LocalFileSpec> files = new ArrayList<>();
            for (LocalFileSpec f : localFiles) {
                if (f.variant.isEmpty() || f.variant.equals(want)) files.add(f);
            }
            Map<String, BuildConfigFieldSpec> merged = new LinkedHashMap<>();
            for (BuildConfigFieldSpec f : buildConfigFields) {
                if (f.buildType.isEmpty()) merged.put(f.name, f);
            }
            for (BuildConfigFieldSpec f : buildConfigFields) {
                if (f.buildType.equals(want)) merged.put(f.name, f);
            }
            return new BuildSdConfig(compileSdk, minSdk, targetSdk, versionCode, versionName, namespace,
                    applicationId, multiDexEnabled, javaVersion, debugApplicationIdSuffix,
                    debugVersionNameSuffix, releaseApplicationIdSuffix, releaseVersionNameSuffix,
                    debugMinifyEnabled, releaseMinifyEnabled, releaseShrinkResources, optimizeEnabled,
                    proguardFiles, deps, files, repositories, new ArrayList<>(merged.values()),
                    warnings, extras);
        }

        public boolean isMinifyEnabledForVariant(boolean releaseBuild) {
            return releaseBuild ? releaseMinifyEnabled : debugMinifyEnabled;
        }

        public String effectiveApplicationId(String manifestPackage, boolean releaseBuild) {
            String base = (applicationId != null && !applicationId.isEmpty())
                    ? applicationId
                    : ((namespace != null && !namespace.isEmpty()) ? namespace : manifestPackage);
            if (base == null) base = "";
            String suffix = releaseBuild ? releaseApplicationIdSuffix : debugApplicationIdSuffix;
            return (suffix != null && !suffix.isEmpty()) ? base + suffix : base;
        }

        public String effectiveVersionName(boolean releaseBuild) {
            String base = versionName != null ? versionName : "1.0";
            String suffix = releaseBuild ? releaseVersionNameSuffix : debugVersionNameSuffix;
            return (suffix != null && !suffix.isEmpty()) ? base + suffix : base;
        }

        public String toSummary() {
            return "compileSdk=" + compileSdk
                    + ", minSdk=" + minSdk
                    + ", targetSdk=" + targetSdk
                    + ", java=" + javaVersion
                    + ", version=" + versionName + " (" + versionCode + ")"
                    + (releaseMinifyEnabled ? ", R8" : "")
                    + ", deps=" + (dependencies.size() + localFiles.size());
        }
    }

    /** Extra facts discovered while reading a Gradle-style script. */
    public static final class Extras {
        public static final Extras EMPTY = new Extras(
                Collections.<String>emptyList(), Collections.<String>emptyList(),
                Collections.<String>emptyList(), Collections.<String>emptyList(),
                null, null, -1, -1, Collections.<String, String>emptyMap(), "", false);

        /** Plugin ids applied by the script (plugins { id '...' } / apply plugin). */
        public final List<String> plugins;
        public final List<String> abiFilters;
        public final List<String> packagingExcludes;
        public final List<String> packagingPickFirsts;
        /** Gradle property that feeds versionCode (e.g. appVersionCode), or null if it is a literal. */
        public final String versionCodeProperty;
        public final String versionNameProperty;
        /** 1-based line of a literal versionCode / versionName, or -1. */
        public final int versionCodeLine;
        public final int versionNameLine;
        /** Project properties that were visible while parsing (gradle.properties + overrides). */
        public final Map<String, String> properties;
        public final String sourceFile;
        public final boolean gradleDialect;

        public Extras(List<String> plugins, List<String> abiFilters, List<String> packagingExcludes,
                      List<String> packagingPickFirsts, String versionCodeProperty, String versionNameProperty,
                      int versionCodeLine, int versionNameLine, Map<String, String> properties,
                      String sourceFile, boolean gradleDialect) {
            this.plugins = Collections.unmodifiableList(new ArrayList<>(plugins));
            this.abiFilters = Collections.unmodifiableList(new ArrayList<>(abiFilters));
            this.packagingExcludes = Collections.unmodifiableList(new ArrayList<>(packagingExcludes));
            this.packagingPickFirsts = Collections.unmodifiableList(new ArrayList<>(packagingPickFirsts));
            this.versionCodeProperty = versionCodeProperty;
            this.versionNameProperty = versionNameProperty;
            this.versionCodeLine = versionCodeLine;
            this.versionNameLine = versionNameLine;
            this.properties = Collections.unmodifiableMap(new LinkedHashMap<>(properties));
            this.sourceFile = sourceFile != null ? sourceFile : "";
            this.gradleDialect = gradleDialect;
        }

        public boolean hasPlugin(String id) {
            return plugins.contains(id);
        }
    }
}
