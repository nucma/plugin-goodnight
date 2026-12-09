package run.halo.goodnight;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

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
        public record LetterSnapshot(String subject, String body, String sourceText) {}
    }

    /** 从任务配置生成分发计划（纯内存，无需访问存储）。 */
    public Mono<Plan> build(List<Signup> recipients, GoodnightLetter.Spec spec) {
        var byEmail = new LinkedHashMap<String, Plan.LetterSnapshot>();
        var letters = enabledLetters(spec);
        if (letters.isEmpty()) {
            return Mono.just(new Plan(byEmail));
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
        return Mono.just(new Plan(byEmail));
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
        var parts = new ArrayList<String>();
        if (!nz(letter.getSourceProvince()).isEmpty()) {
            parts.add(nz(letter.getSourceProvince()));
        }
        if (!nz(letter.getSourceCity()).isEmpty()
            && !nz(letter.getSourceCity()).equals(nz(letter.getSourceProvince()))) {
            parts.add(nz(letter.getSourceCity()));
        }
        var place = String.join("", parts);
        var who = nz(letter.getSourceNickname());
        var sourceText = "来自" + place + "的" + who + "来信";
        var subject = letter.getSubject() == null || letter.getSubject().isBlank()
            ? defaultSubject : letter.getSubject();
        return new Plan.LetterSnapshot(subject == null ? "" : subject,
            nz(letter.getBody()), sourceText);
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static String nz(String value) {
        return value == null ? "" : value.trim();
    }
}
