import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.intellijPlatform)
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(providers.gradleProperty("javaVersion").get().toInt())
    // A newer local IDE (see platformLocalPath below) ships Kotlin metadata our compiler can't read yet.
    if (providers.gradleProperty("platformLocalPath").isPresent) {
        compilerOptions.freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation(libs.jackson.databind)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.snakeyaml)
    // Provided by the IntelliJ Platform at runtime — must NOT be bundled, or its
    // kotlinx.coroutines conflicts with the platform's patched copy (on 2026.2 that
    // surfaces as "NoClassDefFoundError: ...CoroutineExceptionHandlerImplKt").
    compileOnly(libs.coroutines.core)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")

    intellijPlatform {
        val type = providers.gradleProperty("platformType").get()
        val version = providers.gradleProperty("platformVersion").get()
        // -PplatformLocalPath=/Applications/PyCharm.app builds and tests against an installed IDE,
        // e.g. to run the Jinja2 tests, which need the Python plugin that IU doesn't bundle.
        val localPath = providers.gradleProperty("platformLocalPath").orNull
        if (localPath != null) {
            local(localPath)
            // Since 2026.2 JCEF is its own bundled plugin rather than part of the core platform.
            bundledPlugin("com.intellij.modules.jcef")
        } else {
            create(type, version)
        }
        testFramework(TestFrameworkType.Platform)
        // Database Tools (PyCharm Pro, IntelliJ IDEA Ultimate, DataGrip): only needed to compile
        // RunSelectionOnTargetAction; plugin.xml declares it optional, so IDEs without it still load.
        bundledPlugin("com.intellij.database")
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "com.dbthelper"
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("sinceBuild")
            untilBuild = providers.gradleProperty("untilBuild").map { it.ifEmpty { null } }
        }
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    pluginVerification {
        ides {
            recommended()
        }
    }
}

tasks {
    wrapper {
        gradleVersion = "9.9.3"
    }
}
