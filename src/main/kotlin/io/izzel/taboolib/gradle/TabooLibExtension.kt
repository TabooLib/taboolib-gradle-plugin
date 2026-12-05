package io.izzel.taboolib.gradle

import org.gradle.api.provider.*
import org.gradle.api.tasks.Nested

abstract class TabooLibExtension {
    abstract val subproject: Property<Boolean>
    abstract val rootPackage: Property<String>
    abstract val classifier: Property<String>
    abstract val generateDescriptor: Property<Boolean>
    abstract val target: Property<Target>
    abstract val mainClass: Property<String>
    abstract val relocations: MapProperty<String, String>
    abstract val exclusions: ListProperty<String>
    @get:Nested abstract val version: Versions
    @get:Nested abstract val env: Environment
    @get:Nested abstract val description: Description

    fun light() = target.set(Target.LIGHT)
    fun bukkit() = target.set(Target.BUKKIT)
    fun bungee() = target.set(Target.BUNGEE)
    fun velocity() = target.set(Target.VELOCITY)
    fun afyBroker() = target.set(Target.AFYBROKER)
    fun application(main: String) { target.set(Target.APPLICATION); mainClass.set(main) }
    fun version(configure: Versions.() -> Unit) = version.configure()
    fun env(configure: Environment.() -> Unit) = env.configure()
    fun description(configure: Description.() -> Unit) = description.configure()
    fun relocate(from: String, to: String) = relocations.put(from, to)
    fun exclude(vararg patterns: String) = exclusions.addAll(*patterns)
}

abstract class Versions {
    abstract val taboolib: Property<String>
    abstract val kotlin: Property<String>
    abstract val coroutines: Property<String>
    abstract val skipKotlin: Property<Boolean>
    abstract val skipKotlinRelocate: Property<Boolean>
    @Deprecated("6.5 never relocates taboolib.* into the plugin, so this switch has no effect; setting it to true fails the build. Use subproject = true to publish an unprocessed library")
    abstract val skipTabooLibRelocate: Property<Boolean>
    abstract val skipVersionFile: Property<Boolean>
    abstract val skipPlatformFile: Property<Boolean>
}

abstract class Environment {
    abstract val modules: ListProperty<String>
    abstract val forceDownloadInDev: Property<Boolean>
    abstract val disableWhenPrimitiveLoaderError: Property<Boolean>
    abstract val disableOnSkippedVersion: Property<Boolean>
    abstract val disableOnUnsupportedVersion: Property<Boolean>
    @Deprecated("The 6.5 shared runtime loads one framework for the whole server; setting this to true fails the build")
    abstract val enableIsolatedClassloader: Property<Boolean>
    @Deprecated("The 6.5 shared runtime has a single dependency loader, so this switch has no effect")
    abstract val enableLegacyDependencyResolver: Property<Boolean>
    abstract val debug: Property<Boolean>
    abstract val repoCentral: Property<String>
    abstract val repoTabooLib: Property<String>
    abstract val fileLibs: Property<String>
    abstract val fileAssets: Property<String>
    fun install(vararg names: Any) {
        for (name in names) when (name) {
            is String -> modules.add(name)
            is Array<*> -> name.forEach { require(it is String); modules.add(it) }
            else -> error("Expected module name or module group, got $name")
        }
    }
}

abstract class Description {
    abstract val name: Property<String>
    abstract val desc: Property<String>
    abstract val website: Property<String>
    abstract val bukkitApi: Property<String>
    abstract val load: Property<String>
    abstract val prefix: Property<String>
    abstract val authors: ListProperty<String>
    abstract val depends: ListProperty<String>
    abstract val softDepends: ListProperty<String>
    fun name(value: String) = name.set(value)
    fun desc(value: String) = desc.set(value)
    fun bukkitApi(value: String) = bukkitApi.set(value)
    fun load(value: String) = load.set(value)
    fun prefix(value: String) = prefix.set(value)
    fun contributors(configure: Contributors.() -> Unit) = Contributors(authors).configure()
    internal val declarations = mutableListOf<PluginDependency>()
    fun dependencies(configure: Dependencies.() -> Unit) = Dependencies(declarations).configure()
    fun links(configure: Links.() -> Unit) = Links(website).configure()
    fun contributors(vararg names: String) = authors.addAll(*names)
    fun depend(vararg ids: String) = depends.addAll(*ids)
    fun softDepend(vararg ids: String) = softDepends.addAll(*ids)
}

class Contributors internal constructor(private val authors: ListProperty<String>) {
    fun name(name: String) = authors.add(name)
}

class Dependencies internal constructor(private val declarations: MutableList<PluginDependency>) {
    fun name(id: String) = PluginDependency(id).also(declarations::add)
}

class PluginDependency internal constructor(internal val id: String) {
    internal val qualifiedId get() = platform?.let { "$it:$id" } ?: id
    internal var optional = false
    internal var loadBefore = false
    internal var platform: String? = null
    fun optional(value: Boolean) = apply { optional = value }
    fun loadbefore(value: Boolean) = apply { loadBefore = value }
    fun with(value: String) = apply { platform = value }
}

class Links internal constructor(private val website: Property<String>) {
    fun name(key: String) = Link(key, website)
    class Link internal constructor(private val key: String, private val website: Property<String>) {
        fun url(value: String) { if (key == "homepage") website.set(value) }
    }
}
