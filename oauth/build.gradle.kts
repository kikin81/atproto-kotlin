plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.dokka)
    alias(libs.plugins.vanniktech.maven.publish)
}

val isMacHost = System.getProperty("os.name").lowercase().contains("mac")

kotlin {
    jvmToolchain(17)
    jvm {
        testRuns["test"].executionTask.configure { useJUnitPlatform() }
    }
    if (isMacHost) {
        iosX64()
        iosArm64()
        iosSimulatorArm64()
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":runtime"))
        }
        if (isMacHost) {
            iosMain.dependencies {
                api(libs.cryptography.core)
                implementation(libs.cryptography.provider.apple)
                implementation(libs.cryptography.random)
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
    }
}

dokka {
    dokkaSourceSets.configureEach {
        includes.from("MODULE.md")
    }
}

mavenPublishing {
    configure(com.vanniktech.maven.publish.KotlinMultiplatform(javadocJar = com.vanniktech.maven.publish.JavadocJar.Dokka("dokkaGenerateModuleHtml")))
    publishToMavenCentral(automaticRelease = true)
    signAllPublications()

    pom {
        name.set("oauth")
        description.set(
            "AT Protocol OAuth 2.0 module for the Kotlin SDK. Implements " +
                "PAR + PKCE + DPoP for public clients (mobile/desktop), with " +
                "transparent session refresh and a DpopAuthProvider that plugs " +
                "into XrpcClient.",
        )
        url.set("https://github.com/kikin81/atproto-kotlin")
        licenses {
            license {
                name.set("MIT")
                url.set("https://opensource.org/licenses/MIT")
            }
        }
        developers {
            developer {
                id.set("kikin81")
                name.set("Francisco Velazquez")
                url.set("https://github.com/kikin81")
            }
        }
        scm {
            url.set("https://github.com/kikin81/atproto-kotlin")
            connection.set("scm:git:git://github.com/kikin81/atproto-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/kikin81/atproto-kotlin.git")
        }
    }
}

publishing {
    // The original oauth coordinate was JVM-only. POM-only consumers still need
    // those classes; Gradle selects its own variant via the unchanged module metadata.
    publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach {
        val jvmGroup = groupId
        val jvmArtifact = "$artifactId-jvm"
        val jvmVersion = version
        pom.withXml {
            val dependencies = (asNode().get("dependencies") as groovy.util.NodeList).single() as groovy.util.Node
            dependencies.children().clear()
            dependencies.appendNode("dependency").apply {
                appendNode("groupId", jvmGroup)
                appendNode("artifactId", jvmArtifact)
                appendNode("version", jvmVersion)
                appendNode("scope", "compile")
            }
        }
    }

    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/kikin81/atproto-kotlin")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                    ?: providers.gradleProperty("gpr.user").orNull
                password = System.getenv("GITHUB_TOKEN")
                    ?: providers.gradleProperty("gpr.key").orNull
            }
        }
    }
}
