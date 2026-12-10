plugins {
    `java-library`
    application
    `maven-publish`
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.github.naoano0415"
version = "1.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenCentral()
    maven("https://jitpack.io")
    maven("https://repo.opencollab.dev/maven-releases/")
    maven("https://repo.opencollab.dev/maven-snapshots/")
}

val nettyVersion = "4.2.20.Final"
val networkmVersion = "2.0.0"
val webrtcJavaVersion = "1.0.1-sm.1"
val protocolVersion = "e8485f50"

dependencies {
    // Netty 4.2 (aligned with NetworkM 2.0.0)
    api(platform("io.netty:netty-bom:$nettyVersion"))
    api("io.netty:netty-handler")
    api("io.netty:netty-codec-http")

    // EduGeyser NetworkM: NetherNet (WebRTC) + RakNet transports
    api("io.github.sendablemetatype.netty:netty-transport-common:$networkmVersion")
    api("io.github.sendablemetatype.netty:netty-transport-nethernet:$networkmVersion")
    api("io.github.sendablemetatype.netty:netty-transport-raknet:$networkmVersion")

    // WebRTC native libraries (cross-platform single JAR)
    runtimeOnly("io.github.sendablemetatype.webrtc:webrtc-java:$webrtcJavaVersion:windows-x86_64")
    runtimeOnly("io.github.sendablemetatype.webrtc:webrtc-java:$webrtcJavaVersion:linux-x86_64")
    runtimeOnly("io.github.sendablemetatype.webrtc:webrtc-java:$webrtcJavaVersion:linux-aarch64")
    runtimeOnly("io.github.sendablemetatype.webrtc:webrtc-java:$webrtcJavaVersion:macos-x86_64")
    runtimeOnly("io.github.sendablemetatype.webrtc:webrtc-java:$webrtcJavaVersion:macos-aarch64")

    // EduGeyser education-edition-support (CloudburstMC Protocol fork with Education Edition codecs)
    api("com.github.EduGeyser.education-edition-support:common:$protocolVersion")
    api("com.github.EduGeyser.education-edition-support:bedrock-codec:$protocolVersion")
    api("com.github.EduGeyser.education-edition-support:bedrock-connection:$protocolVersion")

    // Xbox Live / Microsoft Account authentication
    api("net.raphimc:MinecraftAuth:5.0.2")

    // JSON & YAML configuration
    api("com.google.code.gson:gson:2.13.1")
    api("org.yaml:snakeyaml:2.4")

    // Logging (SLF4J 2.0 + Logback)
    api("org.slf4j:slf4j-api:2.0.17")
    runtimeOnly("ch.qos.logback:logback-classic:1.5.18")
}

application {
    mainClass.set("com.ee2be.Main")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = "com.github.naoano0415"
            artifactId = "EE2BE"
            from(components["java"])
        }
    }
}

tasks {
    withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(25)
    }

    shadowJar {
        archiveBaseName.set("ee2be-cli")
        archiveClassifier.set("")
        archiveVersion.set("")
        mergeServiceFiles()
        manifest {
            attributes(
                "Main-Class" to "com.ee2be.Main",
                "Enable-Native-Access" to "ALL-UNNAMED"
            )
        }
    }

    build {
        dependsOn(shadowJar)
    }
}
