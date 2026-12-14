buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools.build:gradle:9.5.0")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    }
}
tasks.register<Delete>("clean") {delete(rootProject.layout.buildDirectory)}
