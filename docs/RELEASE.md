# Release reproducibility (I-27/I-28)
Toolchain pins: Gradle wrapper 9.9.1, AGP/Kotlin versions in root build.gradle
(Kotlin 1.9.24), JDK 17, Android SDK 34 (release script stamps SDK 36 +
next versionCode). Release: parampi ~/paramauto-release/release.sh builds
signed bundleRelease from main, publishes Play internal only, read-back
verifies, state in state.env. Known skew: Gradle 9.9.1 newer than AGP
expects; do not upgrade one without the other + full test/build verify.
Bus factor: signing/play keys only on parampi (secrets-600), never in git.
