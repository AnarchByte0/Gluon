plugins {
    java
    // Uncomment in CI with Gradle 9 + Java 25:
    // id("net.neoforged.moddev") version "2.0.78"
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(property("java_version").toString().toInt()))
    }
}

repositories {
    maven("https://maven.neoforged.net/releases/")
}

dependencies {
    implementation(project(":common"))
}

tasks.jar {
    archiveBaseName.set("${property("archives_base_name")}-${property("mod_version")}-neoforge")
    from(project(":common").sourceSets.main.get().output)
}
