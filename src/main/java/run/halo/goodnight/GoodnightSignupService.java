package run.halo.goodnight;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** 报名数据查询：供 CSV 导出与后台统计使用。 */
@Component
@RequiredArgsConstructor
public class GoodnightSignupService {

    private final ReactiveExtensionClient client;

    /** 全量报名（导出用，按创建时间排序交给调用方）。 */
    public Mono<List<Signup>> listAllForExport() {
        return client.listAll(Signup.class, null, Sort.unsorted()).collectList();
    }
}
