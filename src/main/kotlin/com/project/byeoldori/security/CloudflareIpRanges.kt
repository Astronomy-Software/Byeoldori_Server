package com.project.byeoldori.security

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Cloudflare 가 공개한 IP 대역.
 *
 * 웹은 Cloudflare Workers 에서 돌고, 서버 렌더링(SSR)·프록시가 API 를 부를 때 이 대역에서 나간다.
 * API 도메인 자체는 Cloudflare 프록시를 거치지 않으므로(DNS only) 일반 사용자는 이 대역에서 오지 않는다.
 *
 * 출처: https://www.cloudflare.com/ips-v4 , https://www.cloudflare.com/ips-v6 (2026-12-07 받은 목록).
 * Cloudflare 가 대역을 바꾸면 이 목록도 같이 고친다.
 */
object CloudflareIpRanges {
    val CIDRS: List<String> = listOf(
        // IPv4
        "173.245.48.0/20",
        "103.21.244.0/22",
        "103.22.200.0/22",
        "103.31.4.0/22",
        "141.101.64.0/18",
        "108.162.192.0/18",
        "190.93.240.0/20",
        "188.114.96.0/20",
        "197.234.240.0/22",
        "198.41.128.0/17",
        "162.158.0.0/15",
        "104.16.0.0/13",
        "104.24.0.0/14",
        "172.64.0.0/13",
        "131.0.72.0/22",
        // IPv6
        "2400:cb00::/32",
        "2606:4700::/32",
        "2803:f800::/32",
        "2405:b500::/32",
        "2405:8100::/32",
        "2a06:98c0::/29",
        "2c0f:f248::/32",
    )

    private class Cidr(val network: ByteArray, val prefix: Int) {
        fun contains(addr: ByteArray): Boolean {
            if (addr.size != network.size) return false
            var bits = prefix
            var i = 0
            while (bits > 0) {
                val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
                if ((addr[i].toInt() and mask) != (network[i].toInt() and mask)) return false
                bits -= 8
                i++
            }
            return true
        }
    }

    // ranges 초기화가 toBytes 를 부르므로 정규식을 먼저 둔다(object 프로퍼티는 적힌 순서로 초기화된다)
    private val IPV4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val IPV6 = Regex("^[0-9A-Fa-f:]+$")

    private val ranges: List<Cidr> = CIDRS.map { cidr ->
        val (ip, prefix) = cidr.split("/")
        Cidr(requireNotNull(toBytes(ip)) { "잘못된 대역: $cidr" }, prefix.toInt())
    }

    fun contains(ip: String?): Boolean {
        val addr = toBytes(ip?.trim()) ?: return false
        return ranges.any { it.contains(addr) }
    }

    // IP 리터럴만 바이트로 바꾼다. 호스트 이름처럼 보이는 값은 받지 않는다(InetAddress 가 DNS 를 조회하지 않도록).
    private fun toBytes(ip: String?): ByteArray? {
        if (ip.isNullOrEmpty()) return null
        IPV4.matchEntire(ip)?.let { m ->
            val octets = m.groupValues.drop(1).map { it.toInt() }
            if (octets.any { it > 255 }) return null
            return octets.map { it.toByte() }.toByteArray()
        }
        // ':' 가 있는 문자열은 InetAddress 가 IPv6 리터럴로만 해석한다(틀리면 예외, DNS 조회 없음)
        if (!ip.contains(':') || !IPV6.matches(ip)) return null
        return try {
            (InetAddress.getByName(ip) as? Inet6Address)?.address
        } catch (e: Exception) {
            null
        }
    }
}
