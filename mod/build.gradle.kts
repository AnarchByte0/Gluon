allprojects {
    group = property("maven_group")!!
    version = property("mod_version")!!

    repositories {
        mavenCentral()
    }
}
