package run.halo.goodnight;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 晚安计划活动评价子系统：字段校验、综合分数计算、多维统计分析与 CSV 导出。
 *
 * <p>综合分数（0–100，服务端计算，前端不可伪造）：
 * <ul>
 *   <li>温度星级 1–5 × 12 → 最高 60 分</li>
 *   <li>下一个五晚意愿：一定来 20 / 看心情 10 / 先道别 0 → 最高 20 分</li>
 *   <li>被接住的瞬间：每个 10/3 分，最多 3 个 → 最高 10 分</li>
 *   <li>温度词：每个 2.5 分，最多 2 个 → 最高 5 分</li>
 *   <li>评语长度：≥30 字 5 分 / ≥12 字 3.5 分 / 其它 2 分 → 最高 5 分</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class EvaluationService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZONE);
    private static final DateTimeFormatter DATE =
        DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZONE);

    // 选项白名单与意愿分值来自后台可编辑的表单配置，见 EvaluationFormConfig。

    private static final Pattern SAFE_TEXT = Pattern.compile("[\\p{Cntrl}]");

    private final ReactiveExtensionClient client;
    private final EvaluationGroupStore groupStore;

    public record Request(
        String night,
        List<String> moments,
        Integer rating,
        List<String> words,
        String comment,
        String signature,
        String next,
        String deviceId
    ) {}

    /** 严格校验提交内容；非法字段直接拒绝，避免脏数据污染统计。 */
    public Request validate(Request raw, EvaluationFormConfig cfg) {
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        if (raw == null) {
            throw new IllegalArgumentException("提交内容为空");
        }
        var night = clean(raw.night());
        if (!conf.nightNames().contains(night)) {
            throw new IllegalArgumentException("请选择最让你舍不得的一封");
        }
        var moments = dedup(raw.moments());
        if (moments.isEmpty() || moments.size() > conf.getMaxMoments()
            || !conf.getMoments().containsAll(moments)) {
            throw new IllegalArgumentException("请选 1–" + conf.getMaxMoments() + " 个被接住的瞬间");
        }
        if (raw.rating() == null || raw.rating() < 1 || raw.rating() > 5) {
            throw new IllegalArgumentException("请点亮 1–5 星温度");
        }
        var words = dedup(raw.words());
        if (words.size() > conf.getMaxWords() || !conf.getWords().containsAll(words)) {
            throw new IllegalArgumentException("最多选 " + conf.getMaxWords() + " 个温度词");
        }
        var comment = clean(raw.comment());
        // 评语为选填：允许留空，只限制最大长度
        if (comment.length() > conf.getCommentMaxLength()) {
            throw new IllegalArgumentException("评价最多 " + conf.getCommentMaxLength() + " 字");
        }
        var signature = clean(raw.signature());
        if (signature.length() > 20) {
            throw new IllegalArgumentException("署名最多 20 字");
        }
        var next = clean(raw.next());
        var nextOpt = conf.nextOption(next);
        if (nextOpt == null) {
            throw new IllegalArgumentException("请选择下一个五晚的意愿");
        }
        var deviceId = clean(raw.deviceId());
        if (deviceId.length() > 80) {
            deviceId = "";
        }
        return new Request(night, moments, raw.rating(), words, comment, signature, next, deviceId);
    }

    /** 服务端计算综合分数与分项（总分恒为 100 分制，权重随后台配置选项数归一化）。 */
    public Evaluation.ScoreParts score(Request req, EvaluationFormConfig cfg) {
        return computeScore(req.rating(), req.moments().size(), req.words().size(),
            req.comment(), req.next(), cfg);
    }

    /** 按原始字段计算分项：提交与「重新统计」共用同一套公式，确保历史数据可随时重算。 */
    private Evaluation.ScoreParts computeScore(Integer rating, int momentCount, int wordCount,
                                               String comment, String next, EvaluationFormConfig cfg) {
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        var parts = new Evaluation.ScoreParts();
        parts.setRating((rating == null ? 0 : rating) * 12.0);
        var opt = conf.nextOption(nz(next));
        parts.setNext(opt == null ? 0.0 : opt.getScore());
        parts.setMoments(Math.min(Math.max(0, momentCount), conf.getMaxMoments())
            * (10.0 / conf.getMaxMoments()));
        parts.setWords(Math.min(Math.max(0, wordCount), conf.getMaxWords())
            * (5.0 / conf.getMaxWords()));
        int len = nz(comment).length();
        int longAt = Math.max(10, Math.round(conf.getCommentMaxLength() * 0.125f));
        int midAt = Math.max(4, Math.round(conf.getCommentMaxLength() * 0.05f));
        parts.setComment(len >= longAt ? 5.0 : (len >= midAt ? 3.5 : 2.0));
        return parts;
    }

    /** 是否已达到「同一设备 / 同一 IP 最多填写 N 次」的上限（只在开启限制、上限 > 0 时生效，按当前分组计数）。 */
    public Mono<Boolean> limitReached(EvaluationFormConfig cfg, String ip, String deviceId) {
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        if (!conf.isLimitEnabled() || conf.getLimitMax() <= 0) {
            return Mono.just(false);
        }
        boolean byDevice = !conf.limitIsIp() && deviceId != null && !deviceId.isBlank();
        var key = byDevice ? deviceId.trim() : nz(ip);
        if (key.isBlank()) {
            return Mono.just(false);
        }
        int max = conf.getLimitMax();
        return groupStore.get()
            .flatMap(gcfg -> {
                var groupId = gcfg.currentId();
                return listAll()
                    .filter(e -> e.getSpec() != null && inGroup(e, groupId))
                    .filter(e -> {
                        var s = e.getSpec();
                        return byDevice ? key.equals(nz(s.getDeviceId())) : key.equals(nz(s.getIp()));
                    })
                    .count()
                    .map(count -> count >= max);
            });
    }

    /** 超限时的提示文案（区分设备 / 网络）。 */
    public String limitMessage(EvaluationFormConfig cfg, String deviceId) {
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        boolean byDevice = !conf.limitIsIp() && deviceId != null && !deviceId.isBlank();
        int max = conf.getLimitMax();
        if (max <= 0) {
            return "当前未开启填写次数限制";
        }
        return byDevice
            ? "这台设备最多填写 " + max + " 次，已达上限"
            : "当前网络（同一 IP）最多填写 " + max + " 次，已达上限";
    }

    public static double composite(Evaluation.ScoreParts p) {
        if (p == null) {
            return 0.0;
        }
        double sum = p.getRating() + p.getNext() + p.getMoments() + p.getWords() + p.getComment();
        return Math.round(sum * 10.0) / 10.0;
    }

    public Evaluation toEntity(Request req, EvaluationFormConfig cfg,
                               String ip, String province, String city, String groupId) {
        var now = Instant.now();
        var parts = score(req, cfg);
        var entity = new Evaluation();
        var meta = new Metadata();
        meta.setName(UUID.randomUUID().toString());
        meta.setCreationTimestamp(now);
        entity.setMetadata(meta);
        var spec = new Evaluation.EvaluationSpec();
        spec.setNight(req.night());
        spec.setMoments(req.moments());
        spec.setRating(req.rating());
        spec.setWords(req.words());
        spec.setComment(req.comment());
        spec.setSignature(req.signature());
        spec.setNext(req.next());
        spec.setScoreParts(parts);
        spec.setCompositeScore(composite(parts));
        spec.setIp(ip);
        spec.setProvince(province);
        spec.setCity(city);
        spec.setDeviceId(req.deviceId());
        spec.setGroupId(groupId == null || groupId.isBlank()
            ? EvaluationGroupConfig.INITIAL_GROUP_ID : groupId);
        spec.setCreatedAt(TIME.format(now));
        entity.setSpec(spec);
        return entity;
    }

    public Mono<Evaluation> persist(Evaluation entity) {
        return client.create(entity);
    }

    public Flux<Evaluation> listAll() {
        return client.listAll(Evaluation.class, null, Sort.unsorted());
    }

    public Mono<Evaluation> delete(String name) {
        return client.fetch(Evaluation.class, name).flatMap(client::delete);
    }

    /**
     * 重新统计：按当前表单配置（星级权重、瞬间/词语上限、意愿分值、评语长度档）重算全部评价的
     * compositeScore 与 scoreParts 并写回。改了配置或新增数据后都可以重跑，幂等。
     * 返回 total（总条数）/ updated（实际改动条数）/ nextUnmatched（意愿标签在当前配置里找不到的条数）。
     */
    public Mono<Map<String, Object>> recompute(EvaluationFormConfig cfg) {
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        int[] counts = new int[3];
        return listAll()
            .filter(e -> e.getSpec() != null)
            .concatMap(e -> {
                counts[0]++;
                var s = e.getSpec();
                var parts = computeScore(s.getRating(),
                    s.getMoments() == null ? 0 : s.getMoments().size(),
                    s.getWords() == null ? 0 : s.getWords().size(),
                    nz(s.getComment()), nz(s.getNext()), conf);
                double score = composite(parts);
                if (conf.nextOption(nz(s.getNext())) == null) {
                    counts[2]++;
                }
                var old = s.getScoreParts();
                boolean changed = s.getCompositeScore() == null
                    || Math.abs(s.getCompositeScore() - score) > 1e-9
                    || old == null
                    || Math.abs(old.getRating() - parts.getRating()) > 1e-9
                    || Math.abs(old.getNext() - parts.getNext()) > 1e-9
                    || Math.abs(old.getMoments() - parts.getMoments()) > 1e-9
                    || Math.abs(old.getWords() - parts.getWords()) > 1e-9
                    || Math.abs(old.getComment() - parts.getComment()) > 1e-9;
                if (!changed) {
                    return Mono.just(true);
                }
                s.setScoreParts(parts);
                s.setCompositeScore(score);
                counts[1]++;
                return client.update(e).thenReturn(true);
            })
            .then(Mono.fromSupplier(() -> {
                var out = new LinkedHashMap<String, Object>();
                out.put("total", counts[0]);
                out.put("updated", counts[1]);
                out.put("nextUnmatched", counts[2]);
                out.put("message", counts[1] == 0
                    ? "已按当前配置核对全部评价，分数无变化"
                    : "已重新统计，共更新 " + counts[1] + " 条评价");
                return out;
            }));
    }

    /** 当前分组 id（新提交的评价记入这一组）。 */
    public Mono<String> currentGroupId() {
        return groupStore.get().map(EvaluationGroupConfig::currentId);
    }

    /** 分组列表：当前组 + 已封存组（含每组条数与平均综合分）。 */
    public Mono<Map<String, Object>> groups() {
        return groupStore.get().flatMap(gcfg -> listAll().collectList().map(all -> {
            var counts = new LinkedHashMap<String, Integer>();
            var sums = new LinkedHashMap<String, Double>();
            for (var e : all) {
                if (e == null || e.getSpec() == null) continue;
                var gid = groupOf(e);
                counts.merge(gid, 1, Integer::sum);
                var c = e.getSpec().getCompositeScore();
                sums.merge(gid, c == null ? 0.0 : c, Double::sum);
            }
            var sealedRows = new ArrayList<Map<String, Object>>();
            Map<String, Object> currentRow = null;
            var curId = gcfg.currentId();
            for (var g : gcfg.getGroups()) {
                var row = groupView(g, counts.getOrDefault(g.getId(), 0),
                    sums.getOrDefault(g.getId(), 0.0));
                if (g.getId().equals(curId)) {
                    currentRow = row;
                } else {
                    sealedRows.add(row);
                }
            }
            if (currentRow == null) {
                currentRow = groupView(gcfg.current(), counts.getOrDefault(curId, 0),
                    sums.getOrDefault(curId, 0.0));
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("current", currentRow);
            out.put("sealed", sealedRows);
            return out;
        }));
    }

    /**
     * 封存当前组：把当前组标记为已封存并追加新的一组，之后的评价属于新的一组，
     * 统计与填写次数都从新组重新开始。不会删除任何数据。
     */
    public Mono<Map<String, Object>> seal() {
        return groupStore.get().flatMap(gcfg -> {
            var cur = gcfg.current();
            if (cur == null) {
                return Mono.just(sealResult(false, "当前分组为空", null, null, 0));
            }
            return listAll()
                .filter(e -> e.getSpec() != null && inGroup(e, cur.getId()))
                .count()
                .flatMap(count -> {
                    if (count <= 0) {
                        return Mono.just(sealResult(false,
                            "当前组「" + cur.getName() + "」还没有评价数据，无需封存", cur, null, 0));
                    }
                    var now = TIME.format(Instant.now());
                    int total = count.intValue();
                    cur.setSealedAt(now);
                    var next = new EvaluationGroupConfig.Group();
                    next.setId(EvaluationGroupConfig.nextId(gcfg.getGroups()));
                    next.setName("第 " + (gcfg.getGroups().size() + 1) + " 组");
                    next.setCreatedAt(now);
                    next.setSealedAt("");
                    gcfg.getGroups().add(next);
                    return groupStore.save(gcfg).thenReturn(sealResult(true,
                        "已封存「" + cur.getName() + "」（" + total + " 份评价），之后的评价将记入「"
                            + next.getName() + "」，填写次数也从新组重新计算",
                        cur, next, total));
                });
        });
    }

    /**
     * 删除整组评价：已封存组连同分组记录一起移除；当前组只清空其评价、分组仍保留用于继续接收新评价。
     * 不会影响其他分组的数据。
     */
    public Mono<Map<String, Object>> deleteGroup(String groupId) {
        return groupStore.get().flatMap(gcfg -> {
            var target = resolveGroup(gcfg, groupId);
            EvaluationGroupConfig.Group group = null;
            for (var g : gcfg.getGroups()) {
                if (g != null && target.equals(g.getId())) {
                    group = g;
                    break;
                }
            }
            if (group == null) {
                return Mono.just(deleteGroupResult(false, "未找到该分组", 0, target));
            }
            final var g = group;
            boolean isCurrent = target.equals(gcfg.currentId());
            return listAll()
                .filter(e -> e.getSpec() != null && inGroup(e, target))
                .concatMap(e -> client.delete(e).thenReturn(1))
                .count()
                .flatMap(count -> {
                    int n = count.intValue();
                    if (isCurrent) {
                        return Mono.just(deleteGroupResult(true,
                            n == 0 ? "当前组「" + g.getName() + "」没有评价数据"
                                : "已删除当前组「" + g.getName() + "」的 " + n + " 份评价（当前组保留，可继续填写）",
                            n, target));
                    }
                    gcfg.getGroups().removeIf(x -> x != null && target.equals(x.getId()));
                    return groupStore.save(gcfg).thenReturn(deleteGroupResult(true,
                        n == 0 ? "已删除已封存组「" + g.getName() + "」"
                            : "已删除已封存组「" + g.getName() + "」及其中 " + n + " 份评价",
                        n, target));
                });
        });
    }

    private static Map<String, Object> deleteGroupResult(boolean ok, String message, int deleted,
                                                         String groupId) {
        var out = new LinkedHashMap<String, Object>();
        out.put("ok", ok);
        out.put("message", message);
        out.put("deleted", deleted);
        out.put("groupId", groupId == null ? "" : groupId);
        return out;
    }

    private static Map<String, Object> sealResult(boolean ok, String message,
                                                  EvaluationGroupConfig.Group sealed,
                                                  EvaluationGroupConfig.Group current, int total) {
        var out = new LinkedHashMap<String, Object>();
        out.put("ok", ok);
        out.put("message", message);
        out.put("total", total);
        out.put("sealedId", sealed == null ? "" : nz(sealed.getId()));
        out.put("sealedName", sealed == null ? "" : nz(sealed.getName()));
        out.put("currentId", current == null ? "" : nz(current.getId()));
        out.put("currentName", current == null ? "" : nz(current.getName()));
        return out;
    }

    private static Map<String, Object> groupView(EvaluationGroupConfig.Group g, int total, double sum) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", g == null ? EvaluationGroupConfig.INITIAL_GROUP_ID : nz(g.getId()));
        m.put("name", g == null ? "第 1 组" : nz(g.getName()));
        m.put("createdAt", g == null ? "" : nz(g.getCreatedAt()));
        m.put("sealedAt", g == null ? "" : nz(g.getSealedAt()));
        m.put("total", total);
        m.put("avgComposite", total == 0 ? 0.0 : round1(sum / total));
        return m;
    }

    /** 评价所属分组：历史数据（无 groupId）归入第 1 组 g1。 */
    public static String groupOf(Evaluation e) {
        var s = e == null ? null : e.getSpec();
        var gid = s == null ? "" : nz(s.getGroupId()).trim();
        return gid.isEmpty() ? EvaluationGroupConfig.INITIAL_GROUP_ID : gid;
    }

    private static boolean inGroup(Evaluation e, String groupId) {
        return groupId != null && !groupId.isBlank() && groupId.equals(groupOf(e));
    }

    private static String resolveGroup(EvaluationGroupConfig gcfg, String requested) {
        var req = requested == null ? "" : requested.trim();
        if (req.isEmpty() || "current".equalsIgnoreCase(req)) {
            return gcfg.currentId();
        }
        return req;
    }

    private static List<Evaluation> filterGroup(List<Evaluation> all, String groupId) {
        var out = new ArrayList<Evaluation>();
        if (all == null) {
            return out;
        }
        for (var e : all) {
            if (e != null && e.getSpec() != null && inGroup(e, groupId)) {
                out.add(e);
            }
        }
        return out;
    }

    /** 综合分数分析总览（指定分组，留空为当前组）：总分/均分/分布/各维度排行/每日趋势/最近评语。 */
    public Mono<Map<String, Object>> analytics(EvaluationFormConfig cfg, String groupId) {
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        return groupStore.get().flatMap(gcfg -> {
            var target = resolveGroup(gcfg, groupId);
            return listAll().collectList()
                .map(all -> buildAnalytics(filterGroup(all, target), conf));
        });
    }

    private Map<String, Object> buildAnalytics(List<Evaluation> all, EvaluationFormConfig conf) {
        var items = new ArrayList<Evaluation>();
        for (var e : all) {
            if (e != null && e.getSpec() != null) {
                items.add(e);
            }
        }
        int total = items.size();
        double sumComposite = 0;
        int sumRating = 0;
        int bandGreat = 0, bandGood = 0, bandLow = 0;
        var ratingDist = new LinkedHashMap<Integer, Integer>();
        for (int i = 1; i <= 5; i++) {
            ratingDist.put(i, 0);
        }
        var nightCount = new LinkedHashMap<String, Integer>();
        var nightComposite = new LinkedHashMap<String, Double>();
        var nightRating = new LinkedHashMap<String, Integer>();
        var momentCount = new LinkedHashMap<String, Integer>();
        var wordCount = new LinkedHashMap<String, Integer>();
        var nextCount = new LinkedHashMap<String, Integer>();
        var nextComposite = new LinkedHashMap<String, Double>();
        var dailyCount = new LinkedHashMap<String, Integer>();
        var dailyComposite = new LinkedHashMap<String, Double>();
        double pRating = 0, pNext = 0, pMoments = 0, pWords = 0, pComment = 0;

        for (var e : items) {
            var s = e.getSpec();
            double c = s.getCompositeScore() == null ? 0 : s.getCompositeScore();
            int r = s.getRating() == null ? 0 : s.getRating();
            sumComposite += c;
            sumRating += r;
            if (c >= 80) bandGreat++;
            else if (c >= 60) bandGood++;
            else bandLow++;
            ratingDist.merge(r, 1, Integer::sum);
            var night = nz(s.getNight());
            nightCount.merge(night, 1, Integer::sum);
            nightComposite.merge(night, c, Double::sum);
            nightRating.merge(night, r, Integer::sum);
            if (s.getMoments() != null) {
                for (var m : s.getMoments()) {
                    momentCount.merge(m, 1, Integer::sum);
                }
            }
            if (s.getWords() != null) {
                for (var w : s.getWords()) {
                    wordCount.merge(w, 1, Integer::sum);
                }
            }
            var next = nz(s.getNext());
            nextCount.merge(next, 1, Integer::sum);
            nextComposite.merge(next, c, Double::sum);
            var date = dateOf(e);
            dailyCount.merge(date, 1, Integer::sum);
            dailyComposite.merge(date, c, Double::sum);
            var p = s.getScoreParts();
            if (p != null) {
                pRating += p.getRating();
                pNext += p.getNext();
                pMoments += p.getMoments();
                pWords += p.getWords();
                pComment += p.getComment();
            }
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("total", total);
        out.put("avgComposite", total == 0 ? 0.0 : round1(sumComposite / total));
        out.put("avgRating", total == 0 ? 0.0 : round1((double) sumRating / total));
        out.put("bands", List.of(
            band("80–100 温暖满分", bandGreat, total),
            band("60–79 温和向好", bandGood, total),
            band("0–59 仍有空间", bandLow, total)));
        var ratingList = new ArrayList<Map<String, Object>>();
        for (int i = 5; i >= 1; i--) {
            ratingList.add(band(i + " 星", ratingDist.get(i), total));
        }
        out.put("ratingDist", ratingList);
        out.put("nightRank", rankByCount(nightCount, nightComposite, nightRating));
        out.put("momentsRank", simpleRank(momentCount, total));
        out.put("wordsRank", simpleRank(wordCount, total));
        var nextRank = new ArrayList<Map<String, Object>>();
        for (var confOpt : conf.getNextOptions()) {
            var opt = confOpt.getLabel();
            int cnt = nextCount.getOrDefault(opt, 0);
            var row = new LinkedHashMap<String, Object>();
            row.put("name", opt);
            row.put("count", cnt);
            row.put("pct", total == 0 ? 0.0 : round1(cnt * 100.0 / total));
            row.put("avgComposite", cnt == 0 ? 0.0 : round1(nextComposite.getOrDefault(opt, 0.0) / cnt));
            nextRank.add(row);
        }
        out.put("nextRank", nextRank);
        var trend = new ArrayList<Map<String, Object>>();
        dailyCount.keySet().stream().sorted().forEach(date -> {
            int cnt = dailyCount.get(date);
            var row = new LinkedHashMap<String, Object>();
            row.put("date", date);
            row.put("count", cnt);
            row.put("avgComposite", round1(dailyComposite.getOrDefault(date, 0.0) / cnt));
            trend.add(row);
        });
        out.put("dailyTrend", trend);
        var parts = new LinkedHashMap<String, Object>();
        out.put("scoreParts", total == 0 ? parts : Map.of(
            "rating", round1(pRating / total),
            "next", round1(pNext / total),
            "moments", round1(pMoments / total),
            "words", round1(pWords / total),
            "comment", round1(pComment / total)));

        items.sort(Comparator.comparing(EvaluationService::dateOf).reversed());
        var recent = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < Math.min(20, items.size()); i++) {
            recent.add(view(items.get(i)));
        }
        out.put("recentComments", recent);
        return out;
    }

    /** 分页明细（指定分组，留空为当前组）：支持按夜晚/星级/意愿筛选、评语与署名关键词检索、按时间或分数排序。 */
    public Mono<Map<String, Object>> list(Map<String, String> query) {
        int page = parseInt(query.get("page"), 1, 1, 10000);
        int size = parseInt(query.get("size"), 20, 1, 100);
        var night = nz(query.get("night"));
        var next = nz(query.get("next"));
        var q = nz(query.get("q")).toLowerCase(Locale.ROOT);
        var ratingStr = nz(query.get("rating"));
        Integer rating = ratingStr.isBlank() ? null : parseInt(ratingStr, 0, 1, 5);
        var sort = nz(query.get("sort"));
        var group = nz(query.get("group"));

        return groupStore.get().flatMap(gcfg -> {
            var target = resolveGroup(gcfg, group);
            java.util.function.Predicate<Evaluation> matches = e -> {
                var sp = e.getSpec();
                if (sp == null) return false;
                if (!inGroup(e, target)) return false;
                if (!night.isBlank() && !night.equals(nz(sp.getNight()))) return false;
                if (!next.isBlank() && !next.equals(nz(sp.getNext()))) return false;
                if (rating != null && !rating.equals(sp.getRating())) return false;
                if (!q.isBlank()) {
                    var hay = (nz(sp.getComment()) + " " + nz(sp.getSignature())).toLowerCase(Locale.ROOT);
                    if (!hay.contains(q)) return false;
                }
                return true;
            };
            Comparator<Evaluation> cmp = Comparator.comparing(EvaluationService::dateOf).reversed();
            if ("scoreDesc".equals(sort)) {
                cmp = Comparator.comparingDouble((Evaluation e) ->
                    e.getSpec() == null || e.getSpec().getCompositeScore() == null
                        ? 0 : e.getSpec().getCompositeScore()).reversed();
            } else if ("scoreAsc".equals(sort)) {
                cmp = Comparator.comparingDouble((Evaluation e) ->
                    e.getSpec() == null || e.getSpec().getCompositeScore() == null
                        ? 0 : e.getSpec().getCompositeScore());
            } else if ("ratingDesc".equals(sort)) {
                cmp = Comparator.comparingInt((Evaluation e) ->
                    e.getSpec() == null || e.getSpec().getRating() == null
                        ? 0 : e.getSpec().getRating()).reversed();
            }
            final Comparator<Evaluation> order = cmp;
            // 不再 collectList 全量后再分页：先流式计数，再按 sort + skip/take 只取当前页
            return listAll().filter(matches).count().flatMap(total -> {
                var out = new LinkedHashMap<String, Object>();
                out.put("total", total.intValue());
                out.put("page", page);
                out.put("size", size);
                if (total <= 0) {
                    out.put("items", List.of());
                    return Mono.just(out);
                }
                long offset = (long) (page - 1) * size;
                return listAll().filter(matches).sort(order)
                    .skip(offset).take(size)
                    .map(EvaluationService::view)
                    .collectList()
                    .map(rows -> {
                        out.put("items", rows);
                        return out;
                    });
            });
        });
    }

    /** 单条评价明细（后台展示用）。 */
    public static Map<String, Object> view(Evaluation e) {
        var s = e.getSpec();
        var row = new LinkedHashMap<String, Object>();
        row.put("id", e.getMetadata() == null ? "" : nz(e.getMetadata().getName()));
        row.put("night", nz(s.getNight()));
        row.put("moments", s.getMoments() == null ? List.of() : s.getMoments());
        row.put("rating", s.getRating() == null ? 0 : s.getRating());
        row.put("words", s.getWords() == null ? List.of() : s.getWords());
        row.put("comment", nz(s.getComment()));
        row.put("signature", nz(s.getSignature()));
        row.put("next", nz(s.getNext()));
        row.put("compositeScore", s.getCompositeScore() == null ? 0.0 : s.getCompositeScore());
        row.put("scoreParts", s.getScoreParts());
        row.put("ip", nz(s.getIp()));
        row.put("province", nz(s.getProvince()));
        row.put("city", nz(s.getCity()));
        row.put("createdAt", nz(s.getCreatedAt()));
        row.put("groupId", groupOf(e));
        return row;
    }

    /** 分组全量导出 CSV（带 UTF-8 BOM，防公式注入；留空导出当前组）。 */
    public Mono<String> exportCsv(String groupId) {
        return groupStore.get().flatMap(gcfg -> {
            var target = resolveGroup(gcfg, groupId);
            return listAll().collectList().map(all -> {
            var sb = new StringBuilder("\ufeff");
            sb.append("编号,提交时间,最舍不得的一封,被接住的瞬间,温度星级,温度词,文字评价,署名,下一个五晚,综合分数,星级分,意愿分,瞬间分,词语分,评语分,省份,城市,IP\n");
            var sorted = new ArrayList<>(all);
            sorted.sort(Comparator.comparing(EvaluationService::dateOf).reversed());
            for (var e : sorted) {
                var s = e.getSpec();
                if (s == null) continue;
                if (!inGroup(e, target)) continue;
                var p = s.getScoreParts();
                sb.append(csv(e.getMetadata() == null ? "" : e.getMetadata().getName())).append(',')
                    .append(csv(nz(s.getCreatedAt()))).append(',')
                    .append(csv(nz(s.getNight()))).append(',')
                    .append(csv(join(s.getMoments()))).append(',')
                    .append(s.getRating() == null ? 0 : s.getRating()).append(',')
                    .append(csv(join(s.getWords()))).append(',')
                    .append(csv(nz(s.getComment()))).append(',')
                    .append(csv(nz(s.getSignature()))).append(',')
                    .append(csv(nz(s.getNext()))).append(',')
                    .append(s.getCompositeScore() == null ? 0 : s.getCompositeScore()).append(',')
                    .append(p == null ? 0 : round1(p.getRating())).append(',')
                    .append(p == null ? 0 : round1(p.getNext())).append(',')
                    .append(p == null ? 0 : round1(p.getMoments())).append(',')
                    .append(p == null ? 0 : round1(p.getWords())).append(',')
                    .append(p == null ? 0 : round1(p.getComment())).append(',')
                    .append(csv(nz(s.getProvince()))).append(',')
                    .append(csv(nz(s.getCity()))).append(',')
                    .append(csv(nz(s.getIp()))).append('\n');
            }
            return sb.toString();
            });
        });
    }

    private static LinkedHashMap<String, Object> band(String name, int count, int total) {
        var m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("count", count);
        m.put("pct", total == 0 ? 0.0 : round1(count * 100.0 / total));
        return m;
    }

    private static List<Map<String, Object>> rankByCount(Map<String, Integer> count,
                                                         Map<String, Double> composite,
                                                         Map<String, Integer> rating) {
        return count.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .<Map<String, Object>>map(en -> {
                var m = new LinkedHashMap<String, Object>();
                int cnt = en.getValue();
                m.put("name", en.getKey());
                m.put("count", cnt);
                m.put("avgComposite", round1(composite.getOrDefault(en.getKey(), 0.0) / cnt));
                m.put("avgRating", round1((double) rating.getOrDefault(en.getKey(), 0) / cnt));
                return m;
            }).toList();
    }

    private static List<Map<String, Object>> simpleRank(Map<String, Integer> count, int total) {
        return count.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .limit(12)
            .<Map<String, Object>>map(en -> band(en.getKey(), en.getValue(), total))
            .toList();
    }

    private static String dateOf(Evaluation e) {
        var s = e.getSpec();
        if (s != null && s.getCreatedAt() != null && s.getCreatedAt().length() >= 10) {
            return s.getCreatedAt().substring(0, 10);
        }
        var ts = e.getMetadata() == null ? null : e.getMetadata().getCreationTimestamp();
        return ts == null ? "" : DATE.format(ts);
    }

    private static String clean(String s) {
        return s == null ? "" : SAFE_TEXT.matcher(s.trim()).replaceAll("").trim();
    }

    private static List<String> dedup(List<String> list) {
        if (list == null) {
            return List.of();
        }
        var out = new ArrayList<String>();
        for (var item : list) {
            var v = clean(item);
            if (!v.isEmpty() && !out.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    private static int parseInt(String s, int fallback, int min, int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(s)));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String join(List<String> list) {
        return list == null ? "" : String.join(" / ", list);
    }

    private static String csv(String value) {
        var s = value == null ? "" : value.replace("\"", "\"\"");
        String probe = s.replaceAll("^[\\s\\u00A0\\u3000]+", "");
        if (!probe.isEmpty() && "=+-@\t\r".indexOf(probe.charAt(0)) >= 0) {
            s = "'" + s;
        }
        return "\"" + s + "\"";
    }
}
