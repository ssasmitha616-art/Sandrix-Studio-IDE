package com.example.sandrix;

import com.example.sandrix.config.BuildSdParser;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class GradleBuildParserTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void parsesAndroidGradleConfigurationDependenciesAndLocalFiles() throws Exception {
        String gradle = "plugins { id 'com.android.application' }\n"
                + "android {\n"
                + " namespace = 'org.example.app'\n"
                + " compileSdk = 35\n"
                + " defaultConfig {\n  applicationId 'org.example.app'\n  minSdk 23\n  targetSdk 35\n  versionCode 4\n  versionName '1.4'\n  multiDexEnabled true\n }\n"
                + " compileOptions {\n  sourceCompatibility JavaVersion.VERSION_17\n  targetCompatibility JavaVersion.VERSION_17\n }\n"
                + " buildTypes {\n  release {\n   minifyEnabled true\n   shrinkResources true\n   proguardFiles 'rules.pro'\n  }\n }\n}\n"
                + "repositories { google(); mavenCentral(); maven { url 'https://repo.example.test/maven' } }\n"
                + "dependencies {\n  implementation 'com.example:library:1.2.3'\n  api(\"org.example:api:2.0\")\n  compileOnly files('libs/compile.jar')\n  implementation fileTree(dir: 'libs', include: ['*.jar'])\n}\n";
        File gradleFile = tmp.newFile("build.gradle");
        try (FileOutputStream out = new FileOutputStream(gradleFile)) {
            out.write(gradle.getBytes(StandardCharsets.UTF_8));
        }

        BuildSdParser.BuildSdConfig config = BuildSdParser.parse(gradleFile);
        assertEquals(35, config.compileSdk);
        assertEquals(23, config.minSdk);
        assertEquals(35, config.targetSdk);
        assertEquals(4, config.versionCode);
        assertEquals("1.4", config.versionName);
        assertEquals("org.example.app", config.namespace);
        assertEquals("org.example.app", config.applicationId);
        assertEquals("17", config.javaVersion);
        assertTrue(config.releaseMinifyEnabled);
        assertTrue(config.releaseShrinkResources);
        assertEquals(2, config.dependencies.size());
        assertEquals(2, config.localFiles.size());
        assertTrue(config.repositories.contains("https://repo.example.test/maven"));
        assertTrue(config.warnings.isEmpty());
    }

    @Test
    public void prefersAndroidAppModuleGradleOverRootPluginFile() throws Exception {
        File root = tmp.newFolder("multi_module");
        write(new File(root, "build.gradle"), "plugins { id 'com.android.application' version '8.0.0' apply false }\n");
        File app = new File(root, "app");
        assertTrue(app.mkdirs());
        write(new File(app, "build.gradle"), "android {\n namespace 'org.self.host'\n compileSdk 36\n defaultConfig {\n  minSdk 24\n  targetSdk 34\n }\n}\n");
        File manifest = new File(app, "src/main/AndroidManifest.xml");
        assertTrue(manifest.getParentFile().mkdirs());
        write(manifest, "<manifest package='org.self.host' />");

        BuildSdParser.BuildSdConfig config = BuildSdParser.parseProjectConfig(root);
        assertEquals("org.self.host", config.namespace);
        assertEquals(36, config.compileSdk);
        assertEquals(24, config.minSdk);
        assertEquals(34, config.targetSdk);
    }

    private static void write(File file, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
