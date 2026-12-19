package io.izzel.taboolib.gradle

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.tabooproject.reflex.index.ClassIndex
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class PackagingTest {
    @TempDir lateinit var project: File

    @Test
    fun `refresh deletes only the selected TabooLib version in the active Gradle home`() {
        // TestKit daemons keep their Gradle home locked on Windows after the build returns.
        val home = File("build/test-kit/refresh-home").absoluteFile
        val cache = home.resolve("caches/modules-2/files-2.1")
        fun artifact(path: String) = cache.resolve("$path/hash/test.jar").apply { parentFile.mkdirs(); writeText(path) }
        val removed = listOf("boot", "common-core").map { artifact("io.izzel.taboolib/$it/6.5.0") }
        val kept = listOf(artifact("io.izzel.taboolib/boot/6.5.1"), artifact("other.group/boot/6.5.0"))
        project.resolve("settings.gradle").writeText("rootProject.name = 'refresh-test'")
        project.resolve("build.gradle").writeText("plugins { id 'io.izzel.taboolib' }")
        val runner = GradleRunner.create().withProjectDir(project).withPluginClasspath()
        fun args(version: String) = listOf("taboolibRefreshDependencies", "-PtaboolibVersion=$version", "-g", home.path, "--offline")
        runner.withArguments(args("..")).buildAndFail()
        assertTrue((removed + kept).all { it.isFile })
        runner.withArguments(args("6.5.0")).build()
        assertTrue(removed.none { it.exists() })
        assertTrue(kept.all { it.isFile })
        runner.withArguments(args("6.5.0")).build()
    }

    @Test
    fun `package every target against a real 6_5 repository`() {
        val repo = System.getenv("TABOOLIB_TEST_REPO")
        val version = System.getenv("TABOOLIB_TEST_VERSION")
        assumeTrue(repo != null && version != null, "Set TABOOLIB_TEST_REPO and TABOOLIB_TEST_VERSION to a built 6.5 repository")
        val targets = Target.values()
        project.resolve("settings.gradle.kts").writeText(targets.joinToString { "\"${it.name.lowercase()}\"" }.let { "include($it)" })
        for (target in targets) {
            val dir = project.resolve(target.name.lowercase()).apply { mkdirs() }
            dir.resolve("build.gradle.kts").writeText("""
                import io.izzel.taboolib.gradle.*
                plugins { id("io.izzel.taboolib") }
                repositories { exclusiveContent { forRepository { maven { url = uri("$repo") } }; filter { includeGroup("io.izzel.taboolib") } } }
                group = "demo"
                version = "1.0"
                taboolib {
                    ${when (target) { Target.APPLICATION -> "application(\"demo.Main\")"; Target.LIGHT -> "light()"; else -> "env { install(${mapOf(Target.BUKKIT to "Bukkit", Target.BUNGEE to "BungeeCord", Target.AFYBROKER to "AfyBroker", Target.VELOCITY to "Velocity")[target]}) }" }}
                    description { name("Probe"); desc("Sample"); contributors { name("Sky") }; dependencies { name("Base"); name("Optional").optional(true) } }
                    env { debug = true; install("common-util") }
                    version { taboolib = "$version" }
                }
            """.trimIndent())
            dir.resolve("src/main/java/taboolib/example/Hook.java").apply { parentFile.mkdirs() }.writeText(
                "package taboolib.example; public class Hook { @taboolib.common.platform.Awake public static void wake() {} }"
            )
            val body = if (target == Target.APPLICATION) "taboolib.platform.App.init();" else ""
            dir.resolve("src/main/java/demo/Main.java").apply { parentFile.mkdirs() }.writeText(
                "package demo; @taboolib.common.platform.Awake public class Main { public static final Class<?> REFLEX = taboolib.library.reflex.ReflexClass.class; public static final Class<?> LEGACY = taboolib.common5.Coerce.class; public static void main(String[] args) { $body } }"
            )
            dir.resolve("src/main/java/demo/PlainData.java").apply { parentFile.mkdirs() }.writeText(
                "package demo; public class PlainData { public String value; }"
            )
        }
        // 在本地临时 Maven 仓库构建两类外部三方依赖：纯三方库（应完全隔离不入索引）与 TabooLib 生态扩展库（仅收录 taboolib 种子及其子类）
        val extRepo = project.resolve("ext-repo").apply { mkdirs() }
        publishSyntheticJar(
            extRepo, "third.party", "plain-lib", "1.0",
            mapOf(
                "com/thirdparty/PlainLibBean.class" to makeTestClass(
                    "com/thirdparty/PlainLibBean",
                    interfaces = listOf("java/io/Serializable"),
                    classAnnos = listOf("Lcom/thirdparty/ThirdTag;"),
                ),
            ),
        )
        publishSyntheticJar(
            extRepo, "third.party", "tb-ext", "1.0",
            mapOf(
                "com/tbext/ExtHook.class" to makeTestClass(
                    "com/tbext/ExtHook",
                    classAnnos = listOf("Ltaboolib/common/platform/Awake;"),
                ),
                "com/tbext/ExtSubHook.class" to makeTestClass(
                    "com/tbext/ExtSubHook",
                    superName = "com/tbext/ExtHook",
                ),
                "com/tbext/ExtHelper.class" to makeTestClass(
                    "com/tbext/ExtHelper",
                    interfaces = listOf("java/io/Serializable"),
                ),
            ),
        )
        project.resolve("bukkit/build.gradle.kts").appendText(
            """
            
            repositories { maven { url = uri("${extRepo.toURI()}") } }
            dependencies {
                taboo("third.party:plain-lib:1.0")
                taboo("third.party:tb-ext:1.0")
            }
            """.trimIndent()
        )
        project.resolve("settings.gradle.kts").appendText("\ninclude(\"library\")")
        val library = project.resolve("library").apply { mkdirs() }
        library.resolve("build.gradle.kts").writeText("""
            plugins { id("io.izzel.taboolib") }
            repositories { exclusiveContent { forRepository { maven { url = uri("$repo") } }; filter { includeGroup("io.izzel.taboolib") } } }
            taboolib { subproject = true; version { taboolib = "$version" } }
        """.trimIndent())
        library.resolve("src/main/java/shared/Api.java").apply { parentFile.mkdirs() }.writeText("package shared; public class Api implements java.io.Serializable {}")
        library.resolve("src/main/java/shared/PlainSubData.java").apply { parentFile.mkdirs() }.writeText("package shared; public class PlainSubData {}")
        project.resolve("light/build.gradle.kts").appendText("\ndependencies { taboo(project(\":library\")) }; taboolib { relocate(\"shared\", \"demo.internal\") }")
        project.resolve("settings.gradle.kts").appendText("\ninclude(\"combined\")")
        val combined = project.resolve("combined").apply { mkdirs() }
        combined.resolve("build.gradle.kts").writeText(project.resolve("bukkit/build.gradle.kts").readText() + """

            evaluationDependsOn(":library")
            taboolib { env { install(Bukkit, BungeeCord) }; relocate("shared", "demo.external"); classifier = "dist" }
            tasks.jar { from(project(":library").extensions.getByType<SourceSetContainer>()["main"].output) }
        """.trimIndent().let { "\n$it" })
        GradleRunner.create().withProjectDir(project).withPluginClasspath().withArguments("taboolibMainTask", ":combined:taboolibBuildApi", "--offline").build().also {
            assertNotNull(it.task(":combined:build"))
        }
        JarFile(combined.resolve("build/libs/combined-1.0-dist.jar")).use { jar ->
            for (entry in listOf("plugin.yml", "bungee.yml", "demo/boot/BukkitPlugin.class", "demo/boot/BungeePlugin.class", "demo/external/Api.class", "demo/external/PlainSubData.class", "META-INF/taboolib/index")) {
                assertNotNull(jar.getJarEntry(entry), entry)
            }
        }
        val combinedIdx = ClassIndex.readFromJar(combined.resolve("build/libs/combined-1.0-dist.jar"), "META-INF/taboolib/index")
        assertNotNull(combinedIdx)
        assertTrue("demo.external.Api" in combinedIdx!!, "demo.external.Api missing, actual=${combinedIdx.allClassNames}")
        assertFalse("demo.external.PlainSubData" in combinedIdx, "Bare class PlainSubData must not be indexed, actual=${combinedIdx.allClassNames}")
        assertFalse("demo.boot.BukkitPlugin" in combinedIdx, "demo.boot.BukkitPlugin must not be indexed, actual=${combinedIdx.allClassNames}")
        JarFile(combined.resolve("build/libs/combined-1.0-api.jar")).use { jar ->
            assertNotNull(jar.getJarEntry("taboolib/common/TabooLib.class"))
            assertNotNull(jar.getJarEntry("taboolib/common5/Coerce.class"))
            assertNotNull(jar.getJarEntry("taboolib/library/reflex/ReflexClass.class"))
        }
        JarFile(library.resolve("build/libs").listFiles()!!.single()).use { jar ->
            assertNotNull(jar.getJarEntry("shared/Api.class"))
            assertNull(jar.getJarEntry("META-INF/taboolib/manifest.properties"))
            assertNull(jar.getJarEntry("META-INF/taboolib/index"))
            assertNull(jar.getJarEntry("plugin.yml"))
        }
        for (target in targets) {
            val artifact = project.resolve("${target.name.lowercase()}/build/libs").listFiles()!!.single()
            val idx = ClassIndex.readFromJar(artifact, "META-INF/taboolib/index")
            assertNotNull(idx, "Missing compile-time class index for $target")
            assertTrue("demo.Main" in idx!!, "demo.Main missing from class index for $target")
            assertTrue("taboolib.example.Hook" in idx.classesWithMethodAnnotation("taboolib.common.platform.Awake"))
            assertFalse("demo.PlainData" in idx, "Bare class demo.PlainData must not be indexed for $target")
            if (target == Target.BUKKIT) {
                assertFalse("com.thirdparty.PlainLibBean" in idx, "Plain third-party library must not pollute index: ${idx.allClassNames}")
                assertTrue("com.tbext.ExtHook" in idx, "TabooLib ecosystem external hook must be indexed: ${idx.allClassNames}")
                assertTrue("com.tbext.ExtSubHook" in idx, "Transitive subclass of external TabooLib hook must be indexed: ${idx.allClassNames}")
                assertFalse("com.tbext.ExtHelper" in idx, "Unrelated helper in external TabooLib library must not be indexed: ${idx.allClassNames}")
            }
            if (target == Target.LIGHT) {
                assertTrue("demo.internal.Api" in idx && "shared.Api" !in idx)
                assertFalse("demo.internal.PlainSubData" in idx)
            }
            JarFile(artifact).use { jar ->
                val entries = jar.entries().asSequence().map { it.name }.toSet()
                assertTrue("demo/Main.class" in entries)
                assertTrue("demo/PlainData.class" in entries)
                if (target == Target.BUKKIT) {
                    assertTrue("com/thirdparty/PlainLibBean.class" in entries)
                    assertTrue("com/tbext/ExtHook.class" in entries)
                    assertTrue("com/tbext/ExtSubHook.class" in entries)
                    assertTrue("com/tbext/ExtHelper.class" in entries)
                }
                assertEquals(setOf("taboolib/example/Hook.class"), entries.filter { it.startsWith("taboolib/") && it.endsWith(".class") }.toSet())
                assertEquals(target != Target.LIGHT, "demo/boot/Launcher.class" in entries)
                val manifest = Properties().apply { jar.getInputStream(jar.getJarEntry("META-INF/taboolib/manifest.properties")).use { load(it) } }
                assertEquals("shared", manifest.getProperty("runtime-mode"))
                assertEquals(version, manifest.getProperty("version"))
                val coreJar = File(java.net.URI(repo)).resolve("io/izzel/taboolib/common-core/$version/common-core-$version.jar")
                val expectedBuild = if (coreJar.isFile) JarFile(coreJar).use { it.manifest?.mainAttributes?.getValue("TabooLib-Build") } else null
                assertEquals(expectedBuild, manifest.getProperty("build"))
                assertEquals(listOfNotNull(target.module, "common-util").joinToString(","), manifest.getProperty("modules"))
                assertTrue(jar.getInputStream(jar.getJarEntry("META-INF/taboolib/env.properties")).bufferedReader().readText().contains("debug=true"))
                target.entry?.let { assertTrue("demo/boot/$it.class" in entries) }
                target.descriptor?.let { name ->
                    val descriptor = jar.getInputStream(jar.getJarEntry(name)).bufferedReader().use { it.readText() }
                    assertTrue("demo.boot.${target.entry}" in descriptor)
                    assertTrue("sample" in descriptor.lowercase() && "optional" in descriptor.lowercase() && "base" in descriptor.lowercase())
                }
                if (target == Target.APPLICATION) assertEquals("demo.Main", jar.manifest.mainAttributes.getValue("Main-Class"))
                if (target == Target.LIGHT) {
                    assertEquals(setOf("demo/boot/PluginContextHolder.class"), entries.filter { it.startsWith("demo/boot/") && it.endsWith(".class") }.toSet())
                    assertTrue("demo/internal/Api.class" in entries && "shared/Api.class" !in entries)
                    assertEquals("Base", manifest.getProperty("plugin-depends"))
                }
            }
        }
    }

    @Test
    fun `legacy switches keep Kotlin references and skip metadata files`() {
        val repo = System.getenv("TABOOLIB_TEST_REPO")
        val version = System.getenv("TABOOLIB_TEST_VERSION")
        assumeTrue(repo != null && version != null, "Set TABOOLIB_TEST_REPO and TABOOLIB_TEST_VERSION to a built 6.5 repository")
        val extRepo = project.resolve("ext-repo").apply { mkdirs() }
        publishSyntheticJar(extRepo, "third.party", "kt-lib", "1.0", mapOf(
            "com/kt/Task.class" to makeTestClass("com/kt/Task", interfaces = listOf("kotlin/jvm/functions/Function0", "kotlinx/coroutines/Job")),
        ))
        project.resolve("settings.gradle.kts").writeText("include(\"normal\", \"legacy\", \"isolated\", \"unrelocated\")")
        fun script(extra: String) = """
            import io.izzel.taboolib.gradle.*
            plugins { id("io.izzel.taboolib") }
            repositories {
                exclusiveContent { forRepository { maven { url = uri("$repo") } }; filter { includeGroup("io.izzel.taboolib") } }
                maven { url = uri("${extRepo.toURI()}") }
            }
            group = "demo"
            version = "1.0"
            dependencies { taboo("third.party:kt-lib:1.0") }
            taboolib {
                env { install(Bukkit) }
                version { taboolib = "$version" }
                $extra
            }
        """.trimIndent()
        val scripts = mapOf(
            "normal" to "",
            "legacy" to "version { skipKotlinRelocate = true; skipVersionFile = true; skipTabooLibRelocate = false }; env { enableIsolatedClassloader = false }",
            "isolated" to "env { enableIsolatedClassloader = true }",
            "unrelocated" to "version { skipTabooLibRelocate = true }",
        )
        for ((name, extra) in scripts) project.resolve(name).apply { mkdirs() }.resolve("build.gradle.kts").writeText(script(extra))
        val runner = GradleRunner.create().withProjectDir(project).withPluginClasspath()
        val built = runner.withArguments(":normal:jar", ":legacy:jar", "--offline").build()
        for (message in listOf("setting this to true fails the build", "Use subproject = true to publish an unprocessed library")) {
            assertTrue(built.output.lines().any { it.startsWith("w:") && "deprecated" in it && message in it }, built.output)
        }
        fun jar(name: String) = project.resolve("$name/build/libs/$name-1.0.jar")
        fun interfaces(file: File) = JarFile(file).use { j -> ClassReader(j.getInputStream(j.getJarEntry("com/kt/Task.class")).readBytes()).interfaces.toList() }
        fun bytes(file: File, entry: String) = JarFile(file).use { j -> j.getInputStream(j.getJarEntry(entry)).readBytes() }
        assertEquals(listOf("taboolib/deps/kotlin/jvm/functions/Function0", "taboolib/deps/kotlinx/coroutines/Job"), interfaces(jar("normal")))
        assertEquals(listOf("kotlin/jvm/functions/Function0", "kotlinx/coroutines/Job"), interfaces(jar("legacy")))
        for (entry in listOf("demo/boot/Launcher.class", "demo/boot/BukkitPlugin.class")) {
            assertArrayEquals(bytes(jar("normal"), entry), bytes(jar("legacy"), entry), entry)
        }
        JarFile(jar("legacy")).use { j ->
            assertNull(j.getJarEntry("META-INF/taboolib/manifest.properties"))
            assertNull(j.getJarEntry("META-INF/taboolib/env.properties"))
            assertNotNull(j.getJarEntry("plugin.yml"))
        }
        JarFile(jar("normal")).use { j -> assertNotNull(j.getJarEntry("META-INF/taboolib/manifest.properties")) }
        val isolated = runner.withArguments(":isolated:jar", "--offline").buildAndFail()
        assertTrue("enableIsolatedClassloader=true conflicts with the 6.5 shared runtime" in isolated.output, isolated.output)
        val unrelocated = runner.withArguments(":unrelocated:jar", "--offline").buildAndFail()
        assertTrue("skipTabooLibRelocate=true has no effect in 6.5" in unrelocated.output, unrelocated.output)
    }

    @Test
    fun `another plugin's final jar compiles with original Kotlin types`() {
        val repo = System.getenv("TABOOLIB_TEST_REPO")
        val version = System.getenv("TABOOLIB_TEST_VERSION")
        assumeTrue(repo != null && version != null, "Set TABOOLIB_TEST_REPO and TABOOLIB_TEST_VERSION to a built 6.5 repository")
        val published = project.resolve("published").apply { mkdirs() }
        project.resolve("settings.gradle.kts").writeText("include(\"kstub\", \"provider\", \"consumer\", \"peek\")")
        fun source(path: String, text: String) = project.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
        source("kstub/build.gradle.kts", "plugins { java }")
        source("kstub/src/main/java/kotlin/Unit.java", "package kotlin; public final class Unit {}")
        source("kstub/src/main/java/kotlin/jvm/functions/Function1.java", "package kotlin.jvm.functions; public interface Function1<P, R> { R invoke(P p); }")
        fun script(group: String, extra: String = "") = """
            import io.izzel.taboolib.gradle.*
            plugins { id("io.izzel.taboolib") }
            repositories {
                exclusiveContent { forRepository { maven { url = uri("$repo") } }; filter { includeGroup("io.izzel.taboolib") } }
                maven { url = uri("${published.toURI()}") }
            }
            group = "$group"
            version = "1.0"
            dependencies { compileOnly(project(":kstub")) }
            taboolib { env { install(Bukkit) }; version { taboolib = "$version" } }
            $extra
        """.trimIndent()
        source("provider/build.gradle.kts", script("prov"))
        source("provider/src/main/java/prov/Api.java",
            "package prov; public class Api { public static String call(kotlin.jvm.functions.Function1<String, kotlin.Unit> f) { f.invoke(\"hi\"); return \"ok\"; } }")
        val dependency = "dependencies { compileOnly(\"ext:provider:1.0\") }"
        source("consumer/build.gradle.kts", script("cons", dependency))
        source("consumer/src/main/java/cons/Use.java", """
            package cons;
            public class Use {
                public static String run() {
                    return prov.Api.call(new kotlin.jvm.functions.Function1<String, kotlin.Unit>() { public kotlin.Unit invoke(String s) { return null; } });
                }
            }
        """.trimIndent())
        source("peek/build.gradle.kts", script("peek", dependency))
        source("peek/src/main/java/peek/Boot.java", "package peek; public class Boot { Object shell = prov.boot.Launcher.class; }")
        val runner = GradleRunner.create().withProjectDir(project).withPluginClasspath()
        runner.withArguments(":provider:jar", "--offline").build()
        val providerJar = project.resolve("provider/build/libs/provider-1.0.jar")
        val coordinates = published.resolve("ext/provider/1.0").apply { mkdirs() }
        providerJar.copyTo(coordinates.resolve("provider-1.0.jar"))
        coordinates.resolve("provider-1.0.pom").writeText(
            "<project><modelVersion>4.0.0</modelVersion><groupId>ext</groupId><artifactId>provider</artifactId><version>1.0</version></project>"
        )
        runner.withArguments(":consumer:jar", "--offline").build()
        val relocated = "taboolib/deps/kotlin/jvm/functions/Function1"
        val consumerJar = project.resolve("consumer/build/libs/consumer-1.0.jar")
        fun classOf(file: File, entry: String) = JarFile(file).use { j -> ClassReader(j.getInputStream(j.getJarEntry(entry)).readBytes()) }
        assertEquals(listOf(relocated), classOf(consumerJar, "cons/Use$1.class").interfaces.toList())
        val calls = mutableListOf<String>()
        classOf(consumerJar, "cons/Use.class").accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?) =
                object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                        if (owner == "prov/Api") calls += "$name$descriptor"
                    }
                }
        }, 0)
        val provided = mutableListOf<String>()
        classOf(providerJar, "prov/Api.class").accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): org.objectweb.asm.MethodVisitor? {
                provided += "$name$descriptor"
                return null
            }
        }, 0)
        assertEquals(listOf("call(L$relocated;)Ljava/lang/String;"), calls)
        assertTrue(calls.single() in provided, "provider exposes $provided")
        val peek = runner.withArguments(":peek:compileJava", "--offline").buildAndFail()
        assertTrue("prov.boot" in peek.output, peek.output)
    }

    @Test
    fun `NMSProxy classes are packaged as relocated resources with an index`() {
        val repo = System.getenv("TABOOLIB_TEST_REPO")
        val version = System.getenv("TABOOLIB_TEST_VERSION")
        assumeTrue(repo != null && version != null, "Set TABOOLIB_TEST_REPO and TABOOLIB_TEST_VERSION to a built 6.5 repository")
        val extRepo = project.resolve("ext-repo").apply { mkdirs() }
        publishSyntheticJar(extRepo, "third.party", "nms-lib", "1.0", mapOf(
            "com/px/Remote.class" to makeTestClass("com/px/Remote", classAnnos = listOf("Ltaboolib/module/nms/NMSProxy;")),
            "com/px/Remote\$Inner.class" to makeTestClass("com/px/Remote\$Inner"),
            "com/px/Plain.class" to makeTestClass("com/px/Plain"),
        ))
        project.resolve("settings.gradle.kts").writeText("include(\"nstub\", \"plugin\", \"lite\")")
        fun source(path: String, text: String) = project.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
        source("nstub/build.gradle.kts", "plugins { java }")
        source("nstub/src/main/java/taboolib/module/nms/NMSProxy.java",
            "package taboolib.module.nms; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface NMSProxy {}")
        fun script(extra: String) = """
            import io.izzel.taboolib.gradle.*
            plugins { id("io.izzel.taboolib") }
            repositories {
                exclusiveContent { forRepository { maven { url = uri("$repo") } }; filter { includeGroup("io.izzel.taboolib") } }
                maven { url = uri("${extRepo.toURI()}") }
            }
            group = "demo"
            version = "1.0"
            dependencies { compileOnly(project(":nstub")); taboo("third.party:nms-lib:1.0") }
            taboolib { $extra; relocate("com.px", "demo.px"); version { taboolib = "$version" } }
        """.trimIndent()
        val local = "package demo; @taboolib.module.nms.NMSProxy public class Local { public static class Inner {} }"
        source("plugin/build.gradle.kts", script("env { install(Bukkit) }"))
        source("plugin/src/main/java/demo/Local.java", local)
        source("lite/build.gradle.kts", script("light()"))
        source("lite/src/main/java/demo/Local.java", local)
        val built = GradleRunner.create().withProjectDir(project).withPluginClasspath().withArguments(":plugin:jar", ":lite:jar", "--offline").build()
        assertTrue("Packaged 4 NMSProxy classes" in built.output, built.output)
        val names = listOf("demo/Local", "demo/Local\$Inner", "demo/px/Remote", "demo/px/Remote\$Inner")
        for (module in listOf("plugin", "lite")) {
            val pluginJar = project.resolve("$module/build/libs/$module-1.0.jar")
            JarFile(pluginJar).use { j ->
                val index = j.getInputStream(j.getJarEntry("META-INF/taboolib/nms-proxy/index")).bufferedReader().readText()
                assertEquals(names.joinToString("\n", postfix = "\n") { it.replace('/', '.') }, index)
                for (name in names) {
                    assertNotNull(j.getJarEntry("META-INF/taboolib/nms-proxy/$name.bin"), name)
                    assertNull(j.getJarEntry("$name.class"), name)
                }
                assertNotNull(j.getJarEntry("demo/px/Plain.class"))
                assertNull(j.getJarEntry("com/px/Remote.class"))
            }
            val indexed = ClassIndex.readFromJar(pluginJar, "META-INF/taboolib/index")
            assertEquals("META-INF/taboolib/nms-proxy/demo/Local.bin", indexed?.entryOf("demo.Local")?.resourcePath, "${indexed?.allClassNames}")
        }
    }

    private fun publishSyntheticJar(
        repoRoot: File,
        group: String,
        artifact: String,
        version: String,
        classes: Map<String, ByteArray>,
    ) {
        val dir = repoRoot.resolve("${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        val jarFile = dir.resolve("$artifact-$version.jar")
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            for ((path, bytes) in classes) {
                jos.putNextEntry(JarEntry(path))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
        dir.resolve("$artifact-$version.pom").writeText(
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>$group</groupId>
              <artifactId>$artifact</artifactId>
              <version>$version</version>
            </project>
            """.trimIndent()
        )
    }

    private fun makeTestClass(
        internalName: String,
        superName: String = "java/lang/Object",
        interfaces: List<String> = emptyList(),
        classAnnos: List<String> = emptyList(),
    ): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC,
            internalName,
            null,
            superName,
            if (interfaces.isEmpty()) null else interfaces.toTypedArray(),
        )
        classAnnos.forEach { cw.visitAnnotation(it, true).visitEnd() }
        cw.visitEnd()
        return cw.toByteArray()
    }
}
