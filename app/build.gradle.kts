import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("com.google.devtools.ksp") version "2.3.14"
}

val m1Keystore = providers.environmentVariable("CRAFTPLAN_M1_KEYSTORE").orNull
val m1Password = providers.environmentVariable("CRAFTPLAN_M1_KEYSTORE_PASSWORD").orNull
val m1VersionCode = providers.environmentVariable("CRAFTPLAN_M1_VERSION_CODE").orNull
val configureM1 = listOf(m1Keystore, m1Password, m1VersionCode).any { it != null }
val verifiedM1VersionCode = if (configureM1) {
    require(!m1Keystore.isNullOrBlank() && file(m1Keystore).isFile) { "CraftPlan M1 keystore is missing." }
    require(!m1Password.isNullOrBlank()) { "CraftPlan M1 keystore password is missing." }
    requireNotNull(m1VersionCode?.toIntOrNull()?.takeIf { it in 1_001..2_100_000_000 }) {
        "CraftPlan M1 version code is missing or outside the supported range."
    }
} else null
val m1BuildNumber = providers.environmentVariable("CRAFTPLAN_M1_BUILD_NUMBER").orNull
val verifiedBuildNumber = m1BuildNumber?.let {
    requireNotNull(it.toIntOrNull()?.takeIf { number ->
        number in 1..2_099_999_000 && verifiedM1VersionCode == 1000 + number
    }) { "CraftPlan build number must match the signed M1 run." }
}
// Android instrumentation sources/dependencies are opt-in, never part of ordinary APK builds.
val androidQaEnabled = providers.gradleProperty("craftplanAndroidQa").orNull == "true"
val jvmCoverageEnabled = providers.gradleProperty("craftplanJvmCoverage").orNull == "true"
val isolatedM2TabletQa = providers.gradleProperty("craftplanM2TabletQa").orNull == "true"
val isolatedM2StandardQa = providers.gradleProperty("craftplanM2StandardQa").orNull == "true"
require(!isolatedM2StandardQa || (androidQaEnabled && !isolatedM2TabletQa && !configureM1 && !jvmCoverageEnabled)) {
    "M2 standard QA requires isolated Android QA, without stress QA, M1 signing, or coverage."
}
// Only the startup/write-window protections, in a disposable ordinary-style APK.
val isolatedM2StartupQa = providers.gradleProperty("craftplanM2StartupQa").orNull == "true"
require(!isolatedM2StartupQa || (androidQaEnabled && !isolatedM2TabletQa && !isolatedM2StandardQa &&
    !configureM1 && !jvmCoverageEnabled)) {
    "M2 startup QA is an isolated instrumentation build without other QA profiles."
}
// Explicit integrated trial, updating the same ordinary-style QA package.
val isolatedM2BackupCandidateQa = providers.gradleProperty("craftplanM2BackupCandidateQa").orNull == "true"
require(!isolatedM2BackupCandidateQa || isolatedM2StartupQa) {
    "The integrated M2 backup candidate requires isolated startup QA."
}
// Same candidate identity and storage, with only new backup operations hidden.
val isolatedM2BackupRecoveryOnlyQa = providers.gradleProperty("craftplanM2BackupRecoveryOnlyQa").orNull == "true"
require(!isolatedM2BackupRecoveryOnlyQa || isolatedM2BackupCandidateQa) {
    "Recovery-only verification uses the exact isolated M2 backup workspace."
}
// Disposable identity shared only with the M1 migration rehearsal variant.
val isolatedM1M2UpgradeQa = providers.gradleProperty("craftplanM1M2UpgradeQa").orNull == "true"
require(!isolatedM1M2UpgradeQa || isolatedM2BackupRecoveryOnlyQa) {
    "The signed-upgrade rehearsal requires the isolated recovery-only candidate."
}
// The SAF fixture should not appear in the system picker during other QA.
val slowBackupProviderQa = providers.gradleProperty("craftplanSlowBackupProviderQa").orNull == "true"
require(!slowBackupProviderQa || isolatedM2StandardQa || isolatedM2BackupCandidateQa) {
    "The synthetic document provider is only available in isolated M2 backup instrumentation."
}
// One-off, isolated release verification; never changes the normal M1 identity.
val releaseCheck = providers.gradleProperty("craftplanReleaseCheck").orNull == "true"
require(!releaseCheck || (!configureM1 && !androidQaEnabled && !jvmCoverageEnabled && !isolatedM2StandardQa)) {
    "Release check must not use M1 signing, Android QA or coverage configuration."
}

require(!isolatedM2TabletQa || (androidQaEnabled && !configureM1 && !releaseCheck && !jvmCoverageEnabled)) {
    "M2 tablet QA is a separate unsigned-for-distribution debug package with opt-in Android QA."
}

// An unsigned ordinary-package rehearsal only. Never uses the historical M1 signer
// or debug sources. The version is explicit and must also pass the APK preflight.
val m2InternalVersion = providers.gradleProperty("craftplanM2InternalVersionCode").orNull?.let {
    require(!configureM1 && !androidQaEnabled && !jvmCoverageEnabled && !releaseCheck) {
        "M2 internal rehearsal cannot be combined with M1 signing, release check, coverage or Android QA."
    }
    requireNotNull(it.toIntOrNull()?.takeIf { code -> code in 1267..2_100_000_000 }) {
        "M2 internal versionCode must be greater than 1266 and within Android range."
    }
}

// Deliberate internal tablet activation; never implicit in an ordinary release.
val m2InternalBackups = providers.gradleProperty("craftplanM2InternalBackups").orNull == "true"
require(!m2InternalBackups || (m2InternalVersion ?: 0) >= 1268) {
    "M2 internal backups require a distinct internal version newer than the recovery-only build 1267."
}

val m2InternalOrganization = providers.gradleProperty("craftplanM2InternalOrganization").orNull == "true"
require(!m2InternalOrganization || (m2InternalBackups && (m2InternalVersion ?: 0) >= 1269)) {
    "Integrated M2 organization requires backups and a new internal version (1269 or greater)."
}

android {
    namespace = "cz.craftplan.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "cz.craftplan.app"
        manifestPlaceholders["craftplanLauncherLabel"] = "@string/app_name"
        if (androidQaEnabled) testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.2.0-test"
        buildConfigField("boolean", "ENABLE_STRESS_TOOLS", "false")
        buildConfigField("boolean", "ENABLE_STANDARD_BACKUP_QA", "false")
        buildConfigField("boolean", "ENABLE_M2_STARTUP_QA", "false")
        buildConfigField("boolean", "ENABLE_M2_BACKUP_CANDIDATE_QA", "false")
        buildConfigField("boolean", "ENABLE_M2_BACKUP_RECOVERY_ONLY_QA", "false")
        buildConfigField("boolean", "ENABLE_M1_M2_UPGRADE_QA", "false")
        buildConfigField("boolean", "ENABLE_M2_INTERNAL_RECOVERY", "false")
        buildConfigField("boolean", "ENABLE_M2_INTERNAL_BACKUPS", "false")
        buildConfigField("boolean", "ENABLE_M2_INTERNAL_ORGANIZATION", "false")
        if (isolatedM1M2UpgradeQa) versionCode = 1267
        buildConfigField("boolean", "USE_LEGACY_EDITOR_DEFAULTS", "false")
        buildConfigField("int", "M1_BUILD_NUMBER", "0")
    }

    if (m2InternalVersion != null) {
        buildTypes.getByName("release") {
            signingConfig = null
            versionNameSuffix = when {
                m2InternalOrganization -> "-internal-m2"
                m2InternalBackups -> "-internal-backup"
                else -> "-internal-recovery"
            }
            buildConfigField("boolean", "ENABLE_M2_INTERNAL_RECOVERY", "true")
            buildConfigField("boolean", "ENABLE_M2_INTERNAL_BACKUPS", m2InternalBackups.toString())
            buildConfigField("boolean", "ENABLE_M2_INTERNAL_ORGANIZATION", m2InternalOrganization.toString())
        }
    }

    if (releaseCheck) {
        buildTypes.getByName("release") {
            applicationIdSuffix = ".releasecheck"
            manifestPlaceholders["craftplanLauncherLabel"] = "CraftPlan – kontrolní"
        }
    }

    buildTypes.getByName("debug").apply {
        buildConfigField("boolean", "ENABLE_STRESS_TOOLS", (!isolatedM2StandardQa && !isolatedM2StartupQa).toString())
        if (isolatedM2StartupQa) {
            applicationIdSuffix = ".m2startupqa"
            versionNameSuffix = "-m2-startup-qa"
            manifestPlaceholders["craftplanLauncherLabel"] = "CraftPlan M2 (kontrola startu)"
            buildConfigField("boolean", "ENABLE_M2_STARTUP_QA", "true")
            if (isolatedM2BackupCandidateQa) {
                versionNameSuffix = "-m2-backup-candidate-qa"
                manifestPlaceholders["craftplanLauncherLabel"] = "CraftPlan M2 (ověření obnovy)"
                buildConfigField("boolean", "ENABLE_M2_BACKUP_CANDIDATE_QA", "true")
                if (isolatedM2BackupRecoveryOnlyQa) {
                    versionNameSuffix = "-m2-backup-recovery-only-qa"
                    buildConfigField("boolean", "ENABLE_M2_BACKUP_RECOVERY_ONLY_QA", "true")
                    if (isolatedM1M2UpgradeQa) {
                        applicationIdSuffix = ".m1m2upgradeqa"
                        manifestPlaceholders["craftplanLauncherLabel"] = "CraftPlan QA (M1 → M2)"
                        buildConfigField("boolean", "ENABLE_M1_M2_UPGRADE_QA", "true")
                    }
                }
            }
        }
        if (isolatedM2StandardQa) {
            applicationIdSuffix = ".m2standardqa"
            versionNameSuffix = "-m2-standard-qa"
            manifestPlaceholders["craftplanLauncherLabel"] = "CraftPlan M2 (ověření záloh)"
            buildConfigField("boolean", "ENABLE_STANDARD_BACKUP_QA", "true")
        }
        if (isolatedM2TabletQa) {
            applicationIdSuffix = ".m2qa"
            versionNameSuffix = "-m2-tablet-qa"
            manifestPlaceholders["craftplanLauncherLabel"] = "CraftPlan M2 (test)"
        }
    }
    if (isolatedM2TabletQa) {
        sourceSets.getByName("debug").manifest.srcFile("src/m2TabletQa/AndroidManifest.xml")
    }
    if (isolatedM2StandardQa || isolatedM2BackupCandidateQa) {
        sourceSets.getByName("debug").manifest.srcFile("src/m2StandardQa/AndroidManifest.xml")
    }
    sourceSets.getByName("debug").assets.srcDir("src/stress/assets")
    sourceSets.getByName("debug").kotlin.srcDir("src/stress/java")
    sourceSets.getByName("debug").res.srcDir("src/stress/res")

    if (verifiedM1VersionCode != null) {
        val m1Signing = signingConfigs.create("m1") {
            storeFile = file(requireNotNull(m1Keystore))
            storeType = "PKCS12"
            storePassword = m1Password
            keyAlias = "craftplan-m1"
            keyPassword = m1Password
        }
        val debugBuildType = buildTypes.getByName("debug")
        buildTypes.create("m1") {
            initWith(debugBuildType)
            buildConfigField("int", "M1_BUILD_NUMBER", (verifiedBuildNumber ?: 0).toString())
            signingConfig = m1Signing
            matchingFallbacks += "debug"
        }
        sourceSets.getByName("m1").assets.srcDir("src/stress/assets")
        sourceSets.getByName("m1").kotlin.srcDir("src/stress/java")
        sourceSets.getByName("m1").res.srcDir("src/stress/res")
    }

    // Debug QA keeps its legacy baseline. Set this after signed M1 copies debug.
    buildTypes.getByName("debug").buildConfigField("boolean", "USE_LEGACY_EDITOR_DEFAULTS", (!isolatedM2StandardQa && !isolatedM2StartupQa).toString())
    buildTypes.getByName("debug").enableUnitTestCoverage = jvmCoverageEnabled
    testCoverage {
        jacocoVersion = "0.8.15"
    }

    if (slowBackupProviderQa) {
        sourceSets.getByName("androidTest").manifest.srcFile("src/m2StandardQaTest/AndroidManifest.xml")
        sourceSets.getByName("androidTest").java.srcDir("src/m2StandardQaTest/java")
    }

    if (androidQaEnabled) {
        sourceSets.getByName("androidTest").kotlin.srcDir("src/editorQa/java")
        sourceSets.getByName("androidTest").assets.srcDir("schemas/cz.craftplan.app.DocumentDatabase")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    if (m2InternalVersion != null) {
        beforeVariants(selector().withBuildType("debug")) { it.enable = false }
        onVariants(selector().withBuildType("release")) { variant ->
            variant.outputs.forEach { it.versionCode.set(m2InternalVersion) }
        }
    }
    if (verifiedM1VersionCode != null) {
        onVariants(selector().withBuildType("m1")) { variant ->
            variant.outputs.forEach { it.versionCode.set(verifiedM1VersionCode) }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", file("schemas").absolutePath)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")

    val cameraX = "1.7.0"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.exifinterface:exifinterface:1.4.2")

    implementation("com.google.mlkit:digital-ink-recognition:19.0.0")

    implementation("androidx.room3:room3-runtime:3.0.3")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
    implementation("androidx.sqlite:sqlite-async:2.7.1")
    ksp("androidx.room3:room3-compiler:3.0.3")

    constraints {
        implementation("com.squareup.okhttp3:okhttp:4.12.1")
        implementation("com.squareup.okio:okio:3.6.0")
        implementation("androidx.room:room-runtime:2.8.5") {
            because("Keep ML Kit WorkManager on the Room 2 runtime used before the document database migration")
        }
    }

    testImplementation("junit:junit:4.13.2")
    if (androidQaEnabled) {
        add("androidTestImplementation", "androidx.test:runner:1.7.0")
        add("androidTestImplementation", "junit:junit:4.13.2")
    }
}
