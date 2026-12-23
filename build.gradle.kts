import com.android.build.gradle.BaseExtension
import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

buildscript {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }

    dependencies {
        classpath("com.android.tools.build:gradle:8.7.3")
        // Plugin oficial de CloudStream para empaquetar .cs3 y generar plugins.json
        classpath("com.github.recloudstream:gradle:-SNAPSHOT")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.0")
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

fun Project.cloudstream(configuration: CloudstreamExtension.() -> Unit) =
    extensions.getByName<CloudstreamExtension>("cloudstream").configuration()

fun Project.android(configuration: BaseExtension.() -> Unit) =
    extensions.getByName<BaseExtension>("android").configuration()

val defaultTmdbApiKey: String = (
    System.getenv("TMDB_API_KEY")
        ?: findProperty("TMDB_API_KEY") as? String
        ?: ""
    ).replace("\\", "\\\\").replace("\"", "\\\"")

subprojects {
    apply(plugin = "com.android.library")
    apply(plugin = "kotlin-android")
    apply(plugin = "com.lagradost.cloudstream3.gradle")

    cloudstream {
        // En GitHub Actions, GITHUB_REPOSITORY apunta automáticamente a tu usuario/repo.
        setRepo(System.getenv("GITHUB_REPOSITORY") ?: "user/repo")
    }

    android {
        namespace = "com.catalogos.${project.name.lowercase()}"

        defaultConfig {
            minSdk = 21
            compileSdkVersion(35)
            targetSdk = 35
            buildConfigField("String", "TMDB_API_KEY", "\"$defaultTmdbApiKey\"")
        }

        buildFeatures.buildConfig = true

        // CompileDexTask de CloudStream solo empaqueta el output de compileDebugKotlin de cada módulo.
        // Montar CatalogCore como srcDir compartido garantiza cero código duplicado y .cs3 autónomos.
        sourceSets {
            getByName("main") {
                java.srcDir(rootProject.file("CatalogCore/src/main/kotlin"))
            }
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_1_8
            targetCompatibility = JavaVersion.VERSION_1_8
        }

        tasks.withType<KotlinJvmCompile> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_1_8)
                freeCompilerArgs.addAll(
                    "-Xno-call-assertions",
                    "-Xno-param-assertions",
                    "-Xno-receiver-assertions"
                )
            }
        }
    }

    dependencies {
        val cloudstream by configurations
        val implementation by configurations
        val compileOnly by configurations

        cloudstream("com.lagradost:cloudstream3:pre-release")
        compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")

        implementation(kotlin("stdlib"))
        implementation("com.github.Blatzar:NiceHttp:0.4.11")
        implementation("org.jsoup:jsoup:1.18.3")
        // No subir Jackson por encima de 2.13.1 (compatibilidad Android antiguo en CloudStream).
        implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    }
}

task<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
