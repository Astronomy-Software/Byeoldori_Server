package com.project.byeoldori.security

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

    private val ranges: List<Cidr> = CIDRS.map { cidr ->
        val (ip, prefix) = cidr.split("/")
        Cidr(requireNotNull(IpAddresses.parse(ip)) { "잘못된 대역: $cidr" }.address, prefix.toInt())
    }

    /** IP 리터럴(IPv4-mapped IPv6 포함)이 공개 대역 안이면 true. 파싱은 IpAddresses 와 같다(DNS 조회 없음). */
    fun contains(ip: String?): Boolean {
        val addr = IpAddresses.parse(ip)?.address ?: return false
        return ranges.any { it.contains(addr) }
    }
}
