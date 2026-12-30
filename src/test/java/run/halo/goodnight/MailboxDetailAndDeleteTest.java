package run.halo.goodnight;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 邮件明细只读列表 + 自选删除测试：内置最小内存 IMAP 服务器做真实 IMAP 协议交互。 */
class MailboxDetailAndDeleteTest {

    private static final class Msg {
        final long uid;
        final String subject;
        final String fromAddr;
        final String toAddr;
        final long size;
        final long dateMillis;
        final String dateHeader;
        final boolean seen;
        volatile boolean deleted;

        Msg(long uid, String subject, String fromAddr, String toAddr, long size, long dateMillis) {
            this.uid = uid;
            this.subject = subject;
            this.fromAddr = fromAddr;
            this.toAddr = toAddr;
            this.size = size;
            this.dateMillis = dateMillis;
            this.dateHeader = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(dateMillis), java.time.ZoneId.of("GMT+08:00")).format(DateTimeFormatter.RFC_1123_DATE_TIME);
            this.seen = true;
        }
    }

    /** 极简内存 IMAP 服务器：支持 LOGIN/ID/LIST/SELECT/EXAMINE/STATUS/GETQUOTAROOT/FETCH/STORE/EXPUNGE/CLOSE/LOGOUT。 */
    private static final class MiniImapServer implements AutoCloseable {
        private final ServerSocket server;
        private final Map<String, List<Msg>> folders = new LinkedHashMap<>();
        private final Map<String, String> attrs = new LinkedHashMap<>();
        private final Map<String, Long> uidValidities = new LinkedHashMap<>();
        final List<String> fetchCommands = new CopyOnWriteArrayList<>();
        final Set<String> failingSelectFolders = ConcurrentHashMap.newKeySet();
        private volatile boolean running = true;

        MiniImapServer() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this::acceptLoop, "mini-imap-accept");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return server.getLocalPort();
        }

        synchronized void addFolder(String name, String attr) {
            folders.put(name, new CopyOnWriteArrayList<>());
            attrs.put(name, attr);
            uidValidities.put(name, 1L);
        }

        synchronized void setUidValidity(String name, long value) {
            uidValidities.put(name, value);
        }

        synchronized void addMsg(String folder, long uid, String subject, String from, String to,
                                 long size, long timeMillis) {
            folders.get(folder).add(new Msg(uid, subject, from, to, size, timeMillis));
        }

        int folderCount(String name) {
            return folders.get(name).size();
        }

        private long totalStorageKb() {
            long bytes = 0;
            for (var list : folders.values()) {
                for (var m : list) bytes += m.size;
            }
            return Math.max(1, bytes / 1024);
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket s = server.accept();
                    Thread w = new Thread(() -> handle(s), "mini-imap-conn");
                    w.setDaemon(true);
                    w.start();
                } catch (IOException e) {
                    if (!running) return;
                }
            }
        }

        private String firstArg(String line) {
            String t = line.trim();
            int sp = t.indexOf(' ');
            String after = sp >= 0 ? t.substring(sp + 1).trim() : t;
            if (after.startsWith("\"")) {
                int end = after.indexOf('\"', 1);
                return end > 0 ? after.substring(1, end) : after.substring(1);
            }
            int sp2 = after.indexOf(' ');
            return sp2 >= 0 ? after.substring(0, sp2) : after;
        }

        private List<String> quoted(String line) {
            var out = new ArrayList<String>();
            Matcher m = Pattern.compile("\"([^\"]*)\"").matcher(line);
            while (m.find()) out.add(m.group(1));
            return out;
        }

        private void handle(Socket socket) {
            try (socket) {
                socket.setSoTimeout(20000);
                OutputStream out = socket.getOutputStream();
                BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                write(out, "* OK [CAPABILITY IMAP4rev1 UIDPLUS QUOTA] mini IMAP ready\r\n");
                String selected = null;
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    int space = line.indexOf(' ');
                    if (space <= 0) continue;
                    String tag = line.substring(0, space);
                    String rest = line.substring(space + 1);
                    String upper = rest.toUpperCase(Locale.ROOT).trim();

                    synchronized (this) {
                        if (upper.startsWith("CAPABILITY")) {
                            write(out, "* CAPABILITY IMAP4rev1 UIDPLUS QUOTA\r\n");
                            write(out, tag + " OK CAPABILITY completed\r\n");
                        } else if (upper.startsWith("LOGIN")) {
                            write(out, tag + " OK LOGIN completed\r\n");
                        } else if (upper.startsWith("ID ")) {
                            write(out, tag + " OK ID completed\r\n");
                        } else if (upper.startsWith("LOGOUT")) {
                            write(out, "* BYE mini closing\r\n");
                            write(out, tag + " OK LOGOUT completed\r\n");
                            return;
                        } else if (upper.startsWith("NOOP") || upper.startsWith("ENABLE")) {
                            write(out, tag + " OK completed\r\n");
                        } else if (upper.startsWith("LIST") || upper.startsWith("LSUB")) {
                            var qs = quoted(rest);
                            String ref = qs.size() >= 1 ? qs.get(0) : "";
                            String pattern = qs.size() >= 2 ? qs.get(qs.size() - 1) : "*";
                            for (var e : folders.entrySet()) {
                                if (matchesMailbox(ref, pattern, e.getKey())) {
                                    write(out, "* LIST (" + attrs.get(e.getKey()) + ") \"/\" \"" + e.getKey() + "\"\r\n");
                                }
                            }
                            write(out, tag + " OK LIST completed\r\n");
                        } else if (upper.startsWith("SELECT ") || upper.startsWith("EXAMINE ")) {
                            String name = firstArg(rest);
                            if (!folders.containsKey(name)) {
                                write(out, tag + " NO Mailbox does not exist\r\n");
                                continue;
                            }
                            if (failingSelectFolders.contains(name)) {
                                write(out, tag + " NO Simulated folder open failure\r\n");
                                continue;
                            }
                            selected = name;
                            var list = folders.get(name);
                            write(out, "* " + list.size() + " EXISTS\r\n");
                            write(out, "* 0 RECENT\r\n");
                            write(out, "* OK [UIDVALIDITY " + uidValidities.get(name) + "] UIDs valid\r\n");
                            write(out, "* OK [UIDNEXT 900] Predicted next UID\r\n");
                            write(out, tag + " OK [" + (upper.startsWith("EXAMINE") ? "READ-ONLY" : "READ-WRITE")
                                + "] completed\r\n");
                        } else if (upper.startsWith("CLOSE") || upper.startsWith("UNSELECT")) {
                            selected = null;
                            write(out, tag + " OK CLOSE completed\r\n");
                        } else if (upper.startsWith("STATUS")) {
                            var qs = quoted(rest);
                            String name = qs.get(0);
                            write(out, "* STATUS \"" + name + "\" (MESSAGES " + folders.get(name).size()
                                + " UIDNEXT 900)\r\n");
                            write(out, tag + " OK STATUS completed\r\n");
                        } else if (upper.startsWith("GETQUOTAROOT")) {
                            write(out, "* QUOTAROOT \"INBOX\" \"\"\r\n");
                            write(out, "* QUOTA \"\" (STORAGE " + totalStorageKb() + " 1048576)\r\n");
                            write(out, tag + " OK GETQUOTAROOT completed\r\n");
                        } else if (upper.startsWith("GETQUOTA")) {
                            write(out, "* QUOTA \"\" (STORAGE " + totalStorageKb() + " 1048576)\r\n");
                            write(out, tag + " OK GETQUOTA completed\r\n");
                        } else if (upper.startsWith("FETCH") || upper.startsWith("UID FETCH")) {
                            fetchCommands.add(rest.trim());
                            boolean byUid = upper.startsWith("UID FETCH");
                            if (selected == null) {
                                write(out, tag + " NO No mailbox selected\r\n");
                                continue;
                            }
                            String spec = parseSeqSpec(rest);
                            var list = folders.get(selected);
                            for (int i = 0; i < list.size(); i++) {
                                Msg m = list.get(i);
                                long seqNum = i + 1L;
                                if (matchesSet(byUid ? m.uid : seqNum, spec)) {
                                    writeFetchLine(out, i + 1, m);
                                }
                            }
                            write(out, tag + " OK FETCH completed\r\n");
                        } else if (upper.startsWith("STORE") || upper.startsWith("UID STORE")) {
                            boolean byUid = upper.startsWith("UID STORE");
                            if (selected == null) {
                                write(out, tag + " NO No mailbox selected\r\n");
                                continue;
                            }
                            String spec = parseSeqSpec(rest);
                            boolean addFlag = !upper.contains(" -FLAGS") && !upper.contains("-FLAGS.SILENT");
                            boolean deletedFlag = upper.contains("\\DELETED");
                            var list = folders.get(selected);
                            for (int i = 0; i < list.size(); i++) {
                                Msg m = list.get(i);
                                long seqNum = i + 1L;
                                if (matchesSet(byUid ? m.uid : seqNum, spec)) {
                                    if (deletedFlag) m.deleted = addFlag;
                                    write(out, "* " + (i + 1) + " FETCH (FLAGS (" + flagsOf(m) + "))\r\n");
                                }
                            }
                            write(out, tag + " OK STORE completed\r\n");
                        } else if (upper.startsWith("EXPUNGE") || upper.startsWith("UID EXPUNGE")) {
                            if (selected == null) {
                                write(out, tag + " NO No mailbox selected\r\n");
                                continue;
                            }
                            boolean uidExpunge = upper.startsWith("UID EXPUNGE");
                            String spec = uidExpunge ? parseSeqSpec(rest) : null;
                            var list = folders.get(selected);
                            // 从后往前删，序号序列不会向前错位
                            for (int i = list.size() - 1; i >= 0; i--) {
                                Msg m = list.get(i);
                                boolean match = m.deleted && (spec == null || matchesSet(m.uid, spec));
                                if (match) {
                                    list.remove(i);
                                    write(out, "* " + (i + 1) + " EXPUNGE\r\n");
                                }
                            }
                            write(out, tag + " OK EXPUNGE completed\r\n");
                        } else {
                            write(out, tag + " OK completed\r\n");
                        }
                    }
                }
            } catch (Exception ignored) {
                // 连接关闭即结束
            }
        }

        private String flagsOf(Msg m) {
            String base = m.seen ? "\\Seen" : "";
            String del = m.deleted ? "\\Deleted" : "";
            String both = (base + " " + del).trim();
            return both;
        }

        private void writeFetchLine(OutputStream out, int seq, Msg m) throws IOException {
            String fromMailbox = m.fromAddr.split("@")[0];
            String toMailbox = m.toAddr.split("@")[0];
            String env = "(\"" + m.dateHeader + "\" \"" + m.subject + "\" ((NIL NIL \"" + fromMailbox
                + "\" \"example.com\")) NIL NIL ((NIL NIL \"" + toMailbox + "\" \"example.com\")) NIL NIL NIL \"<m"
                + m.uid + "@mini>\")";
            String internalDate = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(m.dateMillis),
                java.time.ZoneId.of("GMT+08:00")).format(DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss Z", Locale.ENGLISH));
            write(out, "* " + seq + " FETCH (UID " + m.uid + " FLAGS (" + flagsOf(m)
                + ") INTERNALDATE \"" + internalDate + "\" RFC822.SIZE " + m.size + " ENVELOPE " + env + ")\r\n");
        }

        private String parseSeqSpec(String rest) {
            String trimmed = rest.trim();
            // 去掉结尾的 ( ... ) 参数部分与开头的 FETCH / UID FETCH / STORE / UID STORE
            String body = trimmed.replaceFirst("(?i)^(UID\\s+)?(FETCH|STORE|EXPUNGE)\\s+", "").trim();
            String seq = body.split("\\s+", 2)[0];
            return seq.replace("\"", "");
        }

        private boolean matchesSet(long value, String spec) {
            if (spec == null || spec.isEmpty() || spec.equals("*")) return true;
            for (String part : spec.split(",")) {
                String p = part.trim();
                if (p.isEmpty()) continue;
                if (p.contains(":")) {
                    String[] ends = p.split(":");
                    long a = ends[0].equals("*") ? Long.MAX_VALUE : Long.parseLong(ends[0]);
                    long b = ends[1].equals("*") ? Long.MAX_VALUE : Long.parseLong(ends[1]);
                    long lo = Math.min(a, b), hi = Math.max(a, b);
                    if (value >= lo && value <= hi) return true;
                } else if (Long.parseLong(p) == value) {
                    return true;
                }
            }
            return false;
        }

        private boolean matchesMailbox(String ref, String pattern, String name) {
            if (pattern == null || pattern.equals("*")) return true;
            return pattern.equalsIgnoreCase(name);
        }

        private static void write(OutputStream out, String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            server.close();
        }
    }

    private MiniImapServer newServer() throws Exception {
        var s = new MiniImapServer();
        s.addFolder("INBOX", "");
        s.addFolder("Drafts", "\\Drafts");
        s.addFolder("Trash", "\\Trash");
        s.addFolder("Sent Messages", "\\Sent");
        long t0 = ZonedDateTime.of(2026, 12, 20, 10, 0, 0, 0, java.time.ZoneId.of("Asia/Shanghai"))
            .toInstant().toEpochMilli();
        // 收件箱 2 封、草稿 1 封：绝不能出现在列表或删除里
        s.addMsg("INBOX", 1, "inbox-important-1", "friend@qq.com", "me@example.com", 100_000, t0);
        s.addMsg("INBOX", 2, "inbox-important-2", "bank@qq.com", "me@example.com", 200_000, t0 + 1000);
        s.addMsg("Drafts", 3, "draft-unfinished", "me@example.com", "x@qq.com", 50_000, t0 + 2000);
        // 垃圾箱 2 封、已发送 3 封
        s.addMsg("Trash", 10, "trash-oldest", "a@qq.com", "me@example.com", 1_000_000, t0 + 10_000);
        s.addMsg("Trash", 11, "trash-newer", "b@qq.com", "me@example.com", 2_000_000, t0 + 40_000);
        s.addMsg("Sent Messages", 20, "sent-old", "me@example.com", "u1@qq.com", 3_000_000, t0 + 20_000);
        s.addMsg("Sent Messages", 21, "sent-big", "me@example.com", "u2@qq.com", 12_000_000, t0 + 30_000);
        s.addMsg("Sent Messages", 22, "sent-new", "me@example.com", "u3@qq.com", 4_000_000, t0 + 50_000);
        return s;
    }

    private GoodnightSetting.MailAccount testAccount(int port) {
        var acc = HaloMailService.systemAccountOf("127.0.0.1", "me@example.com", "auth");
        return acc;
    }

    @Test
    void listsOnlyTrashAndSentWithRealSubjectsSizesAndUids() throws Exception {
        try (var server = newServer()) {
            var service = new MailboxCleanupService(mockStore(), mockClient());
            var view = service.listMessagesSync(testAccount(server.port()), 200, "oldest",
                server.port(), false);

            assertThat(view.ok()).isTrue();
            // 可清理 5 封（2 垃圾箱 + 3 已发送），收件箱 2 封与草稿 1 封不计入
            assertThat(view.totalCount()).isEqualTo(5);
            assertThat(view.trashCount()).isEqualTo(2);
            assertThat(view.sentCount()).isEqualTo(3);
            long expectedCleanable = 1_000_000 + 2_000_000 + 3_000_000 + 12_000_000 + 4_000_000;
            assertThat(view.totalBytes()).isEqualTo(expectedCleanable);
            assertThat(view.truncated()).isFalse();
            // 邮箱总占用含收件箱与草稿（350KB），大于可清理合计
            assertThat(view.usedBytes()).isGreaterThan(view.totalBytes());

            assertThat(view.messages()).hasSize(5);
            assertThat(view.messages()).extracting(MailboxCleanupService.MailboxMessageItem::subject)
                .containsExactly("trash-oldest", "sent-old", "sent-big", "trash-newer", "sent-new")
                .noneMatch(s -> s.contains("inbox") || s.contains("draft"));
            // UID 与文件夹全名准确（供后续按 UID 删除）
            var first = view.messages().get(0);
            assertThat(first.uid()).isEqualTo(10L);
            assertThat(first.folder()).isEqualTo("Trash");
            assertThat(first.folderType()).isEqualTo("trash");

            // 从大到小排序：第一封是 sent-big（12MB，uid=21）
            var bySize = service.listMessagesSync(testAccount(server.port()), 2, "largest",
                server.port(), false);
            assertThat(bySize.truncated()).isTrue();
            assertThat(bySize.messages().get(0).uid()).isEqualTo(21L);
            assertThat(bySize.messages().get(0).sizeBytes()).isEqualTo(12_000_000L);
        }
    }

    @Test
    void deletesOnlySelectedMessagesAndReallyRemovesThemFromServer() throws Exception {
        try (var server = newServer()) {
            var service = new MailboxCleanupService(mockStore(), mockClient());
            var before = service.listMessagesSync(testAccount(server.port()), 200, "oldest",
                server.port(), false);
            assertThat(before.totalCount()).isEqualTo(5);

            // 只勾选 sent-big（uid=21）和 trash-oldest（uid=10）
            var selected = List.of(
                new MailboxCleanupService.MailboxDeleteKey("Sent Messages", 21L, 1L),
                new MailboxCleanupService.MailboxDeleteKey("Trash", 10L, 1L));

            var result = service.deleteSelectedSync(testAccount(server.port()), selected, server.port(), false);
            assertThat(result.ok()).isTrue();
            assertThat(result.deleted()).isEqualTo(2);
            assertThat(result.freedBytes()).isEqualTo(12_000_000L + 1_000_000L);

            // 重新从服务器拉列表：被选中的 2 封确实消失，另外 3 封还在
            var after = service.listMessagesSync(testAccount(server.port()), 200, "oldest",
                server.port(), false);
            assertThat(after.totalCount()).isEqualTo(3);
            assertThat(after.messages()).extracting(MailboxCleanupService.MailboxMessageItem::subject)
                .containsExactly("sent-old", "trash-newer", "sent-new");

            // 收件箱与草稿箱在服务器上原封未动
            assertThat(server.folderCount("INBOX")).isEqualTo(2);
            assertThat(server.folderCount("Drafts")).isEqualTo(1);
        }
    }

    @Test
    void forgedDeleteOnInboxIsRejectedAndUnknownUidCountedNotFound() throws Exception {
        try (var server = newServer()) {
            var service = new MailboxCleanupService(mockStore(), mockClient());

            // 伪造请求试图删收件箱 + 已发送里一个不存在 UID
            var forged = List.of(
                new MailboxCleanupService.MailboxDeleteKey("INBOX", 1L, null),
                new MailboxCleanupService.MailboxDeleteKey("Sent Messages", 99999L, null));
            var result = service.deleteSelectedSync(testAccount(server.port()), forged, server.port(), false);

            assertThat(result.deleted()).isZero();
            assertThat(result.rejected()).isEqualTo(1);
            assertThat(result.notFound()).isEqualTo(1);
            assertThat(server.folderCount("INBOX")).isEqualTo(2);
            assertThat(server.folderCount("Sent Messages")).isEqualTo(3);
        }
    }

    @Test
    void listingBatchesUidFetchesInsteadOfOneNetworkRoundtripPerMessage() throws Exception {
        try (var server = newServer()) {
            long t0 = System.currentTimeMillis();
            for (int i = 0; i < 300; i++) {
                server.addMsg("Sent Messages", 1000 + i, "bulk-sent-" + i,
                    "me@example.com", "u" + i + "@qq.com", 50_000, t0 + i * 1000L);
            }
            var service = new MailboxCleanupService(mockStore(), mockClient());
            server.fetchCommands.clear();

            var view = service.listMessagesSync(testAccount(server.port()), 50, "oldest",
                server.port(), false);

            assertThat(view.ok()).isTrue();
            assertThat(view.totalCount()).isEqualTo(305); // 2 trash + 3 original sent + 300 bulk
            assertThat(view.truncated()).isTrue();
            assertThat(view.messages()).hasSize(50);
            // 列表返回的每封都带上了 UIDVALIDITY，供删除时核对
            assertThat(view.messages()).allMatch(m -> m.uid() > 0 && Long.valueOf(1L).equals(m.uidValidity()));
            // 不允许出现「单封序号 + 只抓 UID」的 N+1 请求（如 FETCH 42 (UID)）
            for (String cmd : server.fetchCommands) {
                String c = cmd.toUpperCase(Locale.ROOT);
                if (c.startsWith("FETCH ")) {
                    assertThat(c).as("UID 必须随批量 FETCH 一次拉取，不允许单封补抓 UID: %s", cmd)
                        .doesNotMatch("^FETCH \\d+ \\(UID\\).*$");
                }
            }
        }
    }

    @Test
    void staleUidValidityDeleteIsSafelySkippedWithoutDeletingAnything() throws Exception {
        try (var server = newServer()) {
            var service = new MailboxCleanupService(mockStore(), mockClient());
            var listed = service.listMessagesSync(testAccount(server.port()), 200, "oldest",
                server.port(), false);
            var first = listed.messages().get(0);
            assertThat(first.subject()).isEqualTo("trash-oldest");

            // 模拟两次连接之间服务器邮箱索引重建：UIDVALIDITY 从 1 变成 2，UID=10 现在指向另一封邮件
            server.setUidValidity("Trash", 2L);
            var staleKeys = List.of(
                new MailboxCleanupService.MailboxDeleteKey("Trash", first.uid(), first.uidValidity()));
            var result = service.deleteSelectedSync(testAccount(server.port()), staleKeys, server.port(), false);

            assertThat(result.deleted()).isZero();
            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("索引已变化");
            assertThat(result.logs()).anyMatch(l -> l.contains("UIDVALIDITY"));
            // 文件夹里一封都没少
            assertThat(server.folderCount("Trash")).isEqualTo(2);
            var after = service.listMessagesSync(testAccount(server.port()), 200, "oldest",
                server.port(), false);
            assertThat(after.messages()).extracting(MailboxCleanupService.MailboxMessageItem::subject)
                .contains("trash-oldest");
        }
    }

    @Test
    void oneFolderFailureDoesNotDiscardSuccessfulDeletesInOtherFolders() throws Exception {
        try (var server = newServer()) {
            // 「已发送」文件夹模拟 SELECT 失败（打不开/服务器拒绝）
            server.failingSelectFolders.add("Sent Messages");
            var service = new MailboxCleanupService(mockStore(), mockClient());

            // 故意把会失败的「已发送」放在最前面，验证前一个文件夹失败后仍继续处理后一个文件夹
            var mixed = List.of(
                new MailboxCleanupService.MailboxDeleteKey("Sent Messages", 21L, 1L),
                new MailboxCleanupService.MailboxDeleteKey("Trash", 10L, 1L),
                new MailboxCleanupService.MailboxDeleteKey("Trash", 11L, 1L));
            var result = service.deleteSelectedSync(testAccount(server.port()), mixed, server.port(), false);

            // 垃圾箱实际删掉的 2 封必须如实计数并保留在结果里，不能因已发送打不开而报 0 封
            assertThat(result.deleted()).isEqualTo(2);
            assertThat(result.ok()).isTrue();
            assertThat(result.freedBytes()).isEqualTo(3_000_000L);
            assertThat(result.logs()).anyMatch(l -> l.contains("未确认删除成功") && l.contains("1 封"));
            assertThat(server.folderCount("Trash")).isZero();
            assertThat(server.folderCount("Sent Messages")).isEqualTo(3);
        }
    }

    @Test
    void errorMessagesHaveNoDoublePrefixAndExplainTimeoutHonestly() {
        var normal = MailboxCleanupService.errorDeleteResult("halo-system", 2,
            new RuntimeException("wrapped", new IllegalStateException("Connection refused")));
        assertThat(normal.message()).startsWith("删除失败：Connection refused");
        assertThat(normal.message()).doesNotContain("检查失败");

        var timeout = MailboxCleanupService.errorDeleteResult("halo-system", 2,
            new RuntimeException(new java.util.concurrent.TimeoutException("Did not observe any item")));
        assertThat(timeout.message()).contains("可能仍在完成");
        assertThat(timeout.message()).doesNotContain("Did not observe");

        // 包裹的 TimeoutException 也返回中文超时原因而非英文底层报错原文
        assertThat(MailboxCleanupService.friendlyReason(new RuntimeException(
            new java.util.concurrent.TimeoutException("Did not observe")))).contains("操作超时");
    }

    private run.halo.app.extension.ReactiveExtensionClient mockClient() {
        return org.mockito.Mockito.mock(run.halo.app.extension.ReactiveExtensionClient.class);
    }

    private GoodnightSettingStore mockStore() {
        var s = org.mockito.Mockito.mock(GoodnightSettingStore.class);
        org.mockito.Mockito.when(s.get()).thenReturn(
            reactor.core.publisher.Mono.just(new GoodnightSetting.BasicConfig()));
        return s;
    }
}
