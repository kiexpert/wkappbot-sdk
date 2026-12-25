plugins {
    kotlin("jvm") version "2.0.20"
    application
}
repositories { mavenCentral() }
kotlin {
    jvmToolchain(17)

}
kotlin.sourceSets.getByName("main").kotlin.srcDir("native-source")
application { mainClass.set("kr.kivilab.appbot.ui.RankParityMainKt") }
