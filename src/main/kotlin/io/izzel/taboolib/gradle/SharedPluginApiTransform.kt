package io.izzel.taboolib.gradle

import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.net.URLClassLoader
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * Lets a build compile against another 6.5 plugin's final JAR: shared dependencies are mapped back from
 * `taboolib.deps.*` to their original packages so Kotlin sees its own types again, and the boot shell is dropped.
 * The consuming plugin's own packaging relocates them forward again, so the references match at runtime.
 */
@CacheableTransform
abstract class SharedPluginApiTransform : TransformAction<SharedPluginApiTransform.Parameters> {
    interface Parameters : TransformParameters {
        @get:Classpath val framework: ConfigurableFileCollection
    }

    @get:InputArtifact @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val input: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val file = input.get().asFile
        val pkg = if (file.isFile) sharedPluginPackage(file) else null
        if (pkg == null) {
            outputs.file(input)
            return
        }
        val boot = pkg.replace('.', '/') + "/boot/"
        val output = outputs.file(file.nameWithoutExtension + "-shared-api.jar")
        URLClassLoader(parameters.framework.files.map { it.toURI().toURL() }.toTypedArray(), javaClass.classLoader).use { loader ->
            val modules = loader.loadClass("taboolib.loader.ModuleLoader")
            val base = modules.getField("DEPS_PACKAGE_SLASH").get(null) as String + "/"
            @Suppress("UNCHECKED_CAST")
            val shared = modules.getField("DEPS_RELOCATION_MAP").get(null) as Map<String, String>
            // Aliases such as taboolib/library/reflex/ share a target with their canonical package; map back to the canonical one.
            val inverse = shared.filter { (from, to) -> to == base + from }.entries.associate { (from, to) -> to to from }
            val remapper = loader.loadClass("taboolib.loader.relocate.PackageRemapper")
                .getMethod("forDeps", Map::class.java).invoke(null, inverse) as Remapper
            JarFile(file).use { jar ->
                JarOutputStream(output.outputStream()).use { out ->
                    for (entry in jar.entries()) {
                        val path = entry.name
                        val bare = path.replace(Regex("^META-INF/versions/\\d+/"), "")
                        if (entry.isDirectory || path.matches(Regex("META-INF/[^/]+[.](SF|RSA|DSA)", RegexOption.IGNORE_CASE))) continue
                        if (bare.startsWith(boot) && '/' !in bare.removePrefix(boot)) continue
                        val bytes = jar.getInputStream(entry).use { it.readBytes() }
                        out.putNextEntry(JarEntry(path))
                        if (path.endsWith(".class")) {
                            val writer = ClassWriter(0)
                            ClassReader(bytes).accept(ClassRemapper(writer, remapper), 0)
                            out.write(writer.toByteArray())
                        } else {
                            out.write(bytes)
                        }
                        out.closeEntry()
                    }
                }
            }
        }
    }

    private fun sharedPluginPackage(file: java.io.File): String? = JarFile(file).use { jar ->
        val entry = jar.getJarEntry("META-INF/taboolib/manifest.properties") ?: return null
        val manifest = Properties().apply { jar.getInputStream(entry).use { load(it) } }
        manifest.getProperty("plugin-package")?.takeIf { manifest.getProperty("runtime-mode") == "shared" }
    }
}
