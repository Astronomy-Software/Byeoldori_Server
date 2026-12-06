package com.project.byeoldori.security

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CloudflareIpRangesTest {

    @Test
    fun `공개 대역 안의 IPv4·IPv6 는 포함, 경계 밖은 제외`() {
        assertThat(CloudflareIpRanges.contains("104.16.0.1")).isTrue()
        assertThat(CloudflareIpRanges.contains("104.23.255.255")).isTrue()   // 104.16.0.0/13 끝
        assertThat(CloudflareIpRanges.contains("104.24.0.0")).isTrue()       // 104.24.0.0/14 시작
        assertThat(CloudflareIpRanges.contains("104.28.0.1")).isFalse()      // /14 끝 다음
        assertThat(CloudflareIpRanges.contains("162.159.1.1")).isTrue()      // 162.158.0.0/15
        assertThat(CloudflareIpRanges.contains("173.245.63.255")).isTrue()   // /20 끝
        assertThat(CloudflareIpRanges.contains("173.245.64.0")).isFalse()
        assertThat(CloudflareIpRanges.contains("2606:4700:10::6816:1")).isTrue()
        assertThat(CloudflareIpRanges.contains("2a06:98c7:ffff::1")).isTrue() // 2a06:98c0::/29 끝 쪽
        assertThat(CloudflareIpRanges.contains("2a06:98c8::1")).isFalse()
        // IPv4-mapped IPv6 표기도 같은 주소로 본다
        assertThat(CloudflareIpRanges.contains("::ffff:104.16.0.1")).isTrue()
        assertThat(CloudflareIpRanges.contains("::FFFF:6810:1")).isTrue()   // 104.16.0.1
        assertThat(CloudflareIpRanges.contains("::ffff:1.2.3.4")).isFalse()
    }

    @Test
    fun `일반 사용자 IP·사설 IP·잘못된 값은 제외(호스트 이름은 조회하지 않는다)`() {
        for (ip in listOf("1.2.3.4", "203.0.113.7", "10.0.0.1", "127.0.0.1", "::1", "2001:db8::1",
            "999.16.0.1", "", "  ", "localhost", "cloudflare.com", "beef", "104.16.0.1, 1.2.3.4", null)) {
            assertThat(CloudflareIpRanges.contains(ip)).describedAs(ip.toString()).isFalse()
        }
    }

    @Test
    fun `목록의 모든 대역은 형식이 올바르다(잘못 쓰면 클래스 초기화 때 실패)`() {
        assertThat(CloudflareIpRanges.CIDRS).hasSize(22)
        CloudflareIpRanges.CIDRS.forEach { cidr ->
            assertThat(CloudflareIpRanges.contains(cidr.substringBefore("/"))).describedAs(cidr).isTrue()
        }
    }
}
