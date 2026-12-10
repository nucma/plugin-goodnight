package run.halo.goodnight;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

/**
 * 晚安计划插件入口。
 *
 * <p>注册报名实体 Signup 与定时任务模型 GoodnightSchedule；控制器、端点、服务均为
 * Spring 组件，由组件扫描自动注册。</p>
 */
@Slf4j
@Component
public class GoodnightPlugin extends BasePlugin {

    private final SchemeManager schemeManager;

    public GoodnightPlugin(PluginContext pluginContext, SchemeManager schemeManager) {
        super(pluginContext);
        this.schemeManager = schemeManager;
    }

    @Override
    public void start() {
        // 报名按 email/status/school 建索引：后台去重、按状态筛选、按校墙统计都依赖这几列。
        schemeManager.register(Signup.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.email", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : trimToNull(signup.getSpec().getEmail())));
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.status", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : trimToNull(signup.getSpec().getStatus())));
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.school", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : trimToNull(signup.getSpec().getSchool())));
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.deviceId", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : trimToNull(signup.getSpec().getDeviceId())));
        });
        // 旧定时任务配置模型（单例资源，独立发信台兼容用）。
        schemeManager.register(GoodnightSchedule.class);
        // 多条独立定时晚安信任务（后台设置页新增/编辑/删除）。
        schemeManager.register(GoodnightLetter.class, indexSpecs ->
            indexSpecs.add(IndexSpecs.<GoodnightLetter, String>single("spec.sendAt", String.class)
                .indexFunc(letter -> letter.getSpec() == null ? null : trimToNull(letter.getSpec().getSendAt()))));
        // 退订记录：按邮箱建索引，发信前批量排除。
        schemeManager.register(Unsubscribe.class, indexSpecs ->
            indexSpecs.add(IndexSpecs.<Unsubscribe, String>single("spec.email", String.class)
                .indexFunc(u -> u.getSpec() == null ? null : trimToNull(u.getSpec().getEmail()))));
        // 候补通知名单：按邮箱建索引；与报名表完全独立，不占名额。
        schemeManager.register(GoodnightWaitlist.class, indexSpecs ->
            indexSpecs.add(IndexSpecs.<GoodnightWaitlist, String>single("spec.email", String.class)
                .indexFunc(w -> w.getSpec() == null ? null : trimToNull(w.getSpec().getEmail()))));
        // 发信记录：按邮箱/时间建索引，供后台统计发信量与参与次数。
        schemeManager.register(SendRecord.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<SendRecord, String>single("spec.email", String.class)
                .indexFunc(r -> r.getSpec() == null ? null : trimToNull(r.getSpec().getEmail())));
            indexSpecs.add(IndexSpecs.<SendRecord, String>single("spec.sentAt", String.class)
                .indexFunc(r -> r.getSpec() == null ? null : trimToNull(r.getSpec().getSentAt())));
        });
        log.info("晚安计划插件已启动");
    }

    @Override
    public void stop() {
        schemeManager.unregister(Scheme.buildFromType(Signup.class));
        schemeManager.unregister(Scheme.buildFromType(GoodnightSchedule.class));
        schemeManager.unregister(Scheme.buildFromType(GoodnightLetter.class));
        schemeManager.unregister(Scheme.buildFromType(Unsubscribe.class));
        schemeManager.unregister(Scheme.buildFromType(GoodnightWaitlist.class));
        schemeManager.unregister(Scheme.buildFromType(SendRecord.class));
        log.info("晚安计划插件已停止");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        var trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
