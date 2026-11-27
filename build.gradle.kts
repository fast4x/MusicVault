// MusicVault - app plugin del protocollo "MusicVault" v1.
// Toolchain: AGP 9.2.1 + Chaquopy 17.0.0 (Python 3.13).
// Compose: con il Kotlin built-in di AGP 9 basta il plugin del compilatore
// Compose (stesso schema dell'app host RiPlay, kotlin 2.4.10).
plugins {
    id("com.android.application") version "9.2.1" apply false
    id("com.chaquo.python") version "17.0.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
}
