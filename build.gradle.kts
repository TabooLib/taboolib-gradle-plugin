plugins {
    `kotlin-dsl`
    id("com.gradle.plugin-publish") version "2.0.0"
    `maven-publish`
}

group = "io.izzel.taboolib"
version = "3.0.4"

repositories {
    mavenLocal()
    maven("https://repo.tabooproject.org/repository/releases")
    mavenCentral()
}

val embeddedAnalyser by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

tasks.jar {
    from({ zipTree(embeddedAnalyser.singleFile) }) {
        exclude("META-INF/MANIFEST.MF")
    }
}

dependencies {
    embeddedAnalyser("org.tabooproject.reflex:analyser:1.2.8")
    implementation(files(embeddedAnalyser))
    implementation("org.ow2.asm:asm-commons:9.9")
    runtimeOnly("org.ow2.asm:asm-util:9.9")
    runtimeOnly("org.apache.commons:commons-lang3:3.5")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.8.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.8.1")
}

gradlePlugin {
    website.set("https://github.com/TabooLib/taboolib-gradle-plugin")
    vcsUrl.set("https://github.com/TabooLib/taboolib-gradle-plugin")
    plugins.create("taboolib") {
        id = "io.izzel.taboolib"
        implementationClass = "io.izzel.taboolib.gradle.TabooLibPlugin"
        tags.set(listOf("taboolib", "minecraft"))
        displayName = "TabooLib 6.5"
        description = "Packages plugins for the TabooLib shared runtime"
    }
}

tasks.test {
    useJUnitPlatform()
    for (key in listOf("TABOOLIB_TEST_REPO", "TABOOLIB_TEST_VERSION")) {
        inputs.property(key, providers.environmentVariable(key).orElse(""))
    }
}
