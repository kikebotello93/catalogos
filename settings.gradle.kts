rootProject.name = "CatalogosCloudStream"

// CatalogCore se incluye como srcDir compartido desde build.gradle.kts, no como plugin .cs3 separado.
val disabled = listOf("CatalogCore")

File(rootDir, ".").eachDir { dir ->
    if (!disabled.contains(dir.name) && File(dir, "build.gradle.kts").exists()) {
        include(dir.name)
    }
}

fun File.eachDir(block: (File) -> Unit) {
    listFiles()?.filter { it.isDirectory }?.forEach { block(it) }
}
