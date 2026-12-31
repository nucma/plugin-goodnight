package run.halo.goodnight;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;

import org.springframework.web.reactive.function.server.ServerRequest;

/**
 * 限流 key 用的客户端 IP 解析。
 *
 * <p>Halo 2.27 默认 forward-headers-strategy=native，会把 Spring 的 remoteAddress 改写成
 * XFF 最左值（客户端可伪造）。因此信任边界取 Reactor Netty 的 TCP 层真实对端：
 * 只有真实对端是本机/内网反代时才读 XFF 最右合法 IP；公网直连一律用 TCP 对端地址。
 */
public final class ClientIpUtils {

    private ClientIpUtils() {
    }

    public static String of(ServerRequest request) {
        InetSocketAddress peer = null;
        try {
            peer = connectionRemoteAddress(request.exchange().getRequest());
        } catch (Throwable ignored) {
            // 测试替身可能没有 exchange，回落到 ServerRequest 自带地址。
        }
        if (peer == null) {
            peer = request.remoteAddress().orElse(null);
        }
        return resolve(peer, request.headers()::firstHeader);
    }

    private static InetSocketAddress connectionRemoteAddress(
        org.springframework.http.server.reactive.ServerHttpRequest request) {
        // Spring 官方静态解包：递归穿过 mutate/decorator 包装（Halo native 转发头策略会
        // mutate 请求改写 remoteAddress），拿到最底层 Reactor Netty 原生请求。
        Object nativeRequest = null;
        try {
            nativeRequest = org.springframework.http.server.reactive.ServerHttpRequestDecorator
                .getNativeRequest(request);
        } catch (Throwable ignored) {
            // 测试替身不是 Reactor 请求，回落到 Spring 包装后的地址。
        }
        if (nativeRequest instanceof reactor.netty.http.server.HttpServerRequest nettyRequest) {
            SocketAddress address = nettyRequest.connectionRemoteAddress();
            if (address instanceof InetSocketAddress inetSocketAddress
                && inetSocketAddress.getAddress() != null) {
                return inetSocketAddress;
            }
        }
        return request.getRemoteAddress();
    }

    static String resolve(InetSocketAddress remoteAddress,
        java.util.function.Function<String, String> firstHeader) {
        if (remoteAddress != null && remoteAddress.getAddress() != null) {
            if (isTrustedProxy(remoteAddress)) {
                String forwarded = firstForwardedIp(firstHeader.apply("X-Forwarded-For"));
                if (forwarded != null) {
                    return forwarded;
                }
                String realIp = firstForwardedIp(firstHeader.apply("X-Real-IP"));
                if (realIp != null) {
                    return realIp;
                }
            }
            return remoteAddress.getAddress().getHostAddress();
        }
        return "unknown";
    }

    /**
     * 仅默认信任本机回环/链路本地反代；私网对端不再一律信任（避免反代未覆盖转发头时
     * 内网来源伪造 XFF）。若反代位于其它固定地址，可通过 -Dgoodnight.trustedProxies=10.0.0.1,192.168.1.0/24
     * 或环境变量 GOODNIGHT_TRUSTED_PROXIES 显式放行前缀。
     */
    private static boolean isTrustedProxy(InetSocketAddress remoteAddress) {
        InetAddress address = remoteAddress.getAddress();
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress()) {
            return true;
        }
        String configured = System.getProperty("goodnight.trustedProxies");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("GOODNIGHT_TRUSTED_PROXIES");
        }
        if (configured == null || configured.isBlank()) {
            return false;
        }
        String host = address.getHostAddress();
        for (var raw : configured.split(",")) {
            var prefix = raw.trim();
            if (prefix.isEmpty()) continue;
            if (prefix.endsWith("*")) {
                if (host.startsWith(prefix.substring(0, prefix.length() - 1))) return true;
            } else if (host.equals(prefix) || host.startsWith(prefix.endsWith(".") ? prefix
                : prefix + ".")) {
                return true;
            }
        }
        return false;
    }

    private static String firstForwardedIp(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String[] hops = value.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String normalized = normalizeLiteral(hops[i].trim());
            if (normalized != null) {
                return normalized;
            }
        }
        return null;
    }

    private static String normalizeLiteral(String candidate) {
        if (candidate.isEmpty() || candidate.length() > 45) {
            return null;
        }
        String value = candidate;
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        if (value.indexOf(':') < 0) {
            return normalizeIpv4(value);
        }
        if (value.contains("%") || value.contains(":::")) {
            return null;
        }
        // IPv6 必须真正解析并按规范形式归一（压缩零段/大小写），拒绝 aa:bb 之类的假地址
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean allowed = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
            if (!allowed) {
                return null;
            }
        }
        if (value.indexOf(':') < 2) {
            return null;
        }
        try {
            InetAddress parsed = InetAddress.getByName("[" + value + "]");
            if (!(parsed instanceof java.net.Inet6Address)) {
                return null;
            }
            return parsed.getHostAddress().toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    private static String normalizeIpv4(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        StringBuilder builder = new StringBuilder(15);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            for (int j = 0; j < part.length(); j++) {
                if (part.charAt(j) < '0' || part.charAt(j) > '9') {
                    return null;
                }
            }
            int octet = Integer.parseInt(part);
            if (octet > 255) {
                return null;
            }
            if (i > 0) {
                builder.append('.');
            }
            builder.append(octet);
        }
        return builder.toString();
    }
}
