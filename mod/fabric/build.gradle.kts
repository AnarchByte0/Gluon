plugins {
    java
    // Uncomment in CI with Gradle 9 + Java 25:
    // id("fabric-loom") version "1.10-SNAPSHOT"
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(property("java_version").toString().toInt()))
    }
}

repositories {
    maven("https://maven.fabricmc.net/")
}

dependencies {
    implementation(project(":common"))
}

tasks.jar {
    archiveBaseName.set("${property("archives_base_name")}-${property("mod_version")}-fabric")
    from(project(":common").sourceSets.main.get().output)
}
