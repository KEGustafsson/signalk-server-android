pluginManagement {
    repositories {
        google()
        // Google's mirror of Maven Central, before Central itself: Central answers build machines
        // "too many requests" at times, which Gradle takes for an error rather than ask the next
        // repository, so builds ended before they began. The files are Central's own, and every one
        // is checked against gradle/verification-metadata.xml, wherever it came from; what the
        // mirror has not got yet is asked of Central.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "CentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "CentralMirror" }   // as above
        mavenCentral()
        // usb-serial-for-android is published only through JitPack, which builds it from its
        // GitHub tag. Only that one group may come from there, so no other dependency can be
        // served from a repository that builds on demand; the checksums are pinned like the rest.
        exclusiveContent {
            forRepository { maven("https://jitpack.io") { name = "JitPack" } }
            filter { includeGroup("com.github.mik3y") }
        }
    }
}
rootProject.name = "SignalKServerAndroid"
include(":app", ":node-runtime")
