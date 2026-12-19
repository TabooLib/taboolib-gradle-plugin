package io.izzel.taboolib.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import org.gradle.api.attributes.Attribute
import org.gradle.api.plugins.JavaPlugin
import org.gradle.jvm.tasks.Jar
import org.gradle.kotlin.dsl.*

enum class Target(val module: String?, val entry: String?, val descriptor: String?) {
    BUKKIT("platform-bukkit", "BukkitPlugin", "plugin.yml"),
    BUNGEE("platform-bungee", "BungeePlugin", "bungee.yml"),
    VELOCITY("platform-velocity", "VelocityPlugin", "velocity-plugin.json"),
    AFYBROKER("platform-afybroker", "AfyBrokerPlugin", "broker.yml"),
    APPLICATION("platform-application", "App", null),
    LIGHT(null, null, null);

    val entryModule: String? get() = module?.let { "$it-entry" }
}

class TabooLibPlugin : Plugin<Project> {
    @Suppress("DEPRECATION")
    override fun apply(project: Project) = with(project) {
        pluginManager.apply(JavaPlugin::class.java)
        val spec = extensions.create<TabooLibExtension>("taboolib")
        spec.subproject.convention(false)
        val targets = provider {
            spec.target.orNull?.let { listOf(it) } ?: Target.values().filter { it.module in spec.env.modules.get() }.ifEmpty { listOf(Target.BUKKIT) }
        }
        spec.rootPackage.convention(provider { project.group.toString() })
        spec.version.taboolib.convention(providers.gradleProperty("taboolibVersion"))
        spec.description.name.convention(name)
        spec.version.kotlin.convention("1.8.22")
        spec.version.coroutines.convention("1.7.3")
        spec.env.modules.convention(emptyList())
        spec.generateDescriptor.convention(spec.version.skipPlatformFile.orElse(false).map { !it })
        spec.description.bukkitApi.convention("1.13")
        repositories.maven { url = uri("https://repo.tabooproject.org/repository/releases/") }

        val included = configurations.create("include") { isCanBeConsumed = false }
        val taboo = configurations.create("taboo") { isCanBeConsumed = false }
        included.extendsFrom(taboo)
        configurations.named("implementation") { extendsFrom(included) }
        val tools = configurations.create("taboolibPackaging") {
            isCanBeConsumed = false
            isTransitive = false
            defaultDependencies {
                val version = spec.version.taboolib.get()
                require(version.startsWith("6.5.")) { "Expected a TabooLib 6.5 version, got $version" }
                add(project.dependencies.create("io.izzel.taboolib:common-core:$version"))
            }
        }
        val shells = configurations.create("taboolibEntries") {
            isCanBeConsumed = false
            isTransitive = false
            defaultDependencies {
                val entries = targets.get().mapNotNull { it.entryModule }
                val artifacts = if (entries.isEmpty() || spec.subproject.get()) entries else entries + "boot"
                artifacts.forEach { add(project.dependencies.create("io.izzel.taboolib:$it:${spec.version.taboolib.get()}")) }
            }
        }
        configurations.named("compileOnly") {
            extendsFrom(tools, shells)
            withDependencies {
                val version = spec.version.taboolib.get()
                (listOf("common-platform-api", "common-util", "common-legacy-api", "common-reflex") + targets.get().mapNotNull { it.module } + spec.env.modules.get()).distinct().forEach {
                    add(project.dependencies.create("io.izzel.taboolib:$it:$version"))
                }
            }
        }
        val sharedApi = Attribute.of("io.izzel.taboolib.shared-plugin-api", Boolean::class.javaObjectType)
        dependencies.attributesSchema.attribute(sharedApi)
        dependencies.artifactTypes.getByName(ArtifactTypeDefinition.JAR_TYPE).attributes.attribute(sharedApi, false)
        dependencies.registerTransform(SharedPluginApiTransform::class.java) {
            from.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE).attribute(sharedApi, false)
            to.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE).attribute(sharedApi, true)
            parameters.framework.from(tools)
        }
        // Compilation and tests see other 6.5 plugins with their original Kotlin packages; packaging (include/taboo) does not.
        extensions.getByType<org.gradle.api.tasks.SourceSetContainer>().all {
            for (name in listOf(compileClasspathConfigurationName, runtimeClasspathConfigurationName)) {
                configurations.named(name) { attributes.attribute(sharedApi, true) }
            }
        }
        val jarTask = tasks.named<Jar>("jar")
        val prepare = tasks.register<PreparePlugin>("prepareTabooLibPlugin") {
            require(!spec.env.enableIsolatedClassloader.getOrElse(false)) {
                "enableIsolatedClassloader=true conflicts with the 6.5 shared runtime, which loads one framework for the whole server; remove it"
            }
            require(!spec.version.skipTabooLibRelocate.getOrElse(false)) {
                "skipTabooLibRelocate=true has no effect in 6.5, which never relocates taboolib.* into the plugin; remove it, or use subproject=true for an unprocessed library"
            }
            if (spec.env.enableLegacyDependencyResolver.getOrElse(false)) {
                logger.warn("enableLegacyDependencyResolver=true has no effect in 6.5, whose shared runtime has a single dependency loader; remove it")
            }
            skipKotlinRelocate.set(spec.version.skipKotlinRelocate.orElse(false))
            skipVersionFile.set(spec.version.skipVersionFile.orElse(false))
            platforms.set(targets)
            frameworkVersion.set(spec.version.taboolib)
            kotlinVersion.set(spec.version.skipKotlin.orElse(false).flatMap { if (it) provider { "null" } else spec.version.kotlin })
            coroutinesVersion.set(spec.version.coroutines)
            pluginId.set(spec.description.name)
            pluginPackage.set(spec.rootPackage)
            pluginVersion.set(provider { project.version.toString() })
            modules.set(spec.env.modules)
            generateDescriptor.set(spec.generateDescriptor)
            details.set(provider { with(spec.description) {
                mapOf("description" to desc.orNull, "website" to website.orNull, "api-version" to bukkitApi.orNull,
                    "load" to load.orNull, "prefix" to prefix.orNull).mapNotNull { (k,v) -> v?.let { k to it } }.toMap()
            } })
            authors.set(spec.description.authors)
            val declarations = provider { spec.description.declarations }
            depends.set(spec.description.depends.zip(declarations) { ids, deps -> ids + deps.filterNot { it.optional || it.loadBefore }.map { it.qualifiedId } })
            softDepends.set(spec.description.softDepends.zip(declarations) { ids, deps -> ids + deps.filter { it.optional }.map { it.qualifiedId } })
            loadBefore.set(declarations.map { deps -> deps.filter { it.loadBefore }.map { it.qualifiedId } })
            environment.set(provider { with(spec.env) {
                mapOf("repo-central" to repoCentral.orNull, "repo-taboolib" to repoTabooLib.orNull,
                    "file-libs" to fileLibs.orNull, "file-assets" to fileAssets.orNull,
                    "force-download-in-dev" to forceDownloadInDev.orNull?.toString(),
                    "disable-when-primitive-loader-error" to disableWhenPrimitiveLoaderError.orNull?.toString(),
                    "disable-on-unsupported-version" to disableOnUnsupportedVersion.orNull?.toString(),
                    "disable-on-skipped-version" to disableOnSkippedVersion.orNull?.toString(), "debug" to debug.orNull?.toString())
                    .mapNotNull { (k,v) -> v?.let { k to it } }.toMap()
            } })
            relocations.set(spec.relocations)
            exclusions.set(spec.exclusions)
            projectLibraries.from(included.incoming.artifactView { componentFilter { it is ProjectComponentIdentifier } }.files)
            libraries.from(included.incoming.artifactView { componentFilter { it !is ProjectComponentIdentifier } }.files)
            // jar.from(otherSourceSet.output) is part of the public packaging contract, not just main.output.
            val generatedRoot = layout.buildDirectory.dir("generated/taboolib")
            classDirs.from(provider {
                jarTask.get().source.files.filter {
                    !it.startsWith(generatedRoot.get().asFile) &&
                        (it.extension == "class" || (it.extension == "bin" && it.path.replace('\\', '/').contains("META-INF/taboolib/nms-proxy/")))
                }
            })
            dependsOn(provider { jarTask.get().source.buildDependencies.getDependencies(jarTask.get()).filter { it != this } })
            framework.from(tools)
            entries.from(shells)
            output.convention(layout.buildDirectory.dir("generated/taboolib"))
        }
        tasks.named<Jar>("jar") {
            archiveClassifier.set(spec.classifier.orElse(""))
            val generated = layout.buildDirectory.dir("generated/taboolib")
            // A library subproject keeps its original classes; the consuming plugin relocates them once.
            from(spec.subproject.flatMap { library -> if (library) provider { files() } else generated.map { files(it) } })
            dependsOn(spec.subproject.map { library -> if (library) emptyList() else listOf(prepare) })
            eachFile {
                if (!spec.subproject.get() && spec.exclusions.get().any(path::startsWith)) exclude()
                if (!spec.subproject.get() && name.endsWith(".class") && !file.toPath().startsWith(generated.get().asFile.toPath())) exclude()
            }
            duplicatesStrategy = org.gradle.api.file.DuplicatesStrategy.FAIL
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
            inputs.property("applicationMain", spec.mainClass.orElse(""))
            doFirst {
                if (!spec.subproject.get() && Target.APPLICATION in targets.get() && spec.mainClass.isPresent) manifest.attributes("Main-Class" to spec.mainClass.get())
            }
        }
        tasks.register("taboolibMainTask") { group = "taboolib"; dependsOn(jarTask) }
        tasks.register<org.gradle.api.tasks.Delete>("taboolibRefreshDependencies") {
            group = "taboolib"
            description = "Remove cached TabooLib artifacts for the configured framework version."
            val cache = gradle.gradleUserHomeDir.resolve("caches/modules-2/files-2.1/io.izzel.taboolib")
            delete(spec.version.taboolib.map { version ->
                require(version.matches(Regex("[A-Za-z0-9][A-Za-z0-9._+-]*"))) { "Expected an exact TabooLib version, got '$version'" }
                cache.listFiles().orEmpty().filter { it.isDirectory && it.canonicalFile == it.absoluteFile }
                    .map { it.resolve(version) }.filter { it.isDirectory && it.canonicalFile == it.absoluteFile }
            })
        }
        val api = configurations.create("taboolibApiModules") {
            isCanBeConsumed = false
            isTransitive = false
            extendsFrom(tools, shells)
            defaultDependencies {
                (listOf("common-util", "common-platform-api", "common-legacy-api", "common-reflex") + targets.get().mapNotNull { it.module } + spec.env.modules.get()).distinct().forEach {
                    add(project.dependencies.create("io.izzel.taboolib:$it:${spec.version.taboolib.get()}"))
                }
            }
        }
        tasks.register<Jar>("taboolibBuildApi") {
            group = "taboolib"
            dependsOn(tasks.named("build"))
            archiveClassifier.set("api")
            from(project.extensions.getByType<org.gradle.api.tasks.SourceSetContainer>().named("main").map { it.output })
            from(provider { (api.files + included.files).map { zipTree(it) } })
            exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
            duplicatesStrategy = org.gradle.api.file.DuplicatesStrategy.EXCLUDE
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
        Unit
    }
}
