plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.spring") version "2.2.21"
    kotlin("kapt")
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("maven-publish")
}

group = "com.gcsoftware.mtm"
version = "2.0.0"
description = "Multi-tenancy Manager Reactor Core"

java {
    withSourcesJar()
    withJavadocJar()
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    // Spring Boot Starters
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    // Bancos: a aplicação traz o starter e o driver do banco que usa. Se viessem com a lib,
    // uma aplicação Mongo subiria o R2DBC do Boot (e falharia sem URL), e vice-versa.
    compileOnly("org.springframework.boot:spring-boot-starter-data-r2dbc")
    compileOnly("org.springframework.boot:spring-boot-starter-data-mongodb-reactive")
    testImplementation("org.springframework.boot:spring-boot-starter-data-r2dbc")
    testImplementation("org.springframework.boot:spring-boot-starter-data-mongodb-reactive")

    // Annotation Processor
    kapt("org.springframework.boot:spring-boot-configuration-processor")

    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")

    // Kotlin & Coroutines
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlin:kotlin-stdlib")
    implementation("io.projectreactor.kotlin:reactor-kotlin-extensions")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactive")

    // Database Drivers & SPI (idem: vêm da aplicação)
    compileOnly("io.r2dbc:r2dbc-spi")
    compileOnly("io.r2dbc:r2dbc-pool")
    compileOnly("org.mongodb:mongodb-driver-reactivestreams")
    testImplementation("io.r2dbc:r2dbc-pool")
    testRuntimeOnly("org.postgresql:r2dbc-postgresql")
    testRuntimeOnly("io.asyncer:r2dbc-mysql")

    // JSON & HTTP Client
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.slf4j:slf4j-api")

    // --- TEST DEPENDENCIES ---
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webflux-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    testImplementation("io.projectreactor:reactor-test")
    // Postgres de verdade nos testes, sem Docker (binarios embutidos)
    testImplementation("io.zonky.test:embedded-postgres:2.1.0")
    testImplementation("io.mockk:mockk:1.13.8")

    testImplementation(platform("org.testcontainers:testcontainers-bom:1.20.4"))

    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.testcontainers:mongodb")
    testImplementation("org.testcontainers:mysql")

    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// É uma biblioteca: o jar publicado é o jar comum, sem classificador. O plugin do Spring Boot
// trocaria o jar por um executável e publicaria o comum como "-plain".
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") { enabled = false }
tasks.named<Jar>("jar") {
    enabled = true
    archiveClassifier.set("")
}

publishing {
    publications {
        create<MavenPublication>("gpr") {
            groupId = "com.gcsoftware.mtm"
            artifactId = "mtm-core-reactor"
            version = project.version.toString()

            from(components["java"])
        }
    }

    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/gabrielcpdev/mtm-core-reactor")
            credentials {
                username = project.findProperty("gpr.user")?.toString() ?: System.getenv("GITHUB_ACTOR")
                password = project.findProperty("gpr.token")?.toString() ?: System.getenv("GITHUB_TOKEN")
            }
        }
    }
}