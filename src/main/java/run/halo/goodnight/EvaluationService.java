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
        if (comment.isEmpty() || comment.length() > conf.getCommentMaxLength()) {
            throw new IllegalArgumentException("请写下不超过 " + conf.getCommentMaxLength() + " 字的评价");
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
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        var parts = new Evaluation.ScoreParts();
        parts.setRating(req.rating() * 12.0);
        var opt = conf.nextOption(req.next());
        parts.setNext(opt == null ? 0.0 : opt.getScore());
        parts.setMoments(Math.min(req.moments().size(), conf.getMaxMoments())
            * (10.0 / conf.getMaxMoments()));
        parts.setWords(Math.min(req.words().size(), conf.getMaxWords())
            * (5.0 / conf.getMaxWords()));
        int len = req.comment().length();
        int longAt = Math.max(10, Math.round(conf.getCommentMaxLength() * 0.125f));
        int midAt = Math.max(4, Math.round(conf.getCommentMaxLength() * 0.05f));
        parts.setComment(len >= longAt ? 5.0 : (len >= midAt ? 3.5 : 2.0));
        return parts;
    }

    public static double composite(Evaluation.ScoreParts p) {
        if (p == null) {
            return 0.0;
        }
        double sum = p.getRating() + p.getNext() + p.getMoments() + p.getWords() + p.getComment();
        return Math.round(sum * 10.0) / 10.0;
    }

    public Evaluation toEntity(Request req, EvaluationFormConfig cfg,
                               String ip, String province, String city) {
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
        spec.setCreatedAt(TIME.format(now));
        entity.setSpec(spec);
        return entity;
    }

    public Mono<Evaluation> persist(Evaluation entity) {
        return client.create(entity);
    }

    public Flux<Evaluation> listAll() {
        return client.listAll(Evaluation.class, null, null);
    }

    public Mono<Evaluation> delete(String name) {
        return client.fetch(Evaluation.class, name).flatMap(client::delete);
    }

    /** 综合分数分析总览：总分/均分/分布/各维度排行/每日趋势/最近评语。 */
    public Mono<Map<String, Object>> analytics(EvaluationFormConfig cfg) {
        var conf = cfg == null ? EvaluationFormConfig.defaults() : cfg;
        return listAll().collectList().map(all -> buildAnalytics(all, conf));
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

    /** 分页明细：支持按夜晚/星级/意愿筛选、评语与署名关键词检索、按时间或分数排序。 */
    public Mono<Map<String, Object>> list(Map<String, String> query) {
        int page = parseInt(query.get("page"), 1, 1, 10000);
        int size = parseInt(query.get("size"), 20, 1, 100);
        var night = nz(query.get("night"));
        var next = nz(query.get("next"));
        var q = nz(query.get("q")).toLowerCase(Locale.ROOT);
        var ratingStr = nz(query.get("rating"));
        Integer rating = ratingStr.isBlank() ? null : parseInt(ratingStr, 0, 1, 5);
        var sort = nz(query.get("sort"));

        return listAll().collectList().map(all -> {
            var filtered = new ArrayList<Evaluation>();
            for (var e : all) {
                var s = e.getSpec();
                if (s == null) continue;
                if (!night.isBlank() && !night.equals(nz(s.getNight()))) continue;
                if (!next.isBlank() && !next.equals(nz(s.getNext()))) continue;
                if (rating != null && !rating.equals(s.getRating())) continue;
                if (!q.isBlank()) {
                    var hay = (nz(s.getComment()) + " " + nz(s.getSignature())).toLowerCase(Locale.ROOT);
                    if (!hay.contains(q)) continue;
                }
                filtered.add(e);
            }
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
            filtered.sort(cmp);
            int total = filtered.size();
            int start = Math.min((page - 1) * size, total);
            int end = Math.min(start + size, total);
            var rows = new ArrayList<Map<String, Object>>();
            for (int i = start; i < end; i++) {
                rows.add(view(filtered.get(i)));
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("total", total);
            out.put("page", page);
            out.put("size", size);
            out.put("items", rows);
            return out;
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
        return row;
    }

    /** 全量导出 CSV（带 UTF-8 BOM，防公式注入）。 */
    public Mono<String> csv() {
        return listAll().collectList().map(all -> {
            var sb = new StringBuilder("\ufeff");
            sb.append("编号,提交时间,最舍不得的一封,被接住的瞬间,温度星级,温度词,文字评价,署名,下一个五晚,综合分数,星级分,意愿分,瞬间分,词语分,评语分,省份,城市,IP\n");
            var sorted = new ArrayList<>(all);
            sorted.sort(Comparator.comparing(EvaluationService::dateOf).reversed());
            for (var e : sorted) {
                var s = e.getSpec();
                if (s == null) continue;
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
        var s = value.replace("\"", "\"\"");
        if (s.startsWith("=") || s.startsWith("+") || s.startsWith("-") || s.startsWith("@")) {
            s = "'" + s;
        }
        return "\"" + s + "\"";
    }
}
