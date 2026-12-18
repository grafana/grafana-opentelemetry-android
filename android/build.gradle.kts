import com.android.build.api.artifact.SingleArtifact
import kotlinx.validation.KotlinApiBuildTask
import kotlinx.validation.KotlinApiCompareTask

plugins {
    alias(libs.plugins.android.library)
    id("com.vanniktech.maven.publish.base")
}

android {
    namespace = "com.grafana.opentelemetry.android"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        }
    }
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.systemProperty("session.lockProbe", file("src/test/resources/LockProbe.java").absolutePath)
        }
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    api(platform(libs.opentelemetry.android.bom))
    api(libs.opentelemetry.android.agent)

    // The pinned Android agent already supplies its screen tracker and AndroidX fragments at runtime.
    compileOnly("io.opentelemetry.android:services") { isTransitive = false }
    // Kotlin also needs FragmentActivity's supertypes and nullability annotations.
    // Their versions come from the agent's runtime classpath, without Fragment's older dependency tree.
    listOf(
        "androidx.fragment:fragment",
        "androidx.activity:activity",
        "androidx.core:core",
        "androidx.lifecycle:lifecycle-common",
        "androidx.lifecycle:lifecycle-viewmodel",
        "androidx.savedstate:savedstate",
        "org.jspecify:jspecify",
    ).forEach {
        compileOnly(it) { isTransitive = false }
        testCompileOnly(it) { isTransitive = false }
    }

    testImplementation(libs.junit)
    testImplementation(libs.opentelemetry.android.core)
    testImplementation(libs.opentelemetry.android.semconv)
    testImplementation("io.opentelemetry.android:services")
    testImplementation("io.mockk:mockk:1.14.13")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("io.opentelemetry.proto:opentelemetry-proto:1.11.1-alpha")
}

// Compile against the versions the agent brings at runtime, so the compile-only AndroidX
// classes above always match what apps run.
afterEvaluate {
    configurations.matching { it.name.endsWith("CompileClasspath") }.forEach { compile ->
        configurations.findByName(compile.name.replace("CompileClasspath", "RuntimeClasspath"))
            ?.let(compile::shouldResolveConsistentlyWith)
    }
}

val apiValidatorClasspath by configurations.creating
dependencies {
    apiValidatorClasspath("org.ow2.asm:asm:9.11.1")
    apiValidatorClasspath("org.ow2.asm:asm-tree:9.11.1")
    apiValidatorClasspath("org.jetbrains.kotlin:kotlin-metadata-jvm:2.5.0")
}

// AGP's built-in Kotlin plugin is not auto-detected by the API validator.
// Read the actual published classes instead of relying on Kotlin plugin callbacks.
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    val extractApiClasses = tasks.register<Sync>("extractApiClasses") {
        from(variant.artifacts.get(SingleArtifact.AAR).map { zipTree(it) }) {
            include("classes.jar")
        }
        into(layout.buildDirectory.dir("api/classes"))
    }
    val apiBuild = tasks.register<KotlinApiBuildTask>("apiBuild") {
        dependsOn(extractApiClasses)
        inputJar.set(layout.buildDirectory.file("api/classes/classes.jar"))
        runtimeClasspath.from(apiValidatorClasspath)
        outputApiFile.set(layout.buildDirectory.file("api/android.api"))
    }
    val apiCheck = tasks.register<KotlinApiCompareTask>("apiCheck") {
        dependsOn(apiBuild)
        projectApiFile.set(layout.projectDirectory.file("api/android.api"))
        generatedApiFile.set(apiBuild.flatMap { it.outputApiFile })
    }
    tasks.register<Copy>("apiDump") {
        from(apiBuild.flatMap { it.outputApiFile })
        into(layout.projectDirectory.dir("api"))
    }
    tasks.named("check") {
        dependsOn(apiCheck)
    }
}

publishing {
    repositories {
        maven {
            name = "test"
            url = rootProject.layout.buildDirectory.dir("test-repository").get().asFile.toURI()
        }
    }
}

// Kotlin API documentation lives in the maintained module guide.
val javadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
    from("README.md")
}

val centralPublishing = providers.gradleProperty("publishToCentral").orNull == "true"
mavenPublishing {
    if (centralPublishing) {
        val number = "(0|[1-9][0-9]*)"
        val releaseVersion = Regex("""$number\.$number\.$number(-beta\.[1-9][0-9]*)?""")
        // The root build trims whitespace, but a release must match the raw tag input.
        val requested = rootProject.file("version.txt").readLines().singleOrNull()
        check(requested != null && requested == version.toString() && releaseVersion.matches(requested)) {
            "Maven Central publishing requires X.Y.Z or X.Y.Z-beta.N (N starts at 1) in version.txt"
        }
        publishToMavenCentral(automaticRelease = false)
    }
    if (centralPublishing || providers.gradleProperty("signPublication").orNull == "true") {
        signAllPublications()
    }
}

afterEvaluate {
    publishing.publications.create<MavenPublication>("release") {
        from(components["release"])
        artifactId = "android"
        artifact(javadocJar)
        pom {
            name.set("Grafana OpenTelemetry Android")
            description.set("Grafana configuration for the upstream OpenTelemetry Android SDK")
            url.set("https://github.com/grafana/grafana-opentelemetry-android")
            licenses {
                license {
                    name.set("Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            developers {
                developer {
                    id.set("mobile-o11y-engineers")
                    name.set("Grafana Mobile Observability")
                    organization.set("Grafana Labs")
                    organizationUrl.set("https://grafana.com")
                }
            }
            scm {
                url.set("https://github.com/grafana/grafana-opentelemetry-android")
                connection.set("scm:git:https://github.com/grafana/grafana-opentelemetry-android.git")
            }
        }
    }
}
