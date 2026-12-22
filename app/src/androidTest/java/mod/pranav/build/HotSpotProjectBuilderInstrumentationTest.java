package mod.pranav.build;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import dalvik.system.DexFile;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import a.a.a.ProjectBuilder;
import a.a.a.yq;
import mod.hey.studios.project.proguard.ProguardHandler;
import mod.jbk.build.BuiltInLibraries;
import pro.sketchware.utility.FileUtil;

@RunWith(AndroidJUnit4.class)
public final class HotSpotProjectBuilderInstrumentationTest {
    private static final String TAG = "HotSpotProjectBuilderTest";

    @Test
    public void projectBuilderCompilesSameProjectWithArtAndHotSpot() throws Exception {
        assertTrue("This test requires the CI-only bundled runtime build",
                pro.sketchware.BuildConfig.HOTSPOT_RUNTIME_PACKAGED);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String projectId = "hotspot_ci_" + UUID.randomUUID().toString().replace("-", "");
        File projectDirectory = new File(FileUtil.getExternalStorageDir(),
                ".sketchware/mysc/" + projectId);
        File classesDirectory = new File(projectDirectory, "bin/classes");
        File dexDirectory = new File(projectDirectory, "bin/dex");
        File mappingFile = new File(projectDirectory, "bin/mapping.txt");
        String dexValidation = "not_checked";
        ProjectBuilder builder = null;
        try {
            assertTrue("Could not create integration project directory",
                    classesDirectory.mkdirs());
            extractProgramClasses(context, classesDirectory);
            HashMap<String, Object> metadata = createMetadata(projectId);
            yq project = new yq(context, projectDirectory.getAbsolutePath(), metadata);
            projectDirectory.mkdirs();
            new File(project.binDirectoryPath).mkdirs();
            new File(project.proguardAaptRules).getParentFile().mkdirs();
            writeText(new File(project.proguardAaptRules), "-keep class bench.C000000 { *; }\n");

            BuiltInLibraries.extractCompileAssets();
            builder = new ProjectBuilder(context, project);
            builder.buildBuiltInLibraryInformation();
            ProguardHandler settings = new ProguardHandler(projectId);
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
            dexValidation = "passed";
            Log.i(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=PASSED backend=embedded_hotspot"
                    + " artClasses=" + artDexClasses.size()
                    + " hotspotClasses=" + hotspotDexClasses.size()
                    + " childPid=" + hotspotDiagnostics.getProcessPid()
                    + " hotspotHeapBytes=" + hotspotDiagnostics.getHeapMaxBytes()
                    + " mappingBytes=" + mappingFile.length()
                    + " dexValidation=" + dexValidation);
        } finally {
            if (builder != null) builder.cancelR8Compilation();
            deleteRecursively(projectDirectory);
            deleteRecursively(new File(FileUtil.getExternalStorageDir(),
                    ".sketchware/data/" + projectId));
            if (!"passed".equals(dexValidation)) {
                Log.e(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=FAILED dexValidation="
                        + dexValidation);
            }
        }
    }

    private static HashMap<String, Object> createMetadata(String projectId) {
        HashMap<String, Object> metadata = new HashMap<>();
        metadata.put("sc_id", projectId);
        metadata.put("my_sc_pkg_name", "pro.sketchware.test.hotspot");
        metadata.put("my_ws_name", "HotSpot CI integration");
        metadata.put("my_app_name", "HotSpot CI integration");
        metadata.put("sc_ver_code", "1");
        metadata.put("sc_ver_name", "1.0");
        return metadata;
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
            try (DexFile dex = new DexFile(dexFile)) {
                Enumeration<String> entries = dex.entries();
                while (entries.hasMoreElements()) classes.add(entries.nextElement());
            }
        }
        return classes;
    }

    private static void writeText(File file, String text) throws Exception {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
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