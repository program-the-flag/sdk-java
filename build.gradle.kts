plugins {
    `java-library`
    application
    `maven-publish`
}

group = "game.programtheflag"
version = "0.1.0"

application {
    mainClass.set("game.programtheflag.PracticeExample")
    applicationName = "ptf-practice-example"
}

// Build each controller separately so edits to one never affect the other.
fun registerBot(sourceName: String, controller: String, prepareTask: String, outputDir: String): SourceSet {
    val bot = sourceSets.create(sourceName) {
        java.srcDirs("bot", "scripts")
        java.include(controller, "Starter.java")
        compileClasspath += sourceSets.main.get().output + configurations.runtimeClasspath.get()
    }
    val botJar = tasks.register<Jar>("${sourceName}Jar") {
        archiveFileName.set("${sourceName}.jar")
        destinationDirectory.set(layout.buildDirectory.dir(sourceName))
        from(bot.output)
    }
    tasks.register<Sync>(prepareTask) {
        into(layout.buildDirectory.dir(outputDir))
        from(tasks.jar, botJar, configurations.runtimeClasspath)
    }
    return bot
}

val starter = registerBot("starter", "Controller.java", "prepareBot", "ptf-bot")
registerBot("buildYourBot", "controller-build-your-bot.java", "prepareBuildYourBot", "ptf-build-your-bot")

tasks.register<JavaExec>("localPractice") {
    classpath = starter.runtimeClasspath + sourceSets.main.get().runtimeClasspath
    mainClass.set("Starter")
}

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
    withSourcesJar()
    withJavadocJar()
}

dependencies {
    api(platform("com.fasterxml.jackson:jackson-bom:2.23.0"))
    api("com.fasterxml.jackson.core:jackson-databind")
    implementation("org.msgpack:msgpack-core:0.9.12")
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    implementation("org.java-websocket:Java-WebSocket:1.6.0")
}

dependencyLocking {
    lockAllConfigurations()
}

tasks.javadoc {
    (options as StandardJavadocDocletOptions).addBooleanOption("Werror", true)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<Sync>("copyRuntimeDependencies") {
    group = "verification"
    description = "Stage the locked runtime JARs for a local dependency advisory scan."
    from(configurations.runtimeClasspath)
    include("*.jar")
    into(layout.buildDirectory.dir("dependency-audit"))
}

val standaloneFixtures = file("fixtures")
sourceSets.test {
    resources.srcDir(if (standaloneFixtures.isDirectory) standaloneFixtures else file("../../protocol/fixtures"))
}

publishing {
    publications {
        create<MavenPublication>("sdk") {
            from(components["java"])
            pom {
                name.set("Program the Flag Java SDK")
                description.set("HTTP and WebSocket client for Program the Flag")
                url.set("https://github.com/program-the-flag/sdk-java")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/license/mit")
                    }
                }
                scm {
                    url.set("https://github.com/program-the-flag/sdk-java")
                    connection.set("scm:git:https://github.com/program-the-flag/sdk-java.git")
                }
                developers {
                    developer {
                        id.set("program-the-flag")
                        name.set("Program the Flag maintainers")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "staging"
            url = layout.buildDirectory.dir("maven-staging").get().asFile.toURI()
        }
    }
}

val sdkLicense = file("LICENSE").takeIf { it.isFile } ?: file("../export/LICENSE")
tasks.withType<Jar>().configureEach {
    from("API.md") {
        into("META-INF")
    }
    from(sdkLicense) {
        into("META-INF")
    }
}

tasks.register<JavaExec>("practice-example") {
    group = "application"
    description = "Run the circle-driving tutorial in a hosted Practice arena."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    standardInput = System.`in`
}

tasks.register<JavaExec>("how-to-play-demo") {
    group = "application"
    description = "Pair a runner with the browser's How to Play capture demo."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("game.programtheflag.HowToPlayDemo")
}
