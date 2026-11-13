plugins {
    kotlin("jvm") version "1.9.25"
    kotlin("plugin.spring") version "1.9.25"
    // 엔티티에 인자 없는 생성자를 만들어 준다. JPA가 행을 객체로 만들 때 필요하다.
    kotlin("plugin.jpa") version "1.9.25"
    // QueryDSL의 Q 클래스를 엔티티에서 만들어 낸다.
    kotlin("kapt") version "1.9.25"
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}
group = "com.ureka"
version = "0.0.1-SNAPSHOT"
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
repositories { mavenCentral() }
// 이미지 스캔(C6)에서 나온 CRITICAL 취약점 조치. Spring Boot 3.5.16이 정한 버전보다 올린다.
// Boot를 올려 같은 버전 이상이 되면 이 두 줄을 지운다. auth·content·ops 세 저장소가 같은 값을 쓴다.
extra["tomcat.version"] = "10.1.61" // 10.1.55 → CVE-2026-55276·65182·65637·65905·68525·53404
extra["netty.version"] = "4.1.139.Final" // 4.1.135.Final → CVE-2026-75595·59901
val queryDslVersion = "5.1.0"
dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    // ON CONFLICT와 advisory lock은 JPA로 표현할 수 없어 JdbcClient를 함께 쓴다.
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("com.querydsl:querydsl-jpa:$queryDslVersion:jakarta")
    kapt("com.querydsl:querydsl-apt:$queryDslVersion:jakarta")
    kapt("jakarta.annotation:jakarta.annotation-api")
    kapt("jakarta.persistence:jakarta.persistence-api")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("com.nimbusds:nimbus-jose-jwt:10.5")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.13")
    runtimeOnly("org.postgresql:postgresql")
    // V14 테스트가 도메인 오류 코드(detail.domain_code)를 읽으려고 PSQLException을 직접 쓴다.
    testImplementation("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
kotlin { compilerOptions { freeCompilerArgs.addAll("-Xjsr305=strict") } }
tasks.withType<Test> {
    useJUnitPlatform()
    // 실패 시 기대값·실제값이 CI 로그에 보이도록 FULL(메시지 포함), 스택은 생략한다.
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStackTraces = false }
}
tasks.bootJar { archiveFileName.set("app.jar") }
tasks.jar { enabled = false }
