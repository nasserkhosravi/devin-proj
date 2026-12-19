import java.util.Properties
import org.gradle.plugins.signing.Sign

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.vanniktech.maven.publish")
    id("signing")
}

val projProps: MutableMap<String, *> = project.properties
val localProps = Properties().apply {
    load(rootProject.file("local.properties").reader())
}

android {
    namespace = "com.khosravi.devin.shake"
    compileSdk = libs.versions.project.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.project.minSdk.get().toInt()

        buildConfigField("String", "DEVIN_SHAKE_VERSION", "\"${projProps.getStringOrException("POM_VERSION_NAME")}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    buildFeatures {
        buildConfig = true
    }
}

// No dependencies on purpose: the module uses only the Android framework and the Kotlin stdlib,
// so it never changes the host's resolved versions of Devin or OkHttp.
dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}

mavenPublishing {
    coordinates(
        projProps.getStringOrException("POM_GROUP_ID"),
        projProps.getStringOrException("POM_ARTIFACT_ID"),
        projProps.getStringOrException("POM_VERSION_NAME")
    )

    pom {
        name.set(projProps.getStringOrException("POM_NAME"))
        description.set(projProps.getStringOrException("POM_PROJ_DESCRIPTION"))
        url.set(projProps.getStringOrException("POM_PROJ_URL"))
        inceptionYear.set("2026")

        licenses {
            license {
                name.set(projProps.getStringOrException("POM_LICENCE_NAME"))
                url.set(projProps.getStringOrException("POM_LICENCE_URL"))
                distribution.set(projProps.getStringOrException("POM_LICENCE_DIST"))
            }
        }

        developers {
            developer {
                id.set("nasserkhosravi")
                name.set("nasser.khosravi")
                email.set("jobnaserkhosravi@gmail.com")
            }
        }
        scm {
            url.set(projProps.getStringOrException("POM_SCM_URL"))
            connection.set(projProps.getStringOrException("POM_SCM_CONNECTION"))
            developerConnection.set(projProps.getStringOrException("POM_SCM_DEV_CONNECTION"))
        }
    }

    signing {
        // Signing keys are optional here: a machine without them can still publish to its local
        // Maven repository, which needs no signature.
        val signingKeyId = localProps.getProperty("signingKeyId")
        val signingKeyPassword = localProps.getProperty("signingKeyPassword")
        val signingKey = localProps.getProperty("signingKey")
        if (signingKeyId != null && signingKeyPassword != null && signingKey != null) {
            useGpgCmd()
            useInMemoryPgpKeys(
                signingKeyId,
                signingKey,
                signingKeyPassword,
            )
            sign(publishing.publications)
        }
    }

    publishToMavenCentral()
    signAllPublications()
}

// `publishToMavenLocal -PdevinSkipSigning` leaves the local artifact unsigned, for a build
// made without a real signing key (for example a proof of concept).
tasks.withType<Sign>().configureEach {
    onlyIf { !project.hasProperty("devinSkipSigning") }
}


fun Map<String, *>.getStringOrException(name: String) = this.get(name)?.toString()

fun Properties.getStringOrException(name: String): String {
    val value = get(name) ?: throw NoSuchElementException("$name not found")
    return value as String
}
