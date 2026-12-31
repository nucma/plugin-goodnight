package run.halo.goodnight;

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
 */
@Component
public class ExchangeDistributionService {

    /** 分发计划：邮箱（小写）→ 该收件人应收到的信件内容快照。 */
    public record Plan(Map<String, LetterSnapshot> byEmail) {
        public record LetterSnapshot(String subject, String body, int poolIndex) {}
    }

    private record LetterEntry(String subject, String body, String key) {}

    /** 从任务配置生成分发计划（纯内存，无需访问存储；CPU 计算切到 boundedElastic）。 */
    public Mono<Plan> build(List<Signup> recipients, GoodnightLetter.Spec spec) {
        return Mono.fromCallable(() -> buildSync(recipients, spec))
            .subscribeOn(Schedulers.boundedElastic());
    }

    private Plan buildSync(List<Signup> recipients, GoodnightLetter.Spec spec) {
        var byEmail = new LinkedHashMap<String, Plan.LetterSnapshot>();
        var letters = enabledLetters(spec);
        if (letters.isEmpty()) {
            return new Plan(byEmail);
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
            GoodnightLetter.Letter chosen;
            if (index != null && index >= 0 && index < letters.size()) {
                chosen = letters.get(index);
            } else {
                chosen = letters.get(cursor % letters.size());
                auto = true;
            }
            if (auto) {
                cursor++;
            }
            byEmail.put(email, snapshot(chosen, spec.getMailSubject()));
        }
        return new Plan(byEmail);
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
        var byEmail = new LinkedHashMap<String, Plan.LetterSnapshot>();
        if (entries.isEmpty()) {
            return new Plan(byEmail);
        }
        int nightIndex = nightIndex(tasks, current);
        if (nightIndex < 0) {
            return new Plan(byEmail);
        }
        // 预先把每封信的正文压成无空白串、并标记是否含 {{WISH}} 占位符：
        // 旧实现对每个收件人 × 每封信都重新 compact 一遍 2MB 正文，人数一多保存/预览极慢。
        var size = entries.size();
        var compactBodies = new String[size];
        var hasWishToken = new boolean[size];
        for (int i = 0; i < size; i++) {
            var body = entries.get(i).body();
            compactBodies[i] = compact(body);
            hasWishToken[i] = body.toLowerCase(Locale.ROOT).contains("{{wish}}");
        }
        for (var signup : recipients) {
            var s = signup.getSpec();
            if (s == null || s.getEmail() == null) {
                continue;
            }
            var email = normalize(s.getEmail());
            var wishCompact = compact(nz(s.getWish()));
            int seen = 0;
            int chosenIdx = -1;
            // 按该邮箱的固定排列找第 nightIndex 个可用信件（不重复、不把本人寄语发回本人）
            for (var idx : shuffledOrder(size, email)) {
                boolean blocked = hasWishToken[idx]
                    || (!wishCompact.isEmpty() && compactBodies[idx].contains(wishCompact));
                if (blocked) {
                    continue;
                }
                if (seen == nightIndex) {
                    chosenIdx = idx;
                    break;
                }
                seen++;
            }
            if (chosenIdx < 0) {
                continue;
            }
            var chosen = entries.get(chosenIdx);
            byEmail.put(email, new Plan.LetterSnapshot(chosen.subject(), chosen.body(), nightIndex));
        }
        return new Plan(byEmail);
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
                // 用摘要做去重键，避免把整份正文拼接成 key 产生多份大字符串拷贝
                var key = digestKey(snap.subject(), snap.body());
                if (seen.add(key)) {
                    out.add(new LetterEntry(snap.subject(), snap.body(), key));
                }
            }
        }
        return out;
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

    private static String compact(String value) {
        var sb = new StringBuilder(value.length());
        for (var i = 0; i < value.length(); i++) {
            var ch = value.charAt(i);
            if (!Character.isWhitespace(ch)) {
                sb.append(ch);
            }
        }
        return sb.toString();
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
