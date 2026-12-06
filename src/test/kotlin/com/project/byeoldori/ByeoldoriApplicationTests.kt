package com.project.byeoldori

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.testcontainers.DockerClientFactory

/**
 * 전체 애플리케이션 컨텍스트가 뜨는지 확인한다(Redis 는 Testcontainers).
 * Docker 가 없는 로컬 PC 에서는 컨텍스트를 2분 가까이 올리다 Docker 를 못 찾아 실패하므로 건너뛴다.
 * CI(환경 변수 CI=true)에서는 Docker 가 없어도 건너뛰지 않고 그대로 실패시킨다(러너의 Docker 문제를 숨기지 않게).
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@ActiveProfiles("test")
@EnabledIf("dockerAvailableOrCi")
class ByeoldoriApplicationTests {

	@Test
	fun contextLoads() {
	}

	companion object {
		@JvmStatic
		fun dockerAvailableOrCi(): Boolean =
			System.getenv("CI").equals("true", ignoreCase = true) || DockerClientFactory.instance().isDockerAvailable
	}
}
