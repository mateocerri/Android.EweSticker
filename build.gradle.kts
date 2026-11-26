// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
	id("com.android.application") version "9.5.0" apply false
	id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
}

tasks.register("clean") { delete(layout.buildDirectory) }
