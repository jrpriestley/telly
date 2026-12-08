plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}

// ~/Documents syncs to iCloud, which copies busy build files as "name 2" and breaks
// the next build; iCloud leaves folders ending in .nosync alone.
allprojects {
    layout.buildDirectory.set(file("build.nosync"))
}
