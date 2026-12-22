package pro.sketchware.hotspotdiagnostic;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

final class HotSpotRuntimeInstaller {
    private static final String ASSET_ROOT = "hotspot/";
    private final Context context;
    private final mod.pranav.hotspot.HotSpotRuntimeInstaller sharedInstaller;

    HotSpotRuntimeInstaller(Context context) {
        this.context = context.getApplicationContext();
        sharedInstaller = new mod.pranav.hotspot.HotSpotRuntimeInstaller(this.context);
    }

    mod.pranav.hotspot.HotSpotRuntimeInstaller.RuntimeFiles prepare() throws IOException {
        return sharedInstaller.prepare();
    }

    File copyProgramFixture(mod.pranav.hotspot.HotSpotRuntimeInstaller.RuntimeFiles runtime,
            int classCount) throws IOException {
        File source = new File(runtime.workspace, "fixtures/program-" + classCount + ".jar");
        if (source.isFile()) return source;
        String assetPath = ASSET_ROOT + "fixtures/program-" + classCount + ".jar";
        return copyAssetIfMissing(assetPath, source, null);
    }

    File copyLibraryFixture(mod.pranav.hotspot.HotSpotRuntimeInstaller.RuntimeFiles runtime)
            throws IOException {
        return copyAssetIfMissing(ASSET_ROOT + "fixtures/library.jar",
                new File(new File(runtime.workspace, "fixtures"), "library.jar"), null);
    }

    private File copyAssetIfMissing(String asset, File destination, String expectedSha)
            throws IOException {
        File parent = destination.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create HotSpot fixture directory");
        }
        if (!destination.isFile()) {
            File partial = new File(destination.getParentFile(), destination.getName() + ".part");
            try (InputStream input = context.getAssets().open(asset);
                    FileOutputStream output = new FileOutputStream(partial)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            }
            if (!partial.renameTo(destination)) {
                partial.delete();
                throw new IOException("Could not publish HotSpot fixture " + destination);
            }
        }
        return destination;
    }
}