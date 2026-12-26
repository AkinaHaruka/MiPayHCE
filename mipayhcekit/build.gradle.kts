import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.Zip

plugins {
    id("com.android.library")
    id("maven-publish")
    id("signing")
}

val sdkVersion = findProperty("mipayhcekit.version")
    ?.toString()
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: "1.0.0-SNAPSHOT"

android {
    namespace = "com.akinachan.mipayhce.kit"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

val mavenStagingDir = layout.buildDirectory.dir("maven-staging")

val javadocJar = tasks.register<Jar>("javadocJar") {
    archiveClassifier.set("javadoc")
}

val cleanMavenStaging = tasks.register<Delete>("cleanMavenStaging") {
    delete(mavenStagingDir)
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                artifact(javadocJar)

                groupId = "com.akinachan"
                artifactId = "mipayhcekit"
                version = sdkVersion

                pom {
                    name.set("MiPayHCEKit")
                    description.set("Bidirectional AIDL SDK for extending HCE and Extended HCE services in MiPayHCE.")
                    url.set("https://github.com/AkinaHaruka/MiPayHCE")

                    licenses {
                        license {
                            name.set("GNU General Public License v3.0")
                            url.set("https://www.gnu.org/licenses/gpl-3.0.txt")
                        }
                    }

                    developers {
                        developer {
                            id.set("AkinaHaruka")
                            name.set("AkinaHaruka")
                            url.set("https://github.com/AkinaHaruka")
                        }
                    }

                    scm {
                        connection.set("scm:git:git://github.com/AkinaHaruka/MiPayHCE.git")
                        developerConnection.set("scm:git:ssh://github.com/AkinaHaruka/MiPayHCE.git")
                        url.set("https://github.com/AkinaHaruka/MiPayHCE")
                    }
                }
            }
        }

        repositories {
            maven {
                name = "LocalStaging"
                url = uri(mavenStagingDir)
            }
        }
    }

    signing {
        val signingKey = findProperty("signingInMemoryKey")?.toString()
            ?: System.getenv("SIGNING_GPG_KEY")
        val signingPassword = findProperty("signingInMemoryKeyPassword")?.toString()
            ?: System.getenv("SIGNING_GPG_PASSWORD")
        val signingKeyId = findProperty("signingInMemoryKeyId")?.toString()
            ?: System.getenv("SIGNING_GPG_KEY_ID")
        val requireSigning = System.getenv("CI_REQUIRE_SIGNING").equals("true", ignoreCase = true)

        isRequired = requireSigning || !signingKey.isNullOrBlank()
        if (!signingKey.isNullOrBlank()) {
            if (!signingKeyId.isNullOrBlank()) {
                useInMemoryPgpKeys(signingKeyId, signingKey, signingPassword.orEmpty())
            } else {
                useInMemoryPgpKeys(signingKey, signingPassword.orEmpty())
            }
        }
        sign(publishing.publications["release"])
    }

    tasks.named("publishReleasePublicationToLocalStagingRepository").configure {
        mustRunAfter(cleanMavenStaging)
    }

    tasks.register<Zip>("zipCentralPortalBundle") {
        dependsOn(cleanMavenStaging, "publishReleasePublicationToLocalStagingRepository")
        from(mavenStagingDir)
        exclude("**/maven-metadata.xml*")
        archiveBaseName.set("mipayhcekit")
        archiveVersion.set(sdkVersion)
        archiveClassifier.set("bundle")
        destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    }
}
