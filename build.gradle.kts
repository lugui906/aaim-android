plugins {
    // Kotlin >= 2.3 is mandatory here: Ktor 3.6.0 / kotlinx-serialization 1.11
    // publish 2.3.0 metadata, which an older compiler refuses to read.
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.3.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.21" apply false
}