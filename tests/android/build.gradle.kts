plugins {
    id("com.android.library") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.3.0"
}

val mobile = file(providers.gradleProperty("mobileDir").getOrElse("../../vendor/nativephp/mobile"))
val bridge = tasks.register<Sync>("copyMobileBridge") {
    from(mobile.resolve("resources/androidstudio/app/src/main/java/com/nativephp/mobile/bridge/BridgeRouter.kt"))
    into(layout.buildDirectory.dir("generated/bridge"))
}

android {
    namespace = "dev.firstlightui.plugins.speech.tests"
    compileSdk = 36
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].java.srcDirs("../../resources/android", layout.buildDirectory.dir("generated/bridge"))
    testOptions.unitTests.isIncludeAndroidResources = true
}
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
}
tasks.named("preBuild") { dependsOn(bridge) }

dependencies {
    implementation("androidx.fragment:fragment:1.8.9")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
