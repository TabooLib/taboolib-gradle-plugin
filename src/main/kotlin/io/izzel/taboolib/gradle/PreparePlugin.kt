package io.izzel.taboolib.gradle

import com.google.gson.Gson
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.tabooproject.reflex.index.ClassIndex
import org.tabooproject.reflex.index.ClassIndexWriter
import java.io.File
import java.net.URLClassLoader
import java.util.ArrayDeque
import java.util.jar.JarFile

@CacheableTask
abstract class PreparePlugin : DefaultTask() {
    @get:Input abstract val platforms: ListProperty<Target>
    @get:Input abstract val pluginId: Property<String>
    @get:Input abstract val pluginVersion: Property<String>
    @get:Input abstract val pluginPackage: Property<String>
    @get:Input abstract val frameworkVersion: Property<String>
    @get:Input abstract val kotlinVersion: Property<String>
    @get:Input abstract val coroutinesVersion: Property<String>
    @get:Input abstract val modules: ListProperty<String>
    @get:Input abstract val generateDescriptor: Property<Boolean>
    @get:Input abstract val details: MapProperty<String, String>
    @get:Input abstract val environment: MapProperty<String, String>
    @get:Input abstract val loadBefore: ListProperty<String>
    @get:Input abstract val authors: ListProperty<String>
    @get:Input abstract val depends: ListProperty<String>
    @get:Input abstract val softDepends: ListProperty<String>
    @get:Input abstract val relocations: MapProperty<String, String>
    @get:Input abstract val exclusions: ListProperty<String>
    @get:Input abstract val skipKotlinRelocate: Property<Boolean>
    @get:Input abstract val skipVersionFile: Property<Boolean>
    @get:Classpath abstract val projectLibraries: ConfigurableFileCollection
    @get:Classpath abstract val libraries: ConfigurableFileCollection
    @get:Classpath abstract val entries: ConfigurableFileCollection
    @get:Classpath abstract val framework: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val classDirs: ConfigurableFileCollection
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun prepare() {
        val targets = platforms.get()
        val light = targets == listOf(Target.LIGHT)
        val id = pluginId.get()
        val pkg = pluginPackage.get()
        val version = pluginVersion.get()
        require(id.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*"))) { "Invalid plugin ID: $id" }
        require(pkg.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*"))) { "Invalid plugin package: $pkg" }
        val velocityId = id.lowercase()
        if (Target.VELOCITY in targets) require(velocityId.matches(Regex("[a-z][a-z0-9_-]{0,63}"))) { "Invalid Velocity ID: $id" }
        val installed = (targets.mapNotNull { it.module } + modules.get()).distinct()
        require(installed.all { it.matches(Regex("[a-z0-9-]+")) }) { "Invalid module name: $installed" }
        val root = output.get().asFile
        root.deleteRecursively()
        root.mkdirs()
        fun write(path: String, bytes: ByteArray) {
            val dest = root.resolve(path)
            require(!dest.exists()) { "Conflicting generated entry: $path" }
            dest.parentFile.mkdirs()
            dest.writeBytes(bytes)
        }
        val boot = pkg.replace('.', '/') + "/boot/"
        // Use the selected framework's own shared-dependency mapping, not a second copy in the plugin.
        URLClassLoader(framework.files.map { it.toURI().toURL() }.toTypedArray(), javaClass.classLoader).use { loader ->
            val factory = loader.loadClass("taboolib.loader.relocate.PackageRemapper")
            val deps = factory.getMethod("forDeps").invoke(null) as Remapper
            val rules = relocations.get().map { (from, to) ->
                require(from.isNotBlank() && to.isNotBlank()) { "Empty relocation prefix" }
                (from.replace('.', '/').trimEnd('/') + "/") to (to.replace('.', '/').trimEnd('/') + "/")
            }.sortedByDescending { it.first.length }
            val entryNames = entries.files.flatMap { file ->
                JarFile(file).use { jar -> jar.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.map { it.removeSuffix(".class") }.toList() }
            }.toSet()
            fun mapperOf(deps: Remapper) = object : Remapper(Opcodes.ASM9) {
                override fun map(name: String): String = when {
                    name in entryNames -> boot + name.substringAfterLast('/')
                    else -> rules.firstOrNull { name.startsWith(it.first) }?.let { (from, to) -> to + name.removePrefix(from) } ?: deps.map(name)
                }
                override fun mapValue(value: Any?): Any? = when (value) {
                    "@plugin_id@" -> velocityId
                    "@plugin_name@" -> id
                    "@plugin_version@" -> version
                    is String -> deps.mapValue(value)
                    else -> super.mapValue(value)
                }
            }
            val mapper = mapperOf(deps)
            // Boot and platform classes copied from the framework always follow the shared runtime; only plugin code keeps kotlin.*.
            val pluginMapper = if (!skipKotlinRelocate.get()) mapper else {
                @Suppress("UNCHECKED_CAST")
                val shared = loader.loadClass("taboolib.loader.ModuleLoader").getField("DEPS_RELOCATION_MAP").get(null) as Map<String, String>
                val kept = shared.filterKeys { !it.startsWith("kotlin/") && !it.startsWith("kotlinx/coroutines/") }
                mapperOf(factory.getMethod("forDeps", Map::class.java).invoke(null, kept) as Remapper)
            }
            val indexWriter = ClassIndexWriter(
                filter = { entry -> isIndexablePluginClass(entry) },
                extraNoiseAnnotationPrefixes = EXTRA_NOISE_ANNOTATION_PREFIXES,
                extraNoiseSuperTypePrefixes = EXTRA_NOISE_SUPER_TYPE_PREFIXES,
            )
            val proxies = nmsProxyClasses()
            val proxyIndex = sortedSetOf<String>()
            val contextHolder = "${boot}PluginContextHolder"
            write("$contextHolder.class", generateContextHolderClass(contextHolder))
            /** Returns the rewritten class and, for @NMSProxy classes stored as resources, its resource path. */
            fun transform(
                bytes: ByteArray,
                minJavaVersion: Int = 0,
                remapper: Remapper = pluginMapper,
                foldContext: Boolean = true,
            ): Pair<ByteArray, String?>? {
                val reader = ClassReader(bytes)
                if (exclusions.get().any { reader.className.startsWith(it) }) return null
                val writer = ClassWriter(0)
                val target: ClassVisitor = if (foldContext) ContextLookupFolderVisitor(writer, contextHolder) else writer
                reader.accept(ClassRemapper(target, remapper), 0)
                val outBytes = writer.toByteArray()
                val mapped = remapper.map(reader.className)
                val resource = if (minJavaVersion == 0 && reader.className in proxies) "$NMS_PROXY_PREFIX$mapped.bin" else null
                write(resource ?: if (minJavaVersion > 0) "META-INF/versions/$minJavaVersion/$mapped.class" else "$mapped.class", outBytes)
                if (resource != null) proxyIndex.add(mapped.replace('/', '.'))
                return outBytes to resource
            }
            if (!light) {
                var hasBoot = false
                val found = mutableSetOf<String>()
                for (file in entries.files) JarFile(file).use { jar ->
                    for (entry in jar.entries()) {
                        if (!entry.name.endsWith(".class")) continue
                        val name = entry.name.removeSuffix(".class")
                        if (name == "taboolib/boot/Launcher") hasBoot = true
                        found.add(name)
                        jar.getInputStream(entry).use { transform(it.readBytes(), remapper = mapper, foldContext = false) }
                    }
                }
                require(hasBoot && targets.all { "taboolib/platform/${it.entry}" in found }) { "Incomplete 6.5 boot or platform artifacts: $targets" }
            }
            for (file in classDirs.files) {
                val norm = file.path.replace('\\', '/')
                if (norm.contains(NMS_PROXY_PREFIX) && norm.endsWith(".bin")) {
                    val rel = norm.substring(norm.indexOf(NMS_PROXY_PREFIX))
                    indexWriter.addClass(file.readBytes(), 0, rel)
                } else {
                    transform(file.readBytes())?.let { (bytes, resource) -> indexWriter.addClass(bytes, 0, resource) }
                }
            }
            fun includeJar(library: File, isProjectModule: Boolean) {
                val externalCandidates = if (isProjectModule) null else ArrayList<ClassIndex.Entry>()
                JarFile(library).use { jar ->
                    val isMr = jar.manifest?.mainAttributes?.getValue("Multi-Release")?.equals("true", ignoreCase = true) == true
                    for (entry in jar.entries()) {
                        val path = entry.name
                        if (entry.isDirectory || path.equals("META-INF/MANIFEST.MF", true) ||
                            path.matches(Regex("META-INF/[^/]+[.](SF|RSA|DSA)", RegexOption.IGNORE_CASE)) || exclusions.get().any(path::startsWith)) continue
                        require(path.split('/').none { it == ".." } && !path.contains('\\') && !path.startsWith('/')) { "Invalid JAR entry: $path" }
                        val bytes = jar.getInputStream(entry).use { it.readBytes() }
                        if (path.endsWith(".class")) {
                            val mrVer = ClassIndexWriter.extractMultiReleaseVersion(path)
                            if (mrVer > 0 && !isMr) continue
                            val (outBytes, resource) = transform(bytes, minJavaVersion = mrVer) ?: continue
                            if (isProjectModule) {
                                indexWriter.addClass(outBytes, mrVer, resource)
                            } else {
                                ClassIndexWriter.inspectClass(outBytes, mrVer, resource, EXTRA_NOISE_ANNOTATION_PREFIXES, EXTRA_NOISE_SUPER_TYPE_PREFIXES)
                                    ?.takeIf(::isIndexablePluginClass)
                                    ?.let { externalCandidates!!.add(it) }
                            }
                        } else {
                            write(path, bytes)
                            if (path.startsWith(NMS_PROXY_PREFIX) && path.endsWith(".bin")) {
                                if (isProjectModule) {
                                    indexWriter.addClass(bytes, 0, path)
                                } else {
                                    ClassIndexWriter.inspectClass(bytes, 0, path, EXTRA_NOISE_ANNOTATION_PREFIXES, EXTRA_NOISE_SUPER_TYPE_PREFIXES)
                                        ?.takeIf(::isIndexablePluginClass)
                                        ?.let { externalCandidates!!.add(it) }
                                }
                            }
                        }
                    }
                }
                if (externalCandidates != null && externalCandidates.isNotEmpty()) {
                    indexExternalLibraryEntries(externalCandidates, indexWriter)
                }
            }
            for (library in projectLibraries.files) includeJar(library, isProjectModule = true)
            for (library in libraries.files) includeJar(library, isProjectModule = false)
            if (proxyIndex.isNotEmpty()) {
                write("${NMS_PROXY_PREFIX}index", proxyIndex.joinToString("\n", postfix = "\n").toByteArray())
                logger.lifecycle("Packaged {} NMSProxy classes", proxyIndex.size)
            }
            write("META-INF/taboolib/index", indexWriter.toByteArray())
        }
        fun properties(path: String, data: Map<String, String>) {
            // Properties.store adds a timestamp; emit sorted, escaped values for reproducible archives.
            val text = data.toSortedMap().entries.joinToString("\n", postfix = "\n") { (key, value) ->
                val escaped = value.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n").replace(" ", "\\ ")
                "$key=$escaped"
            }
            write("META-INF/taboolib/$path.properties", text.toByteArray())
        }
        val fields = details.get()
        fun List<String>.forPlatform(target: Target) = filter { ':' !in it || it.substringBefore(':').equals(target.name, true) }.map { it.substringAfter(':') }.distinct()
        val taboolibBuild = framework.files.firstNotNullOfOrNull { file ->
            JarFile(file).use { jar ->
                jar.manifest?.mainAttributes?.getValue("TabooLib-Build")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            }
        }
        val metadata = mutableMapOf("runtime-mode" to "shared", "series" to "6.5", "version" to frameworkVersion.get(),
            "kotlin" to kotlinVersion.get(), "kotlin-coroutines" to coroutinesVersion.get(), "plugin-id" to id,
            "plugin-package" to pkg, "modules" to installed.joinToString(","))
        if (taboolibBuild != null) {
            metadata["build"] = taboolibBuild.toString()
        }
        if (light) {
            val hard = depends.get().forPlatform(Target.LIGHT)
            val soft = softDepends.get().forPlatform(Target.LIGHT) - hard.toSet()
            metadata["plugin-version"] = version
            fields["description"]?.let { metadata["plugin-description"] = it }
            metadata["plugin-depends"] = hard.joinToString(",")
            metadata["plugin-soft-depends"] = soft.joinToString(",")
        }
        if (!skipVersionFile.get()) {
            properties("manifest", metadata)
            if (environment.get().isNotEmpty()) properties("env", environment.get())
        }
        if (!generateDescriptor.get()) return
        for (platform in targets) {
            val hard = depends.get().forPlatform(platform)
            val soft = softDepends.get().forPlatform(platform) - hard.toSet()
            val descriptor = platform.descriptor ?: continue
            val main = "$pkg.boot.${platform.entry}"
            val body = linkedMapOf<String, Any>("name" to id, "version" to version, "main" to main)
            fields["description"]?.let { body["description"] = it }
            val contributors = authors.get()
            when (platform) {
                Target.VELOCITY -> {
                    body["id"] = velocityId
                    fields["website"]?.let { body["url"] = it }
                    body["authors"] = contributors
                    body["dependencies"] = (hard + soft).map { mapOf("id" to it.lowercase(), "optional" to (it in soft)) }
                }
                Target.BUKKIT -> {
                    body.putAll(fields)
                    body["folia-supported"] = true
                    if (loadBefore.get().isNotEmpty()) body["loadbefore"] = loadBefore.get().forPlatform(platform)
                    body["authors"] = contributors
                    body["depend"] = hard
                    body["softdepend"] = soft
                }
                else -> {
                    if (contributors.isNotEmpty()) body["author"] = contributors.joinToString()
                    body["depends"] = hard
                    body["softDepends"] = soft
                }
            }
            val gson = Gson()
            val text = if (platform == Target.VELOCITY) gson.toJson(body) else
                body.entries.joinToString("\n", postfix = "\n") { (key, value) -> "$key: ${gson.toJson(value)}" }
            write(descriptor, text.toByteArray())
        }
    }

    /**
     * Plugin classes annotated with @NMSProxy, plus their nested classes; the runtime translates them per server version
     * from `META-INF/taboolib/nms-proxy/`, so they must not be packaged as ordinary classes.
     */
    private fun nmsProxyClasses(): Set<String> {
        val marked = HashSet<String>()
        val available = HashSet<String>()
        fun inspect(bytes: ByteArray) {
            val reader = ClassReader(bytes)
            val name = reader.className
            if (exclusions.get().any(name::startsWith)) return
            available.add(name)
            reader.accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    if (descriptor == NMS_PROXY_ANNOTATION) marked.add(name)
                    return null
                }
            }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        classDirs.files.filter { it.extension == "class" }.forEach { inspect(it.readBytes()) }
        for (library in projectLibraries.files + libraries.files) JarFile(library).use { jar ->
            for (entry in jar.entries()) {
                if (entry.name.endsWith(".class") && !entry.name.startsWith("META-INF/")) jar.getInputStream(entry).use { inspect(it.readBytes()) }
            }
        }
        return available.filterTo(HashSet()) { name ->
            generateSequence(name) { it.substringBeforeLast('$', "").ifEmpty { null } }.any { it in marked }
        }
    }

    private fun isIndexablePluginClass(entry: ClassIndex.Entry): Boolean {
        if (!entry.hasMetadata()) return false
        val className = entry.className
        val lastDollar = className.lastIndexOf('$')
        if (lastDollar != -1 && lastDollar < className.length - 1 && className.substring(lastDollar + 1).all(Char::isDigit)) {
            return false
        }
        if (".library." in className || ".libs." in className) return false
        if (className.startsWith("taboolib.boot.") || ".boot.common." in className || ".boot.platform." in className) return false
        val bootIdx = className.indexOf(".boot.")
        if (bootIdx >= 0) {
            val simple = className.substring(bootIdx + 6).substringBefore('$')
            if (simple in BOOT_SHELL_SIMPLE_NAMES) return false
        }
        return true
    }

    /**
     * 外部三方依赖仅收录涉及 `taboolib.*` 生态的种子类及其包内传递子类（如 `ink.ptms:um` 中的 `@Awake`/`@SubscribeEvent`），
     * 彻底隔离 Guava/Jackson/FastUUID 等纯第三方库，避免灌爆 `META-INF/taboolib/index`。
     */
    private fun indexExternalLibraryEntries(candidates: List<ClassIndex.Entry>, writer: ClassIndexWriter) {
        val seeds = LinkedHashSet<String>()
        for (entry in candidates) {
            if (hasTabooLibMetadata(entry)) {
                seeds.add(entry.className)
            }
        }
        if (seeds.isEmpty()) return
        val children = HashMap<String, MutableList<String>>()
        for (entry in candidates) {
            entry.superName?.let { children.getOrPut(it) { ArrayList() }.add(entry.className) }
            for (itf in entry.interfaces) {
                children.getOrPut(itf) { ArrayList() }.add(entry.className)
            }
        }
        val selected = LinkedHashSet<String>(seeds)
        val queue = ArrayDeque<String>(seeds)
        while (queue.isNotEmpty()) {
            val cur = queue.poll()
            for (child in children[cur].orEmpty()) {
                if (selected.add(child)) {
                    queue.add(child)
                }
            }
        }
        for (entry in candidates) {
            if (entry.className in selected) {
                writer.addEntry(entry)
            }
        }
    }

    private fun hasTabooLibMetadata(entry: ClassIndex.Entry): Boolean {
        if (!entry.resourcePath.isNullOrEmpty()) return true
        if (entry.superName?.startsWith("taboolib.") == true) return true
        if (entry.interfaces.any { it.startsWith("taboolib.") }) return true
        if (entry.classAnnotations.any { it.startsWith("taboolib.") }) return true
        if (entry.fieldAnnotations.any { it.startsWith("taboolib.") }) return true
        if (entry.methodAnnotations.any { it.startsWith("taboolib.") }) return true
        return false
    }

    companion object {
        private const val NMS_PROXY_PREFIX = "META-INF/taboolib/nms-proxy/"
        private const val NMS_PROXY_ANNOTATION = "Ltaboolib/module/nms/NMSProxy;"
        private val EXTRA_NOISE_ANNOTATION_PREFIXES = setOf("taboolib.deps.kotlin.")
        private val EXTRA_NOISE_SUPER_TYPE_PREFIXES = setOf(
            "taboolib.deps.kotlin.jvm.internal.",
            "taboolib.deps.kotlin.coroutines.jvm.internal.",
        )
        private val BOOT_SHELL_SIMPLE_NAMES = setOf(
            "BukkitPlugin", "BungeePlugin", "VelocityPlugin", "AfyBrokerPlugin", "App", "AppEnv",
            "Launcher", "ClassLoaderBridge", "ClassLoaderRegistry", "ClassLoaderRouter",
            "Environment", "MavenRepository", "PluginManifest",
        )
    }
}
