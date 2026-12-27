package mod.pranav.build

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipFile

object JarBuilder {
    private const val COPY_BUFFER_SIZE = 64 * 1024

    fun generateJar(classes: File): Int {
        var classFileCount = 0
        val copyBuffer = ByteArray(COPY_BUFFER_SIZE)
        JarOutputStream(FileOutputStream(File(classes.parent, "classes.jar"))).use { out ->
            val manifestEntry = JarEntry("META-INF/MANIFEST.MF")
            manifestEntry.time = 0L
            out.putNextEntry(manifestEntry)
            buildManifest().write(out)
            out.closeEntry()

            val files = classes.listFiles()
            if (files != null) {
                for (clazz in files.sortedBy { it.name }) {
                    classFileCount += add(classes.path, clazz, out, copyBuffer)
                }
            }
        }
        return classFileCount
    }

    fun countClassEntries(jarFile: File): Int {
        return ZipFile(jarFile).use { jar ->
            var classFileCount = 0
            val entries = jar.entries()
            while (entries.hasMoreElements()) {
                if (entries.nextElement().name.endsWith(".class")) classFileCount++
            }
            classFileCount
        }
    }

    private fun buildManifest(): Manifest {
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        return manifest
    }

    private fun add(parentPath: String, source: File, target: JarOutputStream,
            copyBuffer: ByteArray): Int {
        var name = source.path.substring(parentPath.length + 1)
        if (source.isDirectory) {
            if (name.isNotEmpty()) {
                if (!name.endsWith("/")) name += "/"

                // Add the Entry
                val entry = JarEntry(name)
                entry.time = 0L
                target.putNextEntry(entry)
                target.closeEntry()
            }
            var classFileCount = 0
            for (nestedFile in source.listFiles()!!.sortedBy { it.name }) {
                classFileCount += add(parentPath, nestedFile, target, copyBuffer)
            }
            return classFileCount
        }
        val entry = JarEntry(name)
        entry.time = 0L
        target.putNextEntry(entry)
        var classFileAdded = false
        try {
            FileInputStream(source).use { input ->
                while (true) {
                    val count = input.read(copyBuffer)
                    if (count == -1) break
                    target.write(copyBuffer, 0, count)
                }
            }
            classFileAdded = name.endsWith(".class")
        } catch (e: IOException) {
            e.printStackTrace()
        }
        target.closeEntry()
        return if (classFileAdded) 1 else 0
    }
}
