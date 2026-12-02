package com.example.sandrix;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.example.sandrix.config.BuildSdParser;
import com.example.sandrix.config.BuildSdParser.BuildSdConfig;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers the Gradle-script reader inside {@link BuildSdParser}, using the Sandrix Studio IDE's own
 * {@code app/build.gradle} as the main fixture (self-hosting).
 */
public class GradleParserTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static String fixture(String name) throws Exception {
        try (InputStream in = GradleParserTest.class.getResourceAsStream("/fixtures/" + name)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private File write(File dir, String name, String content) throws Exception {
        File f = new File(dir, name);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------------------------------
    // The IDE's own build.gradle
    // ---------------------------------------------------------------------------------------

    @Test
    public void parsesSandrixStudioOwnAppBuildGradle() throws Exception {
        BuildSdConfig c = BuildSdParser.parseString(fixture("sandrix_app_build.gradle"));
        assertEquals(36, c.compileSdk);
        assertEquals(24, c.minSdk);
        assertEquals(28, c.targetSdk);
        assertEquals("com.example", c.namespace);
        assertEquals("com.sandrixdev.sandrixide.v1", c.applicationId);
        assertEquals("17", c.javaVersion);
        assertTrue(c.multiDexEnabled);
        assertEquals(1, c.versionCode);          // appVersionCode property absent -> default '1'
        assertEquals("1.0", c.versionName);      // appVersionName property absent -> default '1.0'
        assertTrue(c.releaseMinifyEnabled);      // !project.hasProperty('noMinify')
        assertTrue(c.releaseShrinkResources);
        assertFalse(c.debugMinifyEnabled);
        assertTrue(c.optimizeEnabled);
        assertTrue(c.proguardFiles.contains("proguard-rules.pro"));
        assertEquals(1, c.extras.abiFilters.size());
        assertEquals("arm64-v8a", c.extras.abiFilters.get(0));
        assertTrue(c.extras.hasPlugin("com.android.application"));
        assertEquals(5, c.extras.packagingExcludes.size());
        assertEquals("appVersionCode", c.extras.versionCodeProperty);
        assertEquals("appVersionName", c.extras.versionNameProperty);

        // 14 Maven libraries + fileTree(dir: 'libs'); test dependencies are skipped
        assertEquals(14, c.dependencies.size());
        assertEquals("androidx.multidex", c.dependencies.get(0).group);
        assertEquals(1, c.localFiles.size());
        assertTrue(c.localFiles.get(0).isDirectoryTree);
        assertEquals("libs", c.localFiles.get(0).path);

        // Only the AGP instrumentation hook is reported; imports, def, if/else, class, signing are fine.
        assertEquals(c.warnings.toString(), 1, c.warnings.size());
        assertTrue(c.warnings.get(0).message.contains("androidComponents"));
    }

    @Test
    public void projectPropertiesFeedVersionAndMinify() throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put("appVersionCode", "42");
        props.put("appVersionName", "2.5.0");
        props.put("noMinify", "true");
        BuildSdConfig c = BuildSdParser.parseString(fixture("sandrix_app_build.gradle"), props);
        assertEquals(42, c.versionCode);
        assertEquals("2.5.0", c.versionName);
        assertFalse(c.releaseMinifyEnabled);
        assertFalse(c.releaseShrinkResources);
    }

    @Test
    public void selfHostingLayoutPicksAppModuleAndReadsGradleProperties() throws Exception {
        File root = tmp.newFolder("selfhost");
        write(root, "settings.gradle", "pluginManagement { repositories { google() } }\n"
                + "dependencyResolutionManagement {\n"
                + "    repositories {\n"
                + "        google()\n"
                + "        mavenCentral()\n"
                + "        maven { url 'https://jitpack.io' }\n"
                + "    }\n"
                + "}\n"
                + "rootProject.name = 'SandrixStudio'\n"
                + "include ':app'\n");
        write(root, "build.gradle", "plugins {\n    id 'com.android.application' version '8.9.1' apply false\n}\n");
        write(root, "gradle.properties", "appVersionCode=7\nappVersionName=1.2.3\n");
        write(root, "app/build.gradle", fixture("sandrix_app_build.gradle"));

        File buildFile = BuildSdParser.resolveBuildFile(root);
        assertEquals("app", buildFile.getParentFile().getName());

        BuildSdConfig c = BuildSdParser.parseProjectConfig(root);
        assertEquals(7, c.versionCode);
        assertEquals("1.2.3", c.versionName);
        assertEquals(1, c.repositories.size());
        assertEquals("https://jitpack.io", c.repositories.get(0));

        // a "-P" override beats gradle.properties
        Map<String, String> o = new HashMap<>();
        o.put("appVersionCode", "8");
        assertEquals(8, BuildSdParser.parseProjectConfig(root, o).versionCode);

        // the engine can also be pointed straight at the module folder
        BuildSdConfig m = BuildSdParser.parseProjectConfig(new File(root, "app"));
        assertEquals(7, m.versionCode);
    }

    @Test
    public void bumpVersionUpdatesGradlePropertiesForSelfUpdate() throws Exception {
        File root = tmp.newFolder("bump");
        write(root, "settings.gradle", "include ':app'\n");
        write(root, "gradle.properties", "org.gradle.parallel=true\nappVersionCode=7\nappVersionName=1.2.3\n");
        write(root, "app/build.gradle", fixture("sandrix_app_build.gradle"));

        List<String> changes = BuildSdParser.bumpVersion(root, 8, "1.2.4");
        assertEquals(2, changes.size());
        String props = read(new File(root, "gradle.properties"));
        assertTrue(props.contains("appVersionCode=8"));
        assertTrue(props.contains("appVersionName=1.2.4"));
        assertTrue(props.contains("org.gradle.parallel=true"));
        BuildSdConfig c = BuildSdParser.parseProjectConfig(root);
        assertEquals(8, c.versionCode);
        assertEquals("1.2.4", c.versionName);
    }

    @Test
    public void bumpVersionEditsLiteralValues() throws Exception {
        File root = tmp.newFolder("bump_literal");
        write(root, "build.gradle", "android {\n    defaultConfig {\n        versionCode 3\n"
                + "        versionName \"0.9\"\n    }\n}\n");
        BuildSdParser.bumpVersion(root, 4, "1.0");
        BuildSdConfig c = BuildSdParser.parseProjectConfig(root);
        assertEquals(4, c.versionCode);
        assertEquals("1.0", c.versionName);
    }

    // ---------------------------------------------------------------------------------------
    // Language features
    // ---------------------------------------------------------------------------------------

    @Test
    public void evaluatesConditionalsVariablesAndGStrings() throws Exception {
        String script = "def kotlinFree = true\n"
                + "def ver = '1.7.0'\n"
                + "ext { okhttp = '4.12.0' }\n"
                + "android {\n"
                + "    compileSdk = 35\n"
                + "    defaultConfig {\n"
                + "        minSdk = rootProject.ext.has('x') ? 1 : 26\n"
                + "        versionName = \"${ver}-${System.getenv('CI_TAG') ?: 'local'}\"\n"
                + "        if (project.hasProperty('release')) {\n"
                + "            versionCode = 100\n"
                + "        } else if (kotlinFree) {\n"
                + "            versionCode = 200\n"
                + "        } else {\n"
                + "            versionCode = 300\n"
                + "        }\n"
                + "    }\n"
                + "}\n"
                + "dependencies {\n"
                + "    implementation \"com.squareup.okhttp3:okhttp:${okhttp}\"\n"
                + "    implementation(\"androidx.appcompat:appcompat:$ver\")\n"
                + "    implementation 'a:b:1', 'c:d:2'\n"
                + "}\n";
        BuildSdConfig c = BuildSdParser.parseString(script);
        assertEquals(35, c.compileSdk);
        assertEquals(26, c.minSdk);
        assertEquals(200, c.versionCode);
        assertEquals("1.7.0-local", c.versionName);
        assertEquals(4, c.dependencies.size());
        assertEquals("4.12.0", c.dependencies.get(0).version);
        assertEquals("1.7.0", c.dependencies.get(1).version);
        assertEquals("d", c.dependencies.get(3).artifact);
    }

    @Test
    public void unknownConditionsAreSkippedNotGuessed() throws Exception {
        String script = "android {\n    defaultConfig {\n        minSdk 21\n"
                + "        if (someCustomFunction()) {\n            minSdk 30\n        }\n    }\n}\n";
        BuildSdConfig c = BuildSdParser.parseString(script);
        assertEquals(21, c.minSdk);
    }

    @Test
    public void dependencyNotationsVariantsAndIgnoredConfigurations() throws Exception {
        String script = "buildscript {\n    dependencies {\n        classpath 'com.android.tools.build:gradle:8.9.1'\n    }\n}\n"
                + "dependencies {\n"
                + "    implementation group: 'com.google.code.gson', name: 'gson', version: '2.11.0'\n"
                + "    implementation(name: 'local-lib', ext: 'aar')\n"
                + "    debugImplementation 'com.squareup.leakcanary:leakcanary-android:2.14'\n"
                + "    releaseCompileOnly 'org.jetbrains:annotations:24.0.0'\n"
                + "    implementation files('libs/a.jar', 'libs/b.jar')\n"
                + "    implementation(\"x.y:z:1.0\") {\n        exclude group: 'q'\n    }\n"
                + "    implementation project(':core')\n"
                + "    testImplementation 'junit:junit:4.13.2'\n"
                + "    androidTestImplementation 'androidx.test:core:1.5.0'\n"
                + "    annotationProcessor 'com.github.bumptech.glide:compiler:4.16.0'\n"
                + "}\n";
        BuildSdConfig c = BuildSdParser.parseString(script);
        assertEquals(4, c.dependencies.size());
        assertEquals("gson", c.dependencies.get(0).artifact);
        assertEquals("debug", c.dependencies.get(1).variant);
        assertEquals("z", c.dependencies.get(3).artifact);
        assertEquals(3, c.localFiles.size());   // local-lib.aar + 2 jars
        assertEquals("libs/local-lib.aar", c.localFiles.get(0).path);

        BuildSdConfig debug = c.forVariant(false);
        BuildSdConfig release = c.forVariant(true);
        assertEquals(3, debug.dependencies.size());
        assertEquals(3, release.dependencies.size());
        boolean debugHasLeak = false, releaseHasLeak = false;
        for (BuildSdParser.DependencySpec d : debug.dependencies) if (d.artifact.equals("leakcanary-android")) debugHasLeak = true;
        for (BuildSdParser.DependencySpec d : release.dependencies) if (d.artifact.equals("leakcanary-android")) releaseHasLeak = true;
        assertTrue(debugHasLeak);
        assertFalse(releaseHasLeak);

        StringBuilder wsb = new StringBuilder();
        for (BuildSdParser.ParseWarning w : c.warnings) wsb.append(w.message).append('\n');
        String warnings = wsb.toString();
        assertTrue(warnings, warnings.contains("project(:core)"));
        assertTrue(warnings, warnings.contains("annotationProcessor"));
    }

    @Test
    public void buildConfigFieldValueIsTheJavaExpressionAndBuildTypeScoped() throws Exception {
        String script = "android {\n    defaultConfig {\n"
                + "        buildConfigField \"String\", \"API_HOST\", \"\\\"https://api.example.com\\\"\"\n"
                + "        buildConfigField 'int', 'RETRIES', '3'\n"
                + "    }\n    buildTypes {\n"
                + "        debug { buildConfigField 'int', 'RETRIES', '9' }\n"
                + "        release { minifyEnabled true }\n    }\n}\n";
        BuildSdConfig c = BuildSdParser.parseString(script);
        assertEquals(3, c.buildConfigFields.size());
        assertEquals("\"https://api.example.com\"", c.buildConfigFields.get(0).value);
        BuildSdConfig dbg = c.forVariant(false);
        BuildSdConfig rel = c.forVariant(true);
        String dbgRetries = null, relRetries = null;
        for (BuildSdParser.BuildConfigFieldSpec f : dbg.buildConfigFields) if (f.name.equals("RETRIES")) dbgRetries = f.value;
        for (BuildSdParser.BuildConfigFieldSpec f : rel.buildConfigFields) if (f.name.equals("RETRIES")) relRetries = f.value;
        assertEquals("9", dbgRetries);
        assertEquals("3", relRetries);
    }

    @Test
    public void kotlinDslSyntax() throws Exception {
        String script = "plugins {\n    id(\"com.android.application\")\n}\n"
                + "android {\n"
                + "    namespace = \"com.demo.kts\"\n"
                + "    compileSdk = 35\n"
                + "    defaultConfig {\n"
                + "        applicationId = \"com.demo.kts\"\n"
                + "        minSdk = 24\n"
                + "        targetSdk = 35\n"
                + "        versionCode = (project.findProperty(\"vc\") as String?)?.toInt() ?: 5\n"
                + "    }\n"
                + "    buildTypes {\n"
                + "        release {\n"
                + "            isMinifyEnabled = true\n"
                + "            proguardFiles(getDefaultProguardFile(\"proguard-android-optimize.txt\"), \"proguard-rules.pro\")\n"
                + "        }\n"
                + "        getByName(\"debug\") {\n"
                + "            applicationIdSuffix = \".dbg\"\n"
                + "        }\n"
                + "    }\n"
                + "    compileOptions {\n"
                + "        sourceCompatibility = JavaVersion.VERSION_17\n"
                + "        targetCompatibility = JavaVersion.VERSION_17\n"
                + "    }\n"
                + "}\n"
                + "dependencies {\n"
                + "    implementation(\"androidx.core:core:1.16.0\")\n"
                + "    implementation(fileTree(mapOf(\"dir\" to \"libs\", \"include\" to listOf(\"*.jar\"))))\n"
                + "}\n";
        BuildSdConfig c = BuildSdParser.parseString(script);
        assertEquals("com.demo.kts", c.applicationId);
        assertEquals(5, c.versionCode);
        assertTrue(c.releaseMinifyEnabled);
        assertEquals(".dbg", c.debugApplicationIdSuffix);
        assertEquals("17", c.javaVersion);
        assertEquals(1, c.dependencies.size());
        assertEquals(1, c.localFiles.size());
        assertEquals("libs", c.localFiles.get(0).path);
        assertTrue(c.proguardFiles.contains("proguard-rules.pro"));
    }

    @Test
    public void versionCatalogAliasesResolve() throws Exception {
        File root = tmp.newFolder("catalog");
        write(root, "gradle/libs.versions.toml", "[versions]\ncore = \"1.16.0\"\nagp = \"8.9.1\"\n"
                + "[libraries]\nandroidx-core = { group = \"androidx.core\", name = \"core\", version.ref = \"core\" }\n"
                + "material = \"com.google.android.material:material:1.12.0\"\n"
                + "okhttp = { module = \"com.squareup.okhttp3:okhttp\", version = \"4.12.0\" }\n"
                + "[bundles]\nnet = [\"okhttp\"]\n");
        write(root, "build.gradle", "android {\n    namespace 'x'\n}\ndependencies {\n"
                + "    implementation libs.androidx.core\n"
                + "    implementation(libs.material)\n"
                + "    implementation libs.bundles.net\n"
                + "    implementation libs.does.not.exist\n"
                + "}\n");
        BuildSdConfig c = BuildSdParser.parseProjectConfig(root);
        assertEquals(3, c.dependencies.size());
        assertEquals("1.16.0", c.dependencies.get(0).version);
        assertEquals("material", c.dependencies.get(1).artifact);
        assertEquals("okhttp", c.dependencies.get(2).artifact);
        assertEquals(1, c.warnings.size());
    }

    @Test
    public void repositoriesAllForms() throws Exception {
        String script = "repositories {\n    google()\n    mavenCentral()\n"
                + "    maven { url 'https://a.example/repo' }\n"
                + "    maven { url = uri(\"https://b.example/repo\") }\n"
                + "    maven(\"https://c.example/repo\")\n"
                + "    maven { setUrl('https://d.example/repo') }\n"
                + "    maven url: 'https://e.example/repo'\n"
                + "    maven { url 'https://a.example/repo' }\n"
                + "}\n";
        BuildSdConfig c = BuildSdParser.parseString(script);
        assertEquals(5, c.repositories.size());
        assertEquals("https://e.example/repo", c.repositories.get(4));
    }

    // ---------------------------------------------------------------------------------------
    // build.sd stays strict
    // ---------------------------------------------------------------------------------------

    @Test
    public void buildSdStillWarnsAboutTypos() throws Exception {
        File root = tmp.newFolder("sd");
        write(root, "build.sd", "compileSdk = 36\nminSdk = 24\nminSdkk = 26\nversionNam \"x\"\nfoo bar baz\n");
        BuildSdConfig c = BuildSdParser.parseProjectConfig(root);
        assertEquals(36, c.compileSdk);
        assertEquals(3, c.warnings.size());
        assertFalse(c.extras.gradleDialect);
    }

    @Test
    public void quickBuildSdFlatSyntax() throws Exception {
        BuildSdConfig c = BuildSdParser.parseString("# comment\nminSdk 21\ntargetSdk = 33;\n"
                + "versionName '3.0'\njavaVersion = 11\ndependencies {\n    implementation \"a:b:1.0\"\n}\n");
        assertEquals(21, c.minSdk);
        assertEquals(33, c.targetSdk);
        assertEquals("3.0", c.versionName);
        assertEquals("11", c.javaVersion);
        assertEquals(1, c.dependencies.size());
        assertTrue(c.warnings.toString(), c.warnings.isEmpty());
    }

    // ---------------------------------------------------------------------------------------
    // Dependency editing on a real Gradle file
    // ---------------------------------------------------------------------------------------

    @Test
    public void addAndRemoveDependencyOnlyTouchesModuleDependenciesBlock() throws Exception {
        File f = write(tmp.getRoot(), "build.gradle",
                "buildscript {\n    dependencies {\n        classpath 'com.android.tools.build:gradle:8.9.1'\n    }\n}\n"
                + "android {\n    namespace 'x'\n}\n"
                + "dependencies {\n"
                + "    implementation('x.y:z:1.0') {\n        exclude group: 'q'\n    }\n"
                + "    implementation 'com.squareup.okhttp3:okhttp:4.11.0'\n"
                + "    testImplementation 'junit:junit:4.13.2'\n"
                + "}\n");
        BuildSdParser.addOrUpdateDependency(f, "implementation", "com.squareup.okhttp3:okhttp:4.12.0");
        BuildSdParser.addOrUpdateDependency(f, "implementation", "androidx.core:core:1.16.0");
        String text = read(f);
        assertTrue(text, text.contains("classpath 'com.android.tools.build:gradle:8.9.1'"));
        assertFalse(text, text.contains("okhttp:4.11.0"));
        assertTrue(text, text.contains("okhttp:4.12.0"));
        assertTrue(text, text.contains("androidx.core:core:1.16.0"));
        BuildSdConfig c = BuildSdParser.parse(f);
        assertEquals(3, c.dependencies.size());

        assertTrue(BuildSdParser.removeDependency(f, "androidx.core:core:1.16.0"));
        assertFalse(BuildSdParser.removeDependency(f, "not.there:lib:1"));
        assertEquals(2, BuildSdParser.parse(f).dependencies.size());
        assertTrue(read(f).contains("classpath"));
    }

    @Test
    public void garbageInputNeverThrows() throws Exception {
        String[] junk = {"{{{{", "}}}}", "android { defaultConfig { minSdk ", "def x = [1,2,\n", "'unterminated",
                "if (", "dependencies { implementation }", "a ? b : c", "versionCode Integer.parseInt(", "\u0000\u0001"};
        for (String j : junk) {
            BuildSdConfig c = BuildSdParser.parseString(j);
            assertTrue(c.minSdk > 0);
        }
        assertNull(null);
    }
}
