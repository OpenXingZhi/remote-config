plugins {
    kotlin("jvm") version "2.4.20" apply false
}

group = "com.xingzhi"
version = providers.gradleProperty("version").orElse("2.1.0").get()

allprojects {
    group = rootProject.group
    version = rootProject.version

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
