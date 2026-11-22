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
        // 定时任务配置模型（单例资源，后台设置页可编辑）。
        schemeManager.register(GoodnightSchedule.class);
        log.info("晚安计划插件已启动");
    }

    @Override
    public void stop() {
        schemeManager.unregister(Scheme.buildFromType(Signup.class));
        schemeManager.unregister(Scheme.buildFromType(GoodnightSchedule.class));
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
