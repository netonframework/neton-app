pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "neton-app"

providers.gradleProperty("neton.frameworkSource").orNull?.let { includeBuild(it) }
