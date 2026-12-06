package com.project.byeoldori.security

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * IP 문자열 파싱·정규화. 레이트리밋 Redis 키, Cloudflare 대역 검사, 프록시 신뢰 판단이 모두 이것을 쓴다.
 *
 * - IP 리터럴만 받는다. 호스트 이름처럼 보이는 값은 null(InetAddress 가 DNS 를 조회하지 않도록).
 * - IPv4-mapped IPv6(::ffff:1.2.3.4)는 IPv4 로 바꾼다. 같은 주소가 표기만 달라 다른 키·다른 판정이 되지 않게 한다.
 * - 정규화 표기: IPv4 는 점 표기, IPv6 는 Java 의 전체 표기(예: 2606:4700:0:0:0:0:0:1, zone 없음).
 */
object IpAddresses {
    private val IPV4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    // IPv6 는 16진수·콜론, 끝에 IPv4 점 표기(::ffff:1.2.3.4)까지 허용
    private val IPV6 = Regex("^[0-9A-Fa-f:]+(\\d{1,3}(\\.\\d{1,3}){3})?$")

    fun parse(raw: String?): InetAddress? {
        val ip = raw?.trim()?.removeSurrounding("[", "]")
        if (ip.isNullOrEmpty()) return null
        IPV4.matchEntire(ip)?.let { m ->
            val octets = m.groupValues.drop(1).map { it.toInt() }
            if (octets.any { it > 255 }) return null
            return InetAddress.getByAddress(octets.map { it.toByte() }.toByteArray())
        }
        // ':' 가 있는 문자열은 InetAddress 가 IPv6 리터럴로만 해석한다(틀리면 예외, DNS 조회 없음)
        if (!ip.contains(':') || !IPV6.matches(ip)) return null
        val addr = try {
            InetAddress.getByName(ip)
        } catch (e: Exception) {
            return null
        }
        return when (addr) {
            is Inet4Address -> addr   // Java 가 ::ffff:a.b.c.d 를 IPv4 로 돌려준다
            is Inet6Address -> mappedV4(addr) ?: addr   // 정규식이 '%'(zone)를 받지 않으므로 zone 없는 주소다
            else -> null
        }
    }

    /** 정규화한 문자열. 파싱할 수 없으면 null. */
    fun normalize(raw: String?): String? = parse(raw)?.hostAddress

    /**
     * 전달 헤더를 믿어도 되는 바로 앞 접속자인지(nginx·도커 브리지).
     * 운영은 앱 포트를 127.0.0.1 에만 열고 nginx 가 앞에 있다. 루프백·사설 대역이 아닌 곳에서 직접 붙은 요청은
     * X-Forwarded-For 같은 헤더를 스스로 쓸 수 있으므로 믿지 않는다.
     */
    fun isTrustedProxyPeer(raw: String?): Boolean {
        val addr = parse(raw) ?: return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress) return true    // 127/8, ::1, 10/8, 172.16/12, 192.168/16
        if (addr is Inet6Address) {
            val first = addr.address[0].toInt() and 0xFF
            return first and 0xFE == 0xFC                                      // fc00::/7 (ULA)
        }
        return false
    }

    private fun mappedV4(addr: Inet6Address): Inet4Address? {
        val b = addr.address
        val mapped = (0 until 10).all { b[it].toInt() == 0 } && b[10].toInt() == -1 && b[11].toInt() == -1
        return if (mapped) InetAddress.getByAddress(b.copyOfRange(12, 16)) as Inet4Address else null
    }
}
