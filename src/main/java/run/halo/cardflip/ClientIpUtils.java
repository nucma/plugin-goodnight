package run.halo.cardflip;

import org.springframework.web.reactive.function.server.ServerRequest;

/**
 * 抽卡侧客户端 IP 解析：统一复用晚安计划的 {@link run.halo.goodnight.ClientIpUtils}，
 * 保证 IPv6 规范化、回环地址与反代信任边界判定全站同一口径。
 */
public final class ClientIpUtils {

    private ClientIpUtils() {
    }

    public static String of(ServerRequest request) {
        return run.halo.goodnight.ClientIpUtils.of(request);
    }
}
