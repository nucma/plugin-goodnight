package run.halo.goodnight;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 大体积正文外置存储：避免把数 MB 的 HTML 正文重复写进 GoodnightLetter CRD。
 *
 * <p>背景：Halo R2DBC 更新扩展行时会调用 ExtensionStore.toString() 对 byte[] 执行 Arrays.toString，
 * 7MB 的行会被展开成数千万字符的临时字符串，在内存紧张的服务器上直接触发 Java heap space OOM，
 * 导致 status（sent/enabled）永远写不进去而反复重发。</p>
 *
 * <p>规则：
 * <ul>
 *   <li>超过 {@link #MAX_INLINE_CHARS} 字符且尚未外置的正文，按 SHA-256 哈希落盘为单个 txt 文件；
 *       同内容（如 mailBody 与 letters[0].body 的副本）只存一份文件，CRD 字段替换为 gnbody:&lt;hash&gt; 引用。</li>
 *   <li>小正文原样保留在 CRD 内，完全兼容历史数据；外置/还原操作均幂等。</li>
 *   <li>还原失败（文件丢失/读取异常）返回空串并告警，绝不把 gnbody: 字面量当邮件正文发出去。</li>
 *   <li>文件存放在 halo.work-dir/goodnight-bodies 下（线上挂载在持久化卷内，升级/重启不丢）。</li>
 * </ul>
 */
@Slf4j
@Component
public class GoodnightLetterBodyStore {

    static final int MAX_INLINE_CHARS = 64 * 1024;
    static final String REF_PREFIX = "gnbody:";
    private static final int REF_LENGTH = REF_PREFIX.length() + 64;
    /** 内存缓存条数与总字符上限：10M 字符中文 HTML 在堆内约 20MB，缓存过多会压垮小内存服务器。 */
    private static final int CACHE_CAPACITY = 4;
    private static final long CACHE_MAX_CHARS = 4_000_000L;
    /** 外置正文目录配额：文件数与总字节上限，超出直接拒绝新写入（不删已有文件，避免误删在用正文）。 */
    static final int MAX_STORED_FILES = 512;
    static final long MAX_STORED_BYTES = 256L * 1024 * 1024;
    /** 残留 .tmp 文件超过该时长视为写入中断遗留，可安全清理。 */
    private static final long STALE_TMP_MS = 60L * 60_000L;

    private final Path directory;
    private final Map<String, String> cache = new LinkedHashMap<>(16, 0.75f, true);
    private long cacheChars = 0L;

    @org.springframework.beans.factory.annotation.Autowired
    public GoodnightLetterBodyStore(org.springframework.context.ApplicationContext context) {
        this.directory = resolveWorkDir(context).resolve("goodnight-bodies");
        log.info("晚安信正文外置存储目录已确定为: {}", this.directory);
    }

    /** 解析 Halo 主应用工作目录：优先 Environment 属性，再沿父上下文反射读取 HaloProperties.getWorkDir()。 */
    static Path resolveWorkDir(org.springframework.context.ApplicationContext context) {
        String workDir = null;
        for (org.springframework.context.ApplicationContext cur = context; cur != null && (workDir == null || workDir.isBlank()); cur = cur.getParent()) {
            workDir = cur.getEnvironment().getProperty("halo.work-dir");
        }
        if (workDir == null || workDir.isBlank()) {
            workDir = System.getProperty("halo.work-dir");
        }
        if (workDir == null || workDir.isBlank()) {
            workDir = System.getenv("HALO_WORK_DIR");
        }
        if (workDir != null && !workDir.isBlank()) return Path.of(workDir);

        // 最可靠来源：Halo 插件 jar 固定部署在 <workdir>/plugins/ 下，从插件 CodeSource 路径直接反推 workdir
        try {
            var cs = GoodnightLetterBodyStore.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                Path loc = Path.of(cs.getLocation().toURI()).toAbsolutePath().normalize();
                for (Path p = loc; p != null; p = p.getParent()) {
                    var fn = p.getFileName();
                    if (fn != null && "plugins".equalsIgnoreCase(fn.toString()) && p.getParent() != null) {
                        return p.getParent();
                    }
                }
            }
        } catch (Exception ignored) {
            // 回退默认 ~/.halo2（Halo 默认挂载卷路径）
        }
        return Path.of(System.getProperty("user.home") + "/.halo2");
    }

    /** 测试或指定目录场景直接构造。 */
    public GoodnightLetterBodyStore(Path directory) {
        this.directory = directory;
    }

    public Path directory() {
        return directory;
    }

    static boolean isRef(String value) {
        if (value == null || value.length() != REF_LENGTH || !value.startsWith(REF_PREFIX)) {
            return false;
        }
        for (int i = REF_PREFIX.length(); i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return false;
        }
        return true;
    }

    /**
     * 将超限内联正文写入哈希文件并把字段替换为引用（原地修改）。
     *
     * @return 是否发生外置变更
     */
    public boolean offload(GoodnightLetter letter) {
        if (letter == null || letter.getSpec() == null) return false;
        var spec = letter.getSpec();
        boolean changed = false;
        String mailBody = spec.getMailBody();
        if (needsOffload(mailBody)) {
            spec.setMailBody(writeRef(mailBody));
            changed = true;
        }
        if (spec.getLetters() != null) {
            for (var item : spec.getLetters()) {
                if (item != null && needsOffload(item.getBody())) {
                    item.setBody(writeRef(item.getBody()));
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** 把一段正文写入外置存储并返回可存进 CRD 的值（大正文返回 gnbody: 引用，小正文原样返回）。 */
    public String store(String body) {
        if (body == null || body.length() <= MAX_INLINE_CHARS) {
            return body == null ? "" : body;
        }
        return writeRef(body);
    }

    /** 把 gnbody: 引用还原为真实正文（原地修改并返回同一实例；幂等）。 */
    public GoodnightLetter hydrate(GoodnightLetter letter) {
        if (letter == null || letter.getSpec() == null) return letter;
        var spec = letter.getSpec();
        spec.setMailBody(readIfRef(spec.getMailBody()));
        if (spec.getLetters() != null) {
            for (var item : spec.getLetters()) {
                if (item != null) item.setBody(readIfRef(item.getBody()));
            }
        }
        return letter;
    }

    private static boolean needsOffload(String value) {
        return value != null && value.length() > MAX_INLINE_CHARS && !isRef(value);
    }

    /**
     * 流式存储已合并好的外置正文文件：按块计算 SHA-256 并原子移动落盘，不读入完整字符串、不写内存缓存，
     * 避免大正文（如 10MB HTML，Java UTF-16 下约 20MB char[]）在合并阶段占用上百 MB 堆内存触发 OOM。
     */
    public String storeFile(Path sourceFile) {
        if (sourceFile == null || !Files.isRegularFile(sourceFile)) {
            return "";
        }
        try {
            Files.createDirectories(directory);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (java.io.InputStream in = new java.io.BufferedInputStream(
                    Files.newInputStream(sourceFile), 64 * 1024)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (n > 0) md.update(buf, 0, n);
                }
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : md.digest()) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            }
            String hash = hex.toString();
            Path target = directory.resolve(hash + ".txt");
            long size = Files.size(sourceFile);
            if (!Files.isRegularFile(target) || Files.size(target) != size) {
                ensureQuota(target, size);
                Path tmp = directory.resolve(hash + ".tmp-" + java.util.UUID.randomUUID() + ".tmp");
                try {
                    Files.copy(sourceFile, tmp, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
            restrictPermissions(target);
            return REF_PREFIX + hash;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256 算法", e);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("正文外置存储写入失败，未保存：请检查服务器磁盘空间或目录权限（"
                + directory + "）", e);
        }
    }

    /** 只读取还原值、不改动任何 CRD 对象：供后台列表/详情组装视图时安全使用。 */
    public String resolveBody(String bodyOrRef) {
        return readIfRef(bodyOrRef);
    }

    private String readIfRef(String value) {
        if (!isRef(value)) return value;
        return readBody(value.substring(REF_PREFIX.length()));
    }

    private String readBody(String hash) {
        String cached;
        synchronized (this) {
            cached = cache.get(hash);
        }
        if (cached != null) return cached;
        Path file = directory.resolve(hash + ".txt");
        // 文件 IO 不持有对象锁，避免慢磁盘阻塞其它读写
        String body;
        try {
            body = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            log.error("晚安信外置正文读取失败（{}）：{}，本次读取置空以防发出引用字面量", file, e.toString());
            return "";
        }
        putCache(hash, body);
        return body;
    }

    private synchronized void putCache(String hash, String body) {
        if (body != null && body.length() > CACHE_MAX_CHARS) {
            return; // 超大正文不进内存缓存，避免一次缓存塞满堆
        }
        var old = cache.put(hash, body);
        if (old != null) {
            cacheChars -= old.length();
        }
        cacheChars += body == null ? 0 : body.length();
        var it = cache.entrySet().iterator();
        while (it.hasNext() && (cache.size() > CACHE_CAPACITY || cacheChars > CACHE_MAX_CHARS)) {
            var eldest = it.next();
            cacheChars -= eldest.getValue() == null ? 0 : eldest.getValue().length();
            it.remove();
        }
    }

    private String writeRef(String body) {
        String hash = sha256Hex(body);
        Path target = directory.resolve(hash + ".txt");
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            Files.createDirectories(directory);
            if (!Files.isRegularFile(target) || Files.size(target) != bytes.length) {
                ensureQuota(target, bytes.length);
                Path tmp = directory.resolve(hash + ".tmp-" + java.util.UUID.randomUUID() + ".tmp");
                try {
                    Files.write(tmp, bytes);
                    try {
                        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
            restrictPermissions(target);
            putCache(hash, body);
            return REF_PREFIX + hash;
        } catch (IOException | RuntimeException e) {
            // 写盘失败绝不能把超长正文留在 CRD 里引发 OOM，也不绝不能截断正文丢失内容：
            // 这里抛出受检运行时异常由上层报错返回前端，而不是把未落盘的大字段写进数据库。
            throw new IllegalStateException("正文外置存储写入失败，未保存：请检查服务器磁盘空间或目录权限（"
                + directory + "）", e);
        }
    }

    /**
     * 写入前检查外置目录配额并清理中断遗留的临时文件；已有同内容文件（target）不计入新增。
     * 超限抛错由调用方转成明确提示，绝不静默丢弃正文或删除在用文件。
     */
    private synchronized void ensureQuota(Path target, long incomingBytes) {
        try {
            Files.createDirectories(directory);
            long now = System.currentTimeMillis();
            int files = 0;
            long bytes = 0;
            try (var stream = Files.list(directory)) {
                for (var path : (Iterable<Path>) stream::iterator) {
                    var filename = path.getFileName() == null ? "" : path.getFileName().toString();
                    try {
                        if (filename.endsWith(".tmp")) {
                            if (now - Files.getLastModifiedTime(path).toMillis() > STALE_TMP_MS) {
                                Files.deleteIfExists(path);
                            }
                            continue;
                        }
                        if (!filename.endsWith(".txt")) continue;
                        if (target != null && target.getFileName() != null
                            && filename.equals(target.getFileName().toString())) {
                            continue;
                        }
                        files++;
                        bytes += Files.size(path);
                    } catch (IOException ignored) {
                        // 单个文件被并发删除/不可读时跳过，不影响配额判断
                    }
                }
            }
            if (incomingBytes > MAX_STORED_BYTES || files >= MAX_STORED_FILES
                || bytes + incomingBytes > MAX_STORED_BYTES) {
                long mb = MAX_STORED_BYTES / (1024 * 1024);
                throw new IllegalStateException("晚安信正文外置存储配额已满（最多 " + MAX_STORED_FILES
                    + " 个文件 / " + mb + " MB），请删除旧任务或联系管理员清理后再保存");
            }
        } catch (IOException e) {
            throw new IllegalStateException("晚安信正文外置存储目录不可用：" + directory, e);
        }
    }

    /** 外置正文文件仅属主可读写（0600），避免同机其它用户读取邮件正文。 */
    static void restrictPermissions(Path file) {
        try {
            if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        } catch (Exception ignored) {
            // 非 POSIX 文件系统（Windows）忽略
        }
    }

    private static String sha256Hex(String body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256 算法", e);
        }
    }
}
