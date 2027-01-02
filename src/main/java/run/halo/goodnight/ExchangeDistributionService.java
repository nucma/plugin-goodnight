package run.halo.goodnight;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 多封分发：一条任务里写多封信，每位收件人只收一封。
 *
 * <p>规则（邮箱优先）：
 * <ol>
 *   <li>邮箱在定向表里 → 用指定序号那封；</li>
 *   <li>否则学校在定向表里 → 用指定序号那封；</li>
 *   <li>否则按顺序轮询分配（cursor % 有效信件数），定向者不占轮询名额；</li>
 *   <li>没有有效信件 → 回落任务默认正文（由执行器处理）。</li>
 * </ol>
 * 一个任务内每人只发一封；一天要发多封就建多条任务，各自写各自的信。</p>
 *
 * <p>内存优化（HALO-042）：分发计划只持有「邮箱 → 信件池序号」映射与每封信一份池条目，
 * 紧凑正文与 {{WISH}} 标记按信件计算一次，不再按收件人整份拷贝正文。</p>
 */
@Component
public class ExchangeDistributionService {

    /** 分发计划：邮箱 → 信件池索引；正文按需从池中取，不随收件人数复制。 */
    public record Plan(Map<String, Integer> assignments, List<LetterEntry> pool) {

        /** 兼容按需读取的快照视图：仅保留 subject/body/poolIndex 语义，不在 Map 中缓存正文副本。 */
        public record LetterSnapshot(String subject, String body, int poolIndex) {}

        public Map<String, LetterSnapshot> byEmail() {
            return new AbstractMap<>() {
                @Override
                public Set<Entry<String, LetterSnapshot>> entrySet() {
                    // 惰性视图：按迭代逐条生成快照，绝不一次性物化全量快照集合（HALO-042）
                    return new java.util.AbstractSet<>() {
                        @Override
                        public java.util.Iterator<Entry<String, LetterSnapshot>> iterator() {
                            var it = assignments.entrySet().iterator();
                            return new java.util.Iterator<>() {
                                private Entry<String, LetterSnapshot> next;
                                private boolean ready;

                                @Override
                                public boolean hasNext() {
                                    if (ready) return true;
                                    while (it.hasNext()) {
                                        var e = it.next();
                                        var snap = snapshotOf(e.getValue());
                                        if (snap != null) {
                                            next = Map.entry(e.getKey(), snap);
                                            ready = true;
                                            return true;
                                        }
                                    }
                                    return false;
                                }

                                @Override
                                public Entry<String, LetterSnapshot> next() {
                                    if (!hasNext()) throw new java.util.NoSuchElementException();
                                    ready = false;
                                    return next;
                                }
                            };
                        }

                        @Override
                        public int size() {
                            int count = 0;
                            for (var e : assignments.entrySet()) {
                                if (snapshotOf(e.getValue()) != null) count++;
                            }
                            return count;
                        }
                    };
                }

                @Override
                public LetterSnapshot get(Object key) {
                    var idx = assignments.get(key);
                    return idx == null ? null : snapshotOf(idx);
                }

                @Override
                public int size() {
                    return assignments.size();
                }

                @Override
                public boolean containsKey(Object key) {
                    return assignments.containsKey(key);
                }

                private LetterSnapshot snapshotOf(int idx) {
                    if (idx < 0 || idx >= pool.size()) return null;
                    var entry = pool.get(idx);
                    return new LetterSnapshot(entry.subject(), entry.body(), idx);
                }
            };
        }
    }

    /** 信件池条目：每封信只保留一份正文与哈希摘要，不再额外持有 compactBody 副本（HALO-042）。 */
    public record LetterEntry(String subject, String body, boolean hasWishToken, String key) {}

    /** 从任务配置生成分发计划（纯内存，无需访问存储；CPU 计算切到 boundedElastic）。 */
    public Mono<Plan> build(List<Signup> recipients, GoodnightLetter.Spec spec) {
        return Mono.fromCallable(() -> buildSync(recipients, spec))
            .subscribeOn(Schedulers.boundedElastic());
    }

    private Plan buildSync(List<Signup> recipients, GoodnightLetter.Spec spec) {
        var assignments = new LinkedHashMap<String, Integer>();
        var letters = enabledLetters(spec);
        if (letters.isEmpty()) {
            return new Plan(assignments, List.of());
        }
        var pool = new ArrayList<LetterEntry>(letters.size());
        for (var letter : letters) {
            var snap = snapshot(letter, spec.getMailSubject());
            pool.add(toEntry(snap.subject(), snap.body()));
        }
        var emailMap = spec.getAssignByEmail() == null ? Map.<String, Integer>of() : spec.getAssignByEmail();
        var schoolMap = spec.getAssignBySchool() == null ? Map.<String, Integer>of() : spec.getAssignBySchool();

        int cursor = 0;
        for (var signup : recipients) {
            var s = signup.getSpec();
            if (s == null || s.getEmail() == null) {
                continue;
            }
            var email = normalize(s.getEmail());
            Integer index = emailMap.get(email);
            boolean auto = false;
            if (index == null && s.getSchool() != null) {
                index = schoolMap.get(s.getSchool().trim());
            }
            int chosen;
            if (index != null && index >= 0 && index < pool.size()) {
                chosen = index;
            } else {
                chosen = cursor % pool.size();
                auto = true;
            }
            if (auto) {
                cursor++;
            }
            assignments.put(email, chosen);
        }
        return new Plan(assignments, pool);
    }

    /**
     * 五晚随机打乱：同一收件人按邮箱得到一个固定排列，第 n 晚取排列里的第 n 封。
     * 排列不重复 ⇒ 五晚不重复；本人报名寄语（或 {{WISH}} 占位符）所在信件会被剔除。
     */
    public Mono<Plan> buildShuffled(List<Signup> recipients, List<GoodnightLetter> tasks,
                                    GoodnightLetter current, String defaultSubject) {
        return Mono.fromCallable(() -> buildShuffledSync(recipients, tasks, current, defaultSubject))
            .subscribeOn(Schedulers.boundedElastic());
    }

    private Plan buildShuffledSync(List<Signup> recipients, List<GoodnightLetter> tasks,
                                   GoodnightLetter current, String defaultSubject) {
        var entries = letterPool(tasks, defaultSubject);
        var assignments = new LinkedHashMap<String, Integer>();
        if (entries.isEmpty()) {
            return new Plan(assignments, List.of());
        }
        int nightIndex = nightIndex(tasks, current);
        if (nightIndex < 0) {
            return new Plan(assignments, List.of());
        }
        var size = entries.size();
        var blockedCache = new java.util.HashMap<String, boolean[]>();
        for (var signup : recipients) {
            var s = signup.getSpec();
            if (s == null || s.getEmail() == null) {
                continue;
            }
            var email = normalize(s.getEmail());
            var wishCompact = compactNeedle(nz(s.getWish()));
            // HALO-042：相同寄语只扫描一次卡池，避免逐收件人重复全文扫描
            var blocked = blockedCache.computeIfAbsent(wishCompact, needle -> {
                var flags = new boolean[size];
                if (!needle.isEmpty()) {
                    for (int i = 0; i < size; i++) {
                        flags[i] = containsIgnoringWhitespace(entries.get(i).body(), needle);
                    }
                }
                return flags;
            });
            int seen = 0;
            int chosenIdx = -1;
            // 按该邮箱的固定排列找第 nightIndex 个可用信件（不重复、不把本人寄语发回本人）
            for (var idx : shuffledOrder(size, email)) {
                boolean isBlocked = entries.get(idx).hasWishToken() || blocked[idx];
                if (isBlocked) {
                    continue;
                }
                if (seen == nightIndex) {
                    chosenIdx = idx;
                    break;
                }
                seen++;
            }
            if (chosenIdx >= 0) {
                assignments.put(email, chosenIdx);
            }
        }
        return new Plan(assignments, entries);
    }

    private static List<LetterEntry> letterPool(List<GoodnightLetter> tasks, String defaultSubject) {
        var out = new ArrayList<LetterEntry>();
        Set<String> seen = new LinkedHashSet<>();
        for (var task : tasks) {
            var spec = task.getSpec();
            if (spec == null) {
                continue;
            }
            for (var letter : enabledLetters(spec)) {
                var snap = snapshot(letter, defaultSubject);
                var entry = toEntry(snap.subject(), snap.body());
                // 用摘要做去重键，避免把整份正文拼接成 key 产生多份大字符串拷贝
                if (seen.add(entry.key())) {
                    out.add(entry);
                }
            }
        }
        return out;
    }

    private static LetterEntry toEntry(String subject, String body) {
        return new LetterEntry(subject, body,
            body.toLowerCase(Locale.ROOT).contains("{{wish}}"), digestKey(subject, body));
    }

    /** 流式忽略空白的子串匹配，不构造紧凑正文副本（HALO-042）。 */
    /** 去掉空白得到紧凑匹配串，避免保留整份正文双份拷贝（HALO-042）。 */
    private static String compactNeedle(String value) {
        if (value == null || value.isEmpty()) return "";
        var sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!Character.isWhitespace(c)) sb.append(c);
        }
        return sb.toString();
    }

    /** KMP 流式忽略空白匹配：单次线性扫描，正确处理重叠前缀（wish=aab、正文 aaab，HALO-042）。 */
    static boolean containsIgnoringWhitespace(String body, String compactNeedle) {
        if (body == null || compactNeedle == null || compactNeedle.isEmpty()) return false;
        int n = compactNeedle.length();
        int[] lps = new int[n];
        for (int i = 1, len = 0; i < n; ) {
            char c = compactNeedle.charAt(i);
            if (c == compactNeedle.charAt(len)) {
                lps[i++] = ++len;
            } else if (len > 0) {
                len = lps[len - 1];
            } else {
                lps[i++] = 0;
            }
        }
        int matched = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (Character.isWhitespace(c)) continue;
            while (matched > 0 && c != compactNeedle.charAt(matched)) {
                matched = lps[matched - 1];
            }
            if (c == compactNeedle.charAt(matched)) {
                matched++;
                if (matched == n) return true;
            }
        }
        return false;
    }

    private static int nightIndex(List<GoodnightLetter> tasks, GoodnightLetter current) {
        var name = current.getMetadata() == null ? null : current.getMetadata().getName();
        for (var i = 0; i < tasks.size(); i++) {
            var task = tasks.get(i);
            var taskName = task.getMetadata() == null ? null : task.getMetadata().getName();
            if (Objects.equals(name, taskName)) {
                return i;
            }
        }
        return -1;
    }

    /** 按分段 UTF-8 字节流式计算 SHA-256，不拼接完整正文副本。 */
    private static String digestKey(String subject, String body) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(String.valueOf(subject).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            md.update((byte) 0);
            if (body != null) {
                int chunk = 8192;
                for (int i = 0; i < body.length(); i += chunk) {
                    md.update(body.substring(i, Math.min(body.length(), i + chunk))
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            return java.util.HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            return String.valueOf(subject) + '|' + (body == null ? 0 : body.hashCode()) + '|'
                + (body == null ? 0 : body.length());
        }
    }

    private static List<Integer> shuffledOrder(int size, String email) {
        var order = new ArrayList<Integer>(size);
        for (var i = 0; i < size; i++) {
            order.add(i);
        }
        var random = new Random(("nucma-goodnight-2027|" + email).hashCode());
        for (var i = size - 1; i > 0; i--) {
            var j = random.nextInt(i + 1);
            Collections.swap(order, i, j);
        }
        return order;
    }

    private static List<GoodnightLetter.Letter> enabledLetters(GoodnightLetter.Spec spec) {
        var out = new ArrayList<GoodnightLetter.Letter>();
        if (spec.getLetters() == null) {
            return out;
        }
        for (var letter : spec.getLetters()) {
            if (letter != null && letter.isEnabled()) {
                out.add(letter);
            }
        }
        return out;
    }

    private static Plan.LetterSnapshot snapshot(GoodnightLetter.Letter letter, String defaultSubject) {
        /* 标题是给用户看的，作为邮件主题；署名等变量由信件正文自己写，后端不再拼装。 */
        var title = nz(letter.getTitle());
        var subject = !title.isEmpty() ? title
            : (!nz(letter.getSubject()).isEmpty() ? nz(letter.getSubject()) : defaultSubject);
        return new Plan.LetterSnapshot(subject == null ? "" : subject, nz(letter.getBody()), -1);
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static String nz(String value) {
        return value == null ? "" : value.trim();
    }
}
