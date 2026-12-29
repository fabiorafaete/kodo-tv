import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.com.android.library)
    alias(libs.plugins.com.google.dagger.hilt.android)
    alias(libs.plugins.com.google.devtools.ksp)
    alias(libs.plugins.org.jetbrains.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
}

fun String.asBuildConfigString(): String {
    return "\"${replace("\\", "\\\\").replace("\"", "\\\"")}\""
}

val m3uMockServerUrl = providers.gradleProperty("m3uMockServerUrl").orElse("http://10.0.2.2:8080")
val updateUrl = providers.gradleProperty("kodoUpdateUrl").orElse("")
val updatePublicKey = providers
    .fileContents(rootProject.layout.projectDirectory.file("config/update-public-key.txt"))
    .asText

android {
    namespace = "com.m3u.data"
    ksp {
        arg("room.schemaLocation", "${projectDir}/schemas")
        arg("ksp.incremental", "true")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    defaultConfig {
        // Given only when building a release; without it the app does not look for updates.
        buildConfigField("String", "UPDATE_URL", updateUrl.get().asBuildConfigString())
        buildConfigField("String", "UPDATE_PUBLIC_KEY", updatePublicKey.get().trim().asBuildConfigString())
        testInstrumentationRunnerArguments["m3uMockServerUrl"] = m3uMockServerUrl.get()
    }
    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")
    packaging {
        resources.excludes += "META-INF/**"
    }
}

/**
 * libmpv, the spare engine, comes with an FFmpeg of its own whose files are named like the ones of the
 * main player's decoders, and only one of each name fits in the app. Its copies get names of the same
 * length here, so the two sets live side by side.
 */
abstract class SpareEngineTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val library: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val nativeLibraries: DirectoryProperty

    @get:OutputFile
    abstract val classes: RegularFileProperty

    @TaskAction
    fun separate() {
        val output = nativeLibraries.get().asFile
        output.deleteRecursively()
        ZipFile(library.singleFile).use { archive ->
            classes.get().asFile.writeBytes(archive.read("classes.jar"))
            archive.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("jni/$ABI/") && it.endsWith(".so") }
                .forEach { name ->
                    val file = output.resolve("$ABI/${renamed(name.substringAfterLast('/'))}")
                    file.parentFile.mkdirs()
                    file.writeBytes(
                        renamed(archive.read(name).toString(Charsets.ISO_8859_1))
                            .toByteArray(Charsets.ISO_8859_1)
                    )
                }
        }
    }

    private fun ZipFile.read(name: String): ByteArray = getInputStream(getEntry(name)).use { it.readBytes() }

    private fun renamed(text: String): String = NAMES.entries.fold(text) { result, (from, to) ->
        check(from.length == to.length)
        result.replace("$from.so", "$to.so")
    }

    private companion object {
        /** Older phones go without it: each architecture adds some 13 MB to the app. */
        const val ABI = "arm64-v8a"
        val NAMES = mapOf(
            "libavcodec" to "libmvcodec",
            "libavdevice" to "libmvdevice",
            "libavfilter" to "libmvfilter",
            "libavformat" to "libmvformat",
            "libavutil" to "libmvutil",
            "libswresample" to "libmwresample",
            "libswscale" to "libmwscale",
        )
    }
}

val spareEngine: Configuration by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}

val separateSpareEngine by tasks.registering(SpareEngineTask::class) {
    library.from(spareEngine)
    nativeLibraries.convention(layout.buildDirectory.dir("generated/spareEngine/jniLibs"))
    classes.convention(layout.buildDirectory.file("generated/spareEngine/classes.jar"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            separateSpareEngine,
            SpareEngineTask::nativeLibraries,
        )
    }
}

dependencies {
    spareEngine(variantOf(libs.libmpv) { artifactType("aar") })
    implementation(files(separateSpareEngine.flatMap { it.classes }))

    implementation(project(":core:foundation"))
    implementation(project(":extension:runtime"))
    implementation(project(":extension:transport-android"))
    implementation("dev.oxyroid.parser:m3u")
    api("dev.oxyroid.parser:xtream")
    implementation(project(":lint:annotation"))
    ksp(project(":lint:processor"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.paging)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.serialization.coverter.retrofit)

    implementation(libs.io.coil.kt)

    implementation(libs.google.dagger.hilt)
    ksp(libs.google.dagger.hilt.compiler)
    ksp(libs.androidx.hilt.compiler)

    implementation(libs.squareup.retrofit2)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.rtsp)
    implementation(libs.androidx.media3.exoplayer.smoothstreaming)
    implementation(libs.androidx.media3.exoplayer.workmanager)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.container)
    implementation(libs.androidx.media3.datasource.rtmp) {
        exclude(group = "io.antmedia", module = "rtmp-client")
    }
    implementation(libs.rtmp.client.page16k)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.extractor)
    implementation(libs.androidx.media3.common.ktx)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.muxer)

    implementation(libs.nextlib.media3ext)
    implementation(libs.nextlib.mediainfo)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)

    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    debugImplementation(libs.chucker)
    releaseImplementation(libs.chucker.no.op)
    debugImplementation(libs.slf4j.api)
    debugImplementation(libs.logback.android)

    implementation(libs.jakewharton.disklrucache)

    testImplementation(kotlin("test-junit"))
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.squareup.okhttp3.mockwebserver)
}

tasks.matching { task ->
    task.name.startsWith("connected") && task.name.endsWith("AndroidTest")
}.configureEach {
    dependsOn(":testing:mock-server:startMockServer")
    finalizedBy(":testing:mock-server:stopMockServer")
}

tasks.matching { task -> task.name == "connectedDebugAndroidTest" }.configureEach {
    dependsOn(":testing:extension-reference:installDebug")
    finalizedBy(":testing:extension-reference:uninstallDebug")
}
