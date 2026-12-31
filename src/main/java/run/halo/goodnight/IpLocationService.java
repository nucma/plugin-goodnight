package run.halo.goodnight;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * IP 归属地查询：报名时按提交 IP 定位省市，供后台展示与「来自 xx 省市的 xx 来信」署名。
 *
 * <p>走公开接口 ip-api.com（国内可用、无需 key），失败或私网 IP 一律返回空，绝不阻塞报名。
 * 查询放在 boundedElastic 上，带 3 秒超时，网络异常只记日志不影响落库。</p>
 */
@Slf4j
@Component
public class IpLocationService {

    public record Location(String province, String city) {}

    private static final Location EMPTY = new Location("", "");

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .build();
    private final ObjectMapper mapper = new ObjectMapper();

    /** 查询省市；任何异常返回空 Location 并记日志。 */
    public Mono<Location> locate(String ip) {
        if (!usable(ip)) {
            return Mono.just(EMPTY);
        }
        return Mono.fromCallable(() -> fetch(ip))
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(Duration.ofSeconds(3))
            .onErrorResume(error -> {
                log.warn("IP 归属地查询失败（{}）: {}", ip, error.toString());
                return Mono.just(EMPTY);
            });
    }

    /** 单个响应体最多读取的字节数，防止异常大响应占满内存。 */
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;

    private Location fetch(String ip) throws Exception {
        // 改用 HTTPS（ipwho.is 免费且无需 key），不再明文 HTTP 把用户 IP 泄露给第三方链路
        var url = "https://ipwho.is/" + URLEncoder.encode(ip, StandardCharsets.UTF_8)
            + "?lang=zh-CN&fields=success,region,city";
        var request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(3))
            .header("accept", "application/json")
            .GET()
            .build();
        HttpResponse<java.io.InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            // 超时取消订阅时会打断阻塞中的 http.send；这里就地吞掉并清掉中断标记，
            // 避免异常落到已取消的订阅上触发 Reactor onErrorDropped，也避免污染线程池后续任务。
            Thread.interrupted();
            return EMPTY;
        }
        byte[] body;
        try (var in = response.body()) {
            if (response.statusCode() != 200) {
                return EMPTY;
            }
            body = in.readNBytes(MAX_RESPONSE_BYTES + 1);
        }
        if (body.length > MAX_RESPONSE_BYTES) {
            log.warn("IP 归属地响应超过大小上限，已忽略");
            return EMPTY;
        }
        Map<?, ?> json = mapper.readValue(new String(body, StandardCharsets.UTF_8), Map.class);
        if (!Boolean.TRUE.equals(json.get("success"))) {
            return EMPTY;
        }
        var province = nz(json.get("region"));
        var city = nz(json.get("city"));
        return new Location(province, city);
    }

    private static boolean usable(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        var value = ip.trim();
        if (value.equalsIgnoreCase("unknown")) {
            return false;
        }
        try {
            var addr = java.net.InetAddress.getByName(value);
            if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
                return false;
            }
            byte[] b = addr.getAddress();
            if (b.length == 4) {
                int first = b[0] & 0xff;
                int second = b[1] & 0xff;
                if (first == 0 || first == 10 || first == 127 || first >= 224
                    || (first == 100 && second >= 64 && second <= 127)
                    || (first == 169 && second == 254)
                    || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && second == 168)) {
                    return false;
                }
            } else if (b.length == 16) {
                if ((b[0] & 0xfe) == 0xfc) {
                    return false; // IPv6 ULA
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String nz(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
