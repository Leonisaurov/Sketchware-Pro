package mod.pranav.build;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import dalvik.system.DexFile;

import org.junit.Test;
import org.junit.Assume;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import a.a.a.ProjectBuilder;
import a.a.a.yq;
import mod.hey.studios.build.BuildSettings;
import mod.hey.studios.project.proguard.ProguardHandler;
import mod.jbk.build.BuiltInLibraries;
import mod.jbk.util.LogUtil;
import mod.hey.studios.project.ProjectSettings;
import pro.sketchware.utility.FileUtil;

@RunWith(AndroidJUnit4.class)
public final class HotSpotProjectBuilderInstrumentationTest {
    private static final String TAG = "HotSpotProjectBuilderTest";

    @Test
    public void projectBuilderCompilesSameProjectWithArtAndHotSpot() throws Exception {
        Assume.assumeTrue("HotSpot integration runs only in the runtime-enabled CI variant",
                pro.sketchware.BuildConfig.HOTSPOT_RUNTIME_PACKAGED);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String projectId = "hotspot_ci_" + UUID.randomUUID().toString().replace("-", "");
        File projectDirectory = new File(context.getFilesDir(), "hotspot-projects/" + projectId);
        File classesDirectory = new File(projectDirectory, "bin/classes");
        File dexDirectory = new File(projectDirectory, "bin/dex");
        File mappingFile = new File(projectDirectory, "bin/mapping.txt");
        String appPackage = "pro.sketchware.test.hotspot" + projectId.substring("hotspot_ci_".length());
        String dexValidation = "not_checked";
        boolean cacheEnabled = pro.sketchware.BuildConfig.HOTSPOT_RESULT_CACHE_ENABLED;
        String cacheValidation = cacheEnabled ? "pending" : "opt_out";
        ProjectBuilder builder = null;
        File artApk = null;
        File hotspotApk = null;
        File mainActivitySourceFile = null;
        File cacheDependencyJar = null;
        String mainActivitySource = null;
        String projectProguardRules = null;
        long hotspotColdMs = -1;
        long cacheHitMs = -1;
        long dependencyMissMs = -1;
        long ruleMissMs = -1;
        long sourceMissMs = -1;
        try {
            HashMap<String, Object> metadata = createMetadata(projectId, appPackage);
            yq project = new yq(context, projectDirectory.getAbsolutePath(), metadata);
            project.c(context);
            project.e();
            project.projectSettings.setValue(ProjectSettings.SETTING_MINIMUM_SDK_VERSION, "26");
            project.projectSettings.setValue(ProjectSettings.SETTING_TARGET_SDK_VERSION, "35");
            project.N.isDebugBuild = true;
            ProguardHandler projectProguard = new ProguardHandler(projectId);
            projectProguardRules = "-keep class " + appPackage + ".MainActivity { *; }\n"
                    + "-keep class bench.C000000 { *; }\n";
            writeText(new File(projectProguard.getCustomProguardRules()), projectProguardRules);
            writeText(new File(project.androidManifestPath), manifest(appPackage));
            writeText(new File(project.resDirectoryPath + "/values/strings.xml"),
                    "<resources><string name=\"integration_label\">HotSpot integration"
                            + "</string></resources>\n");
            mainActivitySourceFile = new File(project.javaFilesPath + "/"
                    + appPackage.replace('.', '/') + "/MainActivity.java");
            mainActivitySource = mainActivity(appPackage);
            writeText(mainActivitySourceFile, mainActivitySource);
            File resourceOutputDirectory = new File(project.resourcesApkPath).getParentFile();
            assertTrue("ProjectBuilder resource output directory is not writable: "
                    + resourceOutputDirectory, resourceOutputDirectory.isDirectory()
                    && resourceOutputDirectory.canWrite());
            Log.i(TAG, "ProjectBuilder test root=" + projectDirectory
                    + " resourceOutput=" + project.resourcesApkPath
                    + " writable=" + resourceOutputDirectory.canWrite());

            BuiltInLibraries.extractCompileAssets();
            File androidJar = new File(BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH,
                    "android.jar");
            assertTrue("Sketchware did not extract its compile platform android.jar: " + androidJar,
                    androidJar.isFile() && androidJar.length() > 0);
            builder = new ProjectBuilder(context, project);
            LogUtil.setLogToLogcatToo(true);
            builder.buildBuiltInLibraryInformation();
            builder.maybeExtractAapt2();
            builder.compileResources();
            builder.compileJavaCode();
            extractProgramClasses(InstrumentationRegistry.getInstrumentation().getContext(),
                    classesDirectory);
            ProguardHandler settings = builder.proguard;
            settings.setProguardEnabled(true);
            settings.setR8Enabled(true);
            settings.setShrinkEnabled(true);
            settings.setObfuscateEnabled(true);
            settings.setOptimizeEnabled(false);

            settings.setR8Backend(R8BackendFactory.ORIGINAL_ART);
            builder.runR8();
            BuildDiagnostics artDiagnostics = builder.getLastR8Diagnostics();
            assertNotNull("ProjectBuilder did not retain ART diagnostics", artDiagnostics);
            assertEquals(artDiagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                    artDiagnostics.getCategory());
            Set<String> artDexClasses = readDexClasses(dexDirectory);
            assertTrue("ART produced no DEX classes", !artDexClasses.isEmpty());
            assertTrue("ART mapping is empty or missing",
                    mappingFile.isFile() && mappingFile.length() > 0);
            builder.getDexFilesReady();
            builder.buildApk();
            builder.signDebugApk();
            File downloadsDirectory = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            assertTrue("Emulator Downloads directory is not writable",
                    downloadsDirectory.isDirectory() || downloadsDirectory.mkdirs());
            artApk = new File(downloadsDirectory, projectId + "-art.apk");
            hotspotApk = new File(downloadsDirectory, projectId + "-hotspot.apk");
            stageGeneratedApk(new File(project.finalToInstallApkPath), artApk);

            if (cacheEnabled) {
                cacheDependencyJar = new File(projectDirectory,
                        "cache-fixtures/dependency.jar");
                writeCacheDependencyJar(cacheDependencyJar, "dependency-v1");
                builder.build_settings.setValue(BuildSettings.SETTING_CLASSPATH,
                        cacheDependencyJar.getAbsolutePath());
            }
            settings.setR8Backend(R8BackendFactory.EMBEDDED_HOTSPOT);
            long hotspotColdStarted = SystemClock.elapsedRealtime();
            builder.runR8();
            hotspotColdMs = SystemClock.elapsedRealtime() - hotspotColdStarted;
            BuildDiagnostics hotspotDiagnostics = builder.getLastR8Diagnostics();
            assertNotNull("ProjectBuilder did not retain HotSpot diagnostics", hotspotDiagnostics);
            assertEquals(hotspotDiagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                    hotspotDiagnostics.getCategory());
            assertEquals("ProjectBuilder did not report the HotSpot compiler phase",
                    "hotspot-r8", hotspotDiagnostics.getPhase());
            assertTrue("HotSpot R8 was not launched in a child process",
                    hotspotDiagnostics.getProcessPid() > 0
                            && hotspotDiagnostics.getProcessPid() != android.os.Process.myPid());
            Set<String> hotspotDexClasses = readDexClasses(dexDirectory);
            assertTrue("HotSpot produced no DEX classes", !hotspotDexClasses.isEmpty());
            assertTrue("HotSpot mapping is empty or missing",
                    mappingFile.isFile() && mappingFile.length() > 0);
            assertEquals("ART and HotSpot produced different DEX class sets",
                    artDexClasses, hotspotDexClasses);
            assertTrue("Expected kept entry point is absent from HotSpot DEX",
                    hotspotDexClasses.contains("bench.C000000"));
            assertTrue("Generated Activity is absent from HotSpot DEX",
                    hotspotDexClasses.contains(appPackage + ".MainActivity"));

            if (cacheEnabled) {
                String originalDexFingerprint = dexFingerprint(dexDirectory);
                String originalMappingFingerprint = sha256(mappingFile);
                File[] originalDexFiles = dexDirectory.listFiles(file -> file.isFile()
                        && file.getName().matches("classes[0-9]*\\.dex"));
                assertNotNull("Could not enumerate DEX files before cache-hit verification",
                        originalDexFiles);
                for (File dexFile : originalDexFiles) {
                    assertTrue("Could not remove DEX file before cache-hit verification",
                            dexFile.delete());
                }
                assertTrue("Could not remove mapping before cache-hit verification",
                        mappingFile.delete());

                long cacheHitStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                cacheHitMs = SystemClock.elapsedRealtime() - cacheHitStarted;
                BuildDiagnostics cacheHitDiagnostics = builder.getLastR8Diagnostics();
                assertNotNull("ProjectBuilder did not retain cache-hit diagnostics",
                        cacheHitDiagnostics);
                assertEquals(cacheHitDiagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                        cacheHitDiagnostics.getCategory());
                assertEquals("ProjectBuilder did not report the R8 cache hit",
                        "hotspot-r8-cache", cacheHitDiagnostics.getPhase());
                assertEquals("Cache hit changed the DEX files", originalDexFingerprint,
                        dexFingerprint(dexDirectory));
                assertEquals("Cache hit changed the mapping", originalMappingFingerprint,
                        sha256(mappingFile));

                writeCacheDependencyJar(cacheDependencyJar, "dependency-v2");
                long dependencyMissStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                dependencyMissMs = SystemClock.elapsedRealtime() - dependencyMissStarted;
                assertHotSpotCacheMiss(builder, "dependency change");

                writeText(new File(projectProguard.getCustomProguardRules()),
                        projectProguardRules + "-dontnote bench.**\n");
                long ruleMissStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                ruleMissMs = SystemClock.elapsedRealtime() - ruleMissStarted;
                assertHotSpotCacheMiss(builder, "rule change");

                String revisedSource = mainActivitySource.replace(
                        "public final class MainActivity extends Activity {",
                        "public final class MainActivity extends Activity {\n"
                                + "  public static final String CACHE_SOURCE_REVISION = \"source-v2\";");
                assertNotEquals("Source fixture did not change", mainActivitySource,
                        revisedSource);
                writeText(mainActivitySourceFile, revisedSource);
                builder.compileJavaCode();
                extractProgramClasses(InstrumentationRegistry.getInstrumentation().getContext(),
                        classesDirectory);
                long sourceMissStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                sourceMissMs = SystemClock.elapsedRealtime() - sourceMissStarted;
                assertHotSpotCacheMiss(builder, "source change");
                assertNotEquals("Source change reused stale DEX files", originalDexFingerprint,
                        dexFingerprint(dexDirectory));

                cacheValidation = "passed";
                Log.i(TAG, "HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED coldMs=" + hotspotColdMs
                        + " hitMs=" + cacheHitMs + " dependencyMissMs=" + dependencyMissMs
                        + " ruleMissMs=" + ruleMissMs + " sourceMissMs=" + sourceMissMs
                        + " dexSha256=" + dexFingerprint(dexDirectory)
                        + " mappingSha256=" + sha256(mappingFile));
            }

            builder.getDexFilesReady();
            builder.buildApk();
            builder.signDebugApk();
            stageGeneratedApk(new File(project.finalToInstallApkPath), hotspotApk);
            dexValidation = "passed";
            Log.i(TAG, "HOTSPOT_PROJECT_BUILDER_APKS package=" + appPackage
                    + " art=" + artApk.getAbsolutePath()
                    + " hotspot=" + hotspotApk.getAbsolutePath());
            Log.i(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=PASSED backend=embedded_hotspot"
                    + " artApkPackaged=true hotspotApkPackaged=true"
                    + " artClasses=" + artDexClasses.size()
                    + " hotspotClasses=" + hotspotDexClasses.size()
                    + " childPid=" + hotspotDiagnostics.getProcessPid()
                    + " hotspotHeapBytes=" + hotspotDiagnostics.getHeapMaxBytes()
                    + " mappingBytes=" + mappingFile.length()
                    + " dexValidation=" + dexValidation
                    + " cacheValidation=" + cacheValidation);
        } finally {
            if (builder != null) builder.cancelR8Compilation();
            if (!"passed".equals(dexValidation)) {
                if (artApk != null) artApk.delete();
                if (hotspotApk != null) hotspotApk.delete();
            }
            deleteRecursively(projectDirectory);
            deleteRecursively(new File(FileUtil.getExternalStorageDir(),
                    ".sketchware/data/" + projectId));
            if (!"passed".equals(dexValidation)) {
                Log.e(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=FAILED dexValidation="
                        + dexValidation + " cacheValidation=" + cacheValidation);
            }
        }
    }

    private static HashMap<String, Object> createMetadata(String projectId, String packageName) {
        HashMap<String, Object> metadata = new HashMap<>();
        metadata.put("sc_id", projectId);
        metadata.put("my_sc_pkg_name", packageName);
        metadata.put("my_ws_name", "HotSpot CI integration");
        metadata.put("my_app_name", "HotSpot CI integration");
        metadata.put("sc_ver_code", "1");
        metadata.put("sc_ver_name", "1.0");
        return metadata;
    }

    private static String manifest(String packageName) {
        return "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" "
                + "package=\"" + packageName + "\">"
                + "<application android:label=\"HotSpot CI\" android:debuggable=\"true\">"
                + "<activity android:name=\".MainActivity\" android:exported=\"true\">"
                + "<intent-filter><action android:name=\"android.intent.action.MAIN\"/>"
                + "<category android:name=\"android.intent.category.LAUNCHER\"/>"
                + "</intent-filter></activity></application></manifest>";
    }

    private static String mainActivity(String packageName) {
        return "package " + packageName + ";\n"
                + "import android.app.Activity;\n"
                + "import android.os.Bundle;\n"
                + "import android.util.Log;\n"
                + "import android.widget.TextView;\n"
                + "public final class MainActivity extends Activity {\n"
                + "  @Override public void onCreate(Bundle state) {\n"
                + "    super.onCreate(state);\n"
                + "    Log.i(\"SketchwareProjectBuilderSample\", \"HOTSPOT_PROJECT_APK_OK\");\n"
                + "    TextView marker = new TextView(this);\n"
                + "    marker.setText(\"HOTSPOT_PROJECT_APK_OK\");\n"
                + "    setContentView(marker);\n"
                + "  }\n"
                + "}\n";
    }

    private static void extractProgramClasses(Context context, File destination)
            throws Exception {
        try (InputStream asset = context.getAssets().open("hotspot-test-fixtures/program.jar");
                ZipInputStream jar = new ZipInputStream(asset)) {
            ZipEntry entry;
            while ((entry = jar.getNextEntry()) != null) {
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
                File output = new File(destination, entry.getName());
                if (!output.getCanonicalPath().startsWith(destination.getCanonicalPath()
                        + File.separator)) {
                    throw new IllegalStateException("Fixture entry escaped the test project");
                }
                output.getParentFile().mkdirs();
                try (FileOutputStream file = new FileOutputStream(output)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = jar.read(buffer)) != -1) file.write(buffer, 0, read);
                }
            }
        }
    }

    private static Set<String> readDexClasses(File directory) throws Exception {
        File[] dexFiles = directory.listFiles(file -> file.isFile()
                && file.getName().matches("classes[0-9]*\\.dex"));
        assertNotNull("R8 DEX output directory is missing", dexFiles);
        Set<String> classes = new TreeSet<>();
        for (File dexFile : dexFiles) {
            DexFile dex = new DexFile(dexFile);
            try {
                Enumeration<String> entries = dex.entries();
                while (entries.hasMoreElements()) classes.add(entries.nextElement());
            } finally {
                dex.close();
            }
        }
        return classes;
    }

    private static void assertHotSpotCacheMiss(ProjectBuilder builder, String changedInput) {
        BuildDiagnostics diagnostics = builder.getLastR8Diagnostics();
        assertNotNull("ProjectBuilder did not retain diagnostics after " + changedInput,
                diagnostics);
        assertEquals(diagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                diagnostics.getCategory());
        assertEquals("Cache reused a result after " + changedInput,
                "hotspot-r8", diagnostics.getPhase());
        assertTrue("HotSpot R8 was not relaunched after " + changedInput,
                diagnostics.getProcessPid() > 0);
    }

    private static void writeCacheDependencyJar(File file, String revision) throws Exception {
        file.getParentFile().mkdirs();
        try (FileOutputStream stream = new FileOutputStream(file);
                ZipOutputStream jar = new ZipOutputStream(stream)) {
            ZipEntry entry = new ZipEntry("META-INF/cache-fixture.txt");
            entry.setTime(0);
            jar.putNextEntry(entry);
            jar.write(revision.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }

    private static String dexFingerprint(File directory) throws Exception {
        File[] dexFiles = directory.listFiles(file -> file.isFile()
                && file.getName().matches("classes[0-9]*\\.dex"));
        assertNotNull("R8 DEX output directory is missing", dexFiles);
        assertTrue("R8 produced no DEX files", dexFiles.length > 0);
        java.util.Arrays.sort(dexFiles,
                (left, right) -> left.getName().compareTo(right.getName()));
        StringBuilder fingerprint = new StringBuilder();
        for (File dexFile : dexFiles) {
            fingerprint.append(dexFile.getName()).append(':').append(sha256(dexFile)).append(';');
        }
        return fingerprint.toString();
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) {
            int unsigned = value & 0xff;
            hex.append(Character.forDigit(unsigned >>> 4, 16));
            hex.append(Character.forDigit(unsigned & 0xf, 16));
        }
        return hex.toString();
    }

    private static void writeText(File file, String text) throws Exception {
        file.getParentFile().mkdirs();
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
    }

    private static void stageGeneratedApk(File generatedApk, File stagedApk) throws Exception {
        assertTrue("ProjectBuilder produced an empty or missing APK: " + generatedApk,
                generatedApk.isFile() && generatedApk.length() > 0);
        try (FileInputStream input = new FileInputStream(generatedApk);
                FileOutputStream output = new FileOutputStream(stagedApk)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
        assertTrue("Could not stage generated APK for package installation",
                stagedApk.isFile() && stagedApk.length() > 0);
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not delete test-owned file " + file);
        }
    }
}