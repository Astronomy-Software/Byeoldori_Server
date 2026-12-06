plugins {
	kotlin("jvm") version "2.2.21"
	kotlin("plugin.spring") version "2.2.21"
	id("org.springframework.boot") version "3.4.3"
	id("io.spring.dependency-management") version "1.1.7"
	kotlin("plugin.jpa") version "2.2.21"
}

springBoot {
    mainClass.set("com.project.byeoldori.ByeoldoriApplicationKt")
}

group = "com.project"
version = "0.0.1-SNAPSHOT"

// Spring Boot 3.4.3 이 고정한 Testcontainers 1.20.5 는 Docker Engine 29(최소 API 1.44)에 접속하지 못한다.
// GitHub 러너가 Docker 29 로 오른 뒤 CI 의 contextLoads 가 DockerClientProviderStrategy 오류로 깨져 1.21.4 로 올린다.
extra["testcontainers.version"] = "1.21.4"
// Spring Boot 3.4 의존성 관리는 Kotlin 1.9.25 를 고르므로, 플러그인과 같은 버전으로 맞춘다(Boot 4 는 Kotlin 2.2 이상이 필요하다)
extra["kotlin.version"] = "2.2.21"

// Spring Boot 3.4.3 이 관리하는 Tomcat(10.1.36) 대신 같은 10.1 계열의 최신 패치 버전을 쓴다.
// Spring Boot 를 올려 이 버전보다 새 Tomcat 이 관리되면 이 줄을 지운다.
extra["tomcat.version"] = "10.1.62"
java {
	sourceCompatibility = JavaVersion.VERSION_21
	targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
	// Kotlin 2.2 에서 kotlinOptions DSL 은 오류가 된다 → compilerOptions 로 같은 값을 준다
	compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
}


configurations {
	compileOnly {
		extendsFrom(configurations.annotationProcessor.get())
	}
}

repositories {
	mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-client")
    implementation("org.springframework.boot:spring-boot-starter-quartz")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    implementation("org.springframework.boot:spring-boot-starter-cache")
    implementation("org.flywaydb:flyway-mysql")
    implementation("org.springframework.boot:spring-boot-starter-data-redis-reactive")
    implementation("org.springframework.boot:spring-boot-starter-data-mongodb")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("io.projectreactor.kotlin:reactor-kotlin-extensions")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-api:2.7.0")
    implementation("org.hibernate.validator:hibernate-validator")
    implementation("jakarta.validation:jakarta.validation-api")
    runtimeOnly("com.mysql:mysql-connector-j")
    implementation("com.google.cloud.sql:mysql-socket-factory-connector-j-8:1.19.1")
    implementation("com.google.cloud:google-cloud-storage:2.43.1")
    implementation("com.google.protobuf:protobuf-java:3.25.5")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:mysql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    implementation("io.github.cdimascio:dotenv-java:3.2.0")


    //jwt 토큰 관련 라이브러리
    implementation("io.jsonwebtoken:jjwt-api:0.11.5")
    implementation("io.jsonwebtoken:jjwt-impl:0.11.5")
    implementation("io.jsonwebtoken:jjwt-jackson:0.11.5")

    testImplementation("org.mockito:mockito-core")
    testImplementation("org.mockito:mockito-junit-jupiter")

    testImplementation("com.h2database:h2")

    // 이미지 썸네일 생성 (EXIF 스트리핑 포함)
    implementation("net.coobird:thumbnailator:0.4.20")
    // JDK ImageIO 에는 WebP 리더가 없어 WebP 업로드가 헤더 검사에서 항상 거부됐다 → ImageIO 플러그인으로 추가(순수 자바)
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.12.0")

    // 구조화 로깅 (JSON 출력)
    implementation("net.logstash.logback:logstash-logback-encoder:7.4")

    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    implementation("org.springframework.boot:spring-boot-starter-mail")
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")

    // 달의 위상과 고도 계산을 위한 라이브러리
    implementation("org.apache.commons:commons-math3:3.6.1")

    // 별지도 AI 도우미(Claude API). 버전은 공개된 지 14일이 지난 것 중 가장 새것을 쓴다
    implementation("com.anthropic:anthropic-java:3.12.0")

}

kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict")
	}
}

allOpen {
	annotation("jakarta.persistence.Entity")
	annotation("jakarta.persistence.MappedSuperclass")
	annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
	useJUnitPlatform()
}