plugins { application }

repositories { mavenCentral() }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
application { mainClass = "com.dignifi.peach.Main" }

dependencies {
    implementation("info.picocli:picocli:4.6.1")
    implementation("org.apache.commons:commons-csv:1.14.1")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.3")
    implementation("software.amazon.awssdk:sqs:2.29.52") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
    }
    implementation("org.slf4j:slf4j-simple:2.0.16")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }

val fatJar by tasks.registering(Jar::class) {
    archiveFileName.set("peach-migration-email-script.jar")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    manifest { attributes["Main-Class"] = application.mainClass.get() }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    from({ configurations.runtimeClasspath.get().map { zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "module-info.class")
}
tasks.assemble { dependsOn(fatJar) }
