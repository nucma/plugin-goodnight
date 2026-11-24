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
        Object nativeRequest = null;
        try {
            var method = request.getClass().getMethod("getNativeRequest");
            // Spring 7 的 ReactorServerHttpRequest 是 package-private 类；其 public 方法从
            // 插件包直接反射调用会抛 IllegalAccessException，必须放开访问才能拿到原生请求。
            method.setAccessible(true);
            nativeRequest = method.invoke(request);
        } catch (Throwable ignored) {
            // 测试替身可能没有原生请求访问器，回落到 Spring 包装后的地址。
        }
        if (nativeRequest instanceof reactor.netty.http.server.HttpServerRequest nettyRequest) {
            SocketAddress address = nettyRequest.connectionRemoteAddress();
            if (address instanceof InetSocketAddress inetSocketAddress
                && inetSocketAddress.getAddress() != null) {
                return inetSocketAddress;
            }
        }
        if (request instanceof reactor.netty.http.server.HttpServerRequest nettyRequest) {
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

    private static boolean isTrustedProxy(InetSocketAddress remoteAddress) {
        InetAddress address = remoteAddress.getAddress();
        return address.isAnyLocalAddress() || address.isLoopbackAddress()
            || address.isLinkLocalAddress() || address.isSiteLocalAddress()
            || (address.getAddress().length == 16 && (address.getAddress()[0] & 0xfe) == 0xfc);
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
        return value.toLowerCase(Locale.ROOT);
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
