package run.halo.goodnight;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import lombok.Data;

/**
 * 活动评价分组配置：把评价数据按「组」归档。
 *
 * <p>后台「封存本组」后，当前组标记 sealedAt 并追加一个新组；之后的评价记入新组，
 * 统计分析与填写次数限制都只作用于当前组，已封存组保留在独立列表里可切换查看/导出。</p>
 *
 * <p>保存在插件 ConfigMap 的 evaluationGroups 键中。</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class EvaluationGroupConfig {

    public static final String CONFIG_KEY = "evaluationGroups";
    /** 初始组 id：历史数据（groupId 为空）也归入这一组。 */
    public static final String INITIAL_GROUP_ID = "g1";

    private List<Group> groups = new ArrayList<>();

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Group {
        private String id = "";
        private String name = "";
        private String createdAt = "";
        /** 非空表示已封存（归档），不再接收新评价。 */
        private String sealedAt = "";
    }

    public static EvaluationGroupConfig defaults() {
        var cfg = new EvaluationGroupConfig();
        cfg.setGroups(new ArrayList<>(List.of(initial())));
        return cfg;
    }

    private static Group initial() {
        var g = new Group();
        g.setId(INITIAL_GROUP_ID);
        g.setName("第 1 组");
        g.setCreatedAt("");
        g.setSealedAt("");
        return g;
    }

    /** 当前组：最后一个未封存的组；若数据异常全部已封存，取最后一组。 */
    public Group current() {
        if (groups == null || groups.isEmpty()) {
            return initial();
        }
        for (int i = groups.size() - 1; i >= 0; i--) {
            var g = groups.get(i);
            if (g != null && (g.getSealedAt() == null || g.getSealedAt().isBlank())) {
                return g;
            }
        }
        return groups.get(groups.size() - 1);
    }

    public String currentId() {
        var cur = current();
        return cur == null || cur.getId() == null || cur.getId().isBlank()
            ? INITIAL_GROUP_ID : cur.getId();
    }

    /** 清理并补全分组列表，保证至少存在一个可接收新评价的当前组。 */
    public EvaluationGroupConfig normalize() {
        var out = new EvaluationGroupConfig();
        var list = new ArrayList<Group>();
        var seen = new HashSet<String>();
        if (groups != null) {
            for (var g : groups) {
                if (g == null) continue;
                var id = clean(g.getId());
                if (id.isEmpty()) id = "g" + (list.size() + 1);
                if (!seen.add(id)) continue;
                var item = new Group();
                item.setId(id);
                var name = clean(g.getName());
                item.setName(name.isEmpty() ? "第 " + (list.size() + 1) + " 组" : name);
                item.setCreatedAt(clean(g.getCreatedAt()));
                item.setSealedAt(clean(g.getSealedAt()));
                list.add(item);
                if (list.size() >= 100) break;
            }
        }
        if (list.isEmpty()) {
            list.add(initial());
        } else {
            boolean hasOpen = false;
            for (var g : list) {
                if (g.getSealedAt().isEmpty()) {
                    hasOpen = true;
                }
            }
            if (!hasOpen) {
                var g = new Group();
                g.setId(nextId(list));
                g.setName("第 " + (list.size() + 1) + " 组");
                g.setCreatedAt("");
                g.setSealedAt("");
                list.add(g);
            }
        }
        out.setGroups(list);
        return out;
    }

    public static String nextId(List<Group> list) {
        var used = new HashSet<String>();
        if (list != null) {
            for (var g : list) {
                if (g != null) used.add(clean(g.getId()));
            }
        }
        int n = (list == null ? 0 : list.size()) + 1;
        var id = "g" + n;
        while (used.contains(id)) {
            n++;
            id = "g" + n;
        }
        return id;
    }

    private static String clean(String s) {
        return s == null ? "" : s.replaceAll("[\\p{Cntrl}]", "").trim();
    }
}
