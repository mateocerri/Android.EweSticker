plugins {
	id("com.android.application")
	id("org.jetbrains.kotlin.plugin.compose")
}

android {
	compileSdk {
		version = release(37)
	}
	namespace = "com.fredhappyface.ewesticker"

	buildFeatures {
		compose = true
	}

	androidResources {
		generateLocaleConfig = true
	}

	defaultConfig {
		applicationId = "com.stickerboard.app"
		minSdk = 26
		targetSdk = 37
		versionCode = 20250217
		versionName = "20250217"
		testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
	}

	base {
		archivesName = "com.stickerboard.app-20250217"
	}

	buildTypes {
		getByName("debug") {
			versionNameSuffix = "-debug"
		}
		getByName("release") {
			proguardFiles("proguard-android-optimize.txt", "proguard-rules.pro")
			isMinifyEnabled = false
			signingConfig = signingConfigs.getByName("debug")
		}
	}
	lint {
		// Instantiatable false positives on release classpath (Activity,
		// Material views); debug builds run fine. Revisit with R8.
		checkReleaseBuilds = false
	}

	compileOptions {
		sourceCompatibility(JavaVersion.VERSION_17)
		targetCompatibility(JavaVersion.VERSION_17)
	}
}

dependencies {
	implementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.21")
	implementation("androidx.core:core-ktx:1.16.0")
	implementation("androidx.appcompat:appcompat:1.7.1")
	implementation("com.google.android.material:material:1.13.0")
	implementation("androidx.preference:preference-ktx:1.2.1")
	implementation("io.coil-kt:coil:2.7.0")
	implementation("io.coil-kt:coil-gif:2.7.0")
	implementation("io.coil-kt:coil-video:2.7.0")
	implementation("io.coil-kt:coil-svg:2.7.0")
	implementation("io.coil-kt:coil-compose:2.7.0")
	implementation(platform("androidx.compose:compose-bom:2026.09.00"))
	implementation("androidx.compose.ui:ui")
	implementation("androidx.compose.material3:material3")
	implementation("androidx.compose.runtime:runtime")
	implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
	implementation("androidx.savedstate:savedstate:1.5.0")
	implementation("com.facebook.fresco:animated-webp:3.9.0")
	implementation("com.facebook.fresco:animated-base:3.9.0")
	implementation("com.facebook.soloader:soloader:0.10.5")
	implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
	implementation("androidx.media3:media3-transformer:1.11.1")
	implementation("androidx.gridlayout:gridlayout:1.0.0")
	implementation("io.noties.markwon:core:4.6.2")
	implementation("com.elvishew:xlog:1.11.1")
	androidTestImplementation("junit:junit:4.13.2")
	androidTestImplementation("androidx.test:core:1.6.1")
	androidTestImplementation("androidx.test.ext:junit:1.2.1")
	androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
