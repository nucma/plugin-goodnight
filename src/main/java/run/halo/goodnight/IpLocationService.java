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

    private Location fetch(String ip) throws Exception {
        var url = "http://ip-api.com/json/" + URLEncoder.encode(ip, StandardCharsets.UTF_8)
            + "?lang=zh-CN&fields=status,regionName,city";
        var request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(3))
            .GET()
            .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            // 超时取消订阅时会打断阻塞中的 http.send；这里就地吞掉并清掉中断标记，
            // 避免异常落到已取消的订阅上触发 Reactor onErrorDropped，也避免污染线程池后续任务。
            Thread.interrupted();
            return EMPTY;
        }
        if (response.statusCode() != 200) {
            return EMPTY;
        }
        Map<?, ?> json = mapper.readValue(response.body(), Map.class);
        if (!"success".equals(String.valueOf(json.get("status")))) {
            return EMPTY;
        }
        var province = nz(json.get("regionName"));
        var city = nz(json.get("city"));
        return new Location(province, city);
    }

    private static boolean usable(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        var value = ip.trim();
        // 私网/回环/未取得真实 IP 时不查，避免无意义请求。
        return !(value.startsWith("127.") || value.startsWith("10.")
            || value.startsWith("192.168.") || value.startsWith("0.")
            || value.equalsIgnoreCase("unknown"));
    }

    private static String nz(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
