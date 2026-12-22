package mod.pranav.build;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.Until;

import dalvik.system.DexFile;

import org.junit.Test;
import org.junit.Assume;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import a.a.a.ProjectBuilder;
import a.a.a.yq;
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
        ProjectBuilder builder = null;
        File installApk = null;
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        try {
            HashMap<String, Object> metadata = createMetadata(projectId, appPackage);
            yq project = new yq(context, projectDirectory.getAbsolutePath(), metadata);
            project.c(context);
            project.e();
            project.projectSettings.setValue(ProjectSettings.SETTING_MINIMUM_SDK_VERSION, "26");
            project.projectSettings.setValue(ProjectSettings.SETTING_TARGET_SDK_VERSION, "35");
            project.N.isDebugBuild = true;
            extractProgramClasses(InstrumentationRegistry.getInstrumentation().getContext(),
                    classesDirectory);
            writeText(new File(project.androidManifestPath), manifest(appPackage));
            writeText(new File(project.resDirectoryPath + "/values/strings.xml"),
                    "<resources><string name=\"integration_label\">HotSpot integration"
                            + "</string></resources>\n");
            writeText(new File(project.javaFilesPath + "/" + appPackage.replace('.', '/')
                    + "/MainActivity.java"), mainActivity(appPackage));
            File customRules = new File(project.proguardFilePath);
            customRules.getParentFile().mkdirs();
            writeText(customRules, "-keep class " + appPackage
                    + ".MainActivity { *; }\n-keep class bench.C000000 { *; }\n");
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
            installApk = new File(downloadsDirectory, projectId + ".apk");
            installAndLaunch(context, appPackage, new File(project.finalToInstallApkPath),
                    installApk, device);

            settings.setR8Backend(R8BackendFactory.EMBEDDED_HOTSPOT);
            builder.runR8();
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

            builder.getDexFilesReady();
            builder.buildApk();
            builder.signDebugApk();
            installAndLaunch(context, appPackage, new File(project.finalToInstallApkPath),
                    installApk, device);
            dexValidation = "passed";
            Log.i(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=PASSED backend=embedded_hotspot"
                    + " artApkInstalledAndLaunched=true hotspotApkInstalledAndLaunched=true"
                    + " artClasses=" + artDexClasses.size()
                    + " hotspotClasses=" + hotspotDexClasses.size()
                    + " childPid=" + hotspotDiagnostics.getProcessPid()
                    + " hotspotHeapBytes=" + hotspotDiagnostics.getHeapMaxBytes()
                    + " mappingBytes=" + mappingFile.length()
                    + " dexValidation=" + dexValidation);
        } finally {
            if (builder != null) builder.cancelR8Compilation();
            if (installApk != null) installApk.delete();
            try {
                runShell("pm uninstall " + appPackage);
            } catch (Exception error) {
                Log.w(TAG, "Could not uninstall the test-generated application", error);
            }
            deleteRecursively(projectDirectory);
            deleteRecursively(new File(FileUtil.getExternalStorageDir(),
                    ".sketchware/data/" + projectId));
            if (!"passed".equals(dexValidation)) {
                Log.e(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=FAILED dexValidation="
                        + dexValidation);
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
                + "import android.widget.TextView;\n"
                + "public final class MainActivity extends Activity {\n"
                + "  @Override public void onCreate(Bundle state) {\n"
                + "    super.onCreate(state);\n"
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

    private static void writeText(File file, String text) throws Exception {
        file.getParentFile().mkdirs();
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
    }

    private static void installAndLaunch(Context context, String packageName, File generatedApk,
            File installApk, UiDevice device) throws Exception {
        assertTrue("ProjectBuilder produced an empty or missing APK: " + generatedApk,
                generatedApk.isFile() && generatedApk.length() > 0);
        try (FileInputStream input = new FileInputStream(generatedApk);
                FileOutputStream output = new FileOutputStream(installApk)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
        assertTrue("Could not stage generated APK for package installation",
                installApk.isFile() && installApk.length() > 0);
        runShell("am force-stop " + packageName);
        String installOutput = runShell("pm install -r -t -g '"
                + installApk.getAbsolutePath() + "' 2>&1");
        assertTrue("Generated Sketchware APK did not install: " + installOutput,
                installOutput.contains("Success"));
        Intent launchIntent = context.getPackageManager().getLaunchIntentForPackage(packageName);
        assertNotNull("Generated APK has no launchable Activity", launchIntent);
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(launchIntent);
        assertTrue("Generated APK Activity did not show its success marker",
                device.wait(Until.hasObject(By.text("HOTSPOT_PROJECT_APK_OK")),
                        TimeUnit.SECONDS.toMillis(20)));
    }

    private static String runShell(String command) throws Exception {
        try (ParcelFileDescriptor descriptor = InstrumentationRegistry.getInstrumentation()
                .getUiAutomation().executeShellCommand(command);
                FileInputStream input = new FileInputStream(descriptor.getFileDescriptor());
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toString(StandardCharsets.UTF_8.name());
        }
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