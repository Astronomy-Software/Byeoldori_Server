package com.project.byeoldori.security

import jakarta.servlet.ServletRequestWrapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 레이트리밋·조회수 중복 판정에 쓰는 클라이언트 IP. 결과는 IpAddresses.normalize 로 정규화한 문자열이다.
 *
 * 0. 전달 헤더는 바로 앞 접속자(소켓 peer)가 루프백·사설 대역(nginx·도커 브리지)일 때만 믿는다.
 *    운영은 앱 포트를 127.0.0.1 에만 열고 nginx 가 앞에 있다. 그 밖에서 직접 붙은 요청은 헤더를 스스로 쓸 수 있으므로 peer 주소를 쓴다.
 * 1. 웹 프록시(Cloudflare Worker)가 공유 비밀을 맞게 보낸 요청이면 X-Byeoldori-Client-IP(CF-Connecting-IP 값)를 쓴다.
 *    웹 트래픽은 전부 Worker IP 로 들어와서, 이걸 안 보면 웹 사용자 전체가 한 버킷을 같이 쓴다.
 * 2. 그 밖에는 nginx 가 본 IP, 즉 X-Forwarded-For 의 맨 오른쪽 값을 쓴다. 운영 nginx 는
 *    X-Forwarded-For 를 $proxy_add_x_forwarded_for 로 덧붙이므로 맨 오른쪽은 nginx 의 $remote_addr 다.
 *    맨 왼쪽은 클라이언트가 정할 수 있어 믿지 않는다.
 * 3. 비밀(app.proxy.shared-secret)이 비어 있으면 프록시 헤더는 절대 믿지 않는다.
 */
@Component
class ClientIpResolver(
    @Value("\${app.proxy.shared-secret:}") sharedSecret: String
) {

    private val secret: ByteArray? = sharedSecret.trim()
        .takeIf { it.isNotEmpty() }
        ?.toByteArray(StandardCharsets.UTF_8)

    fun resolve(request: HttpServletRequest): String {
        // server.forward-headers-strategy=framework 의 ForwardedHeaderFilter 는 X-Forwarded-For 를 지우고
        // remoteAddr 를 맨 왼쪽 값(또는 클라이언트가 보낸 Forwarded 헤더)으로 바꾼다. 그래서 원본 요청에서 읽는다.
        val raw = originalRequest(request)
        val peer = IpAddresses.normalize(raw.remoteAddr) ?: raw.remoteAddr
        if (!IpAddresses.isTrustedProxyPeer(peer)) return peer

        if (hasProxySecret(raw)) {
            IpAddresses.normalize(raw.getHeader(CLIENT_IP_HEADER))?.let { return it }
        }

        return lastForwardedFor(raw) ?: peer
    }

    /** 웹 프록시(Cloudflare Worker)가 nginx 를 거쳐 공유 비밀을 맞게 보낸 요청인지. 비밀이 설정되지 않았으면 항상 false. */
    fun isFromWebProxy(request: HttpServletRequest): Boolean {
        val raw = originalRequest(request)
        return IpAddresses.isTrustedProxyPeer(raw.remoteAddr) && hasProxySecret(raw)
    }

    private fun hasProxySecret(raw: HttpServletRequest): Boolean {
        val expected = secret ?: return false
        val provided = raw.getHeader(PROXY_SECRET_HEADER) ?: return false
        // 상수 시간 비교
        return MessageDigest.isEqual(expected, provided.trim().toByteArray(StandardCharsets.UTF_8))
    }

    // 맨 오른쪽 값만 본다. 형식이 틀리면 왼쪽으로 넘어가지 않고(클라이언트 값이므로) peer 로 폴백.
    private fun lastForwardedFor(request: HttpServletRequest): String? =
        request.getHeaders("X-Forwarded-For")?.toList().orEmpty()
            .flatMap { it.split(",") }
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() }
            ?.let { IpAddresses.normalize(it) }

    private fun originalRequest(request: HttpServletRequest): HttpServletRequest {
        var current: HttpServletRequest = request
        while (current is ServletRequestWrapper) {
            current = current.request as? HttpServletRequest ?: break
        }
        return current
    }

    companion object {
        const val PROXY_SECRET_HEADER = "X-Byeoldori-Proxy-Secret"
        const val CLIENT_IP_HEADER = "X-Byeoldori-Client-IP"
    }
}
