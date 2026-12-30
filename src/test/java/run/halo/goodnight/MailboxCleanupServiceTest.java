package run.halo.goodnight;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MailboxCleanupServiceTest {

    @Test
    void thresholdAndTargetAre900MbAnd200Mb() {
        assertThat(MailboxCleanupService.THRESHOLD_BYTES).isEqualTo(900L * 1024 * 1024);
        assertThat(MailboxCleanupService.TARGET_BYTES).isEqualTo(200L * 1024 * 1024);
        assertThat(MailboxCleanupService.DEFAULT_LIMIT_BYTES).isEqualTo(1024L * 1024 * 1024);
        assertThat(MailboxCleanupService.TARGET_BYTES).isLessThan(MailboxCleanupService.THRESHOLD_BYTES);
    }

    @Test
    void resolveImapHostFromSmtpHost() {
        assertThat(MailboxCleanupService.resolveImapHost("smtp.qq.com")).isEqualTo("imap.qq.com");
        assertThat(MailboxCleanupService.resolveImapHost(" SMTP.163.COM ")).isEqualTo("imap.163.COM");
        assertThat(MailboxCleanupService.resolveImapHost("smtp.exmail.qq.com"))
            .isEqualTo("imap.exmail.qq.com");
        // 非 smtp 前缀的主机保持原样（很多自建/企业邮局 IMAP 与 SMTP 同域）
        assertThat(MailboxCleanupService.resolveImapHost("mail.example.com")).isEqualTo("mail.example.com");
        assertThat(MailboxCleanupService.resolveImapHost("")).isEmpty();
        assertThat(MailboxCleanupService.resolveImapHost(null)).isEmpty();
    }

    @Test
    void trashAndJunkFoldersRecognized() {
        assertThat(MailboxCleanupService.isTrashOrJunkName("Deleted Messages")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Trash")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Junk")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Spam")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已删除")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已删除邮件")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("垃圾箱")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("垃圾邮件")).isTrue();

        assertThat(MailboxCleanupService.isTrashOrJunkName("INBOX")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("收件箱")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Sent Messages")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已发送")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Drafts")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("草稿箱")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("INBOX/Deleted Messages")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("[Gmail]/Trash")).isTrue();
        // 自建相似名文件夹不得被识别为可清理目录
        assertThat(MailboxCleanupService.isTrashOrJunkName("Deleted-backup")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已删除备份")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Not deleted")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName(null)).isFalse();
    }

    @Test
    void sentFoldersRecognized() {
        assertThat(MailboxCleanupService.isSentName("Sent")).isTrue();
        assertThat(MailboxCleanupService.isSentName("Sent Messages")).isTrue();
        assertThat(MailboxCleanupService.isSentName("Sent Items")).isTrue();
        assertThat(MailboxCleanupService.isSentName("已发送")).isTrue();
        assertThat(MailboxCleanupService.isSentName("已发送邮件")).isTrue();

        assertThat(MailboxCleanupService.isSentName("INBOX")).isFalse();
        assertThat(MailboxCleanupService.isSentName("收件箱")).isFalse();
        assertThat(MailboxCleanupService.isSentName("Drafts")).isFalse();
        assertThat(MailboxCleanupService.isSentName("草稿箱")).isFalse();
        assertThat(MailboxCleanupService.isSentName("Deleted Messages")).isFalse();
        assertThat(MailboxCleanupService.isSentName("已删除")).isFalse();
        assertThat(MailboxCleanupService.isSentName("INBOX/Sent Messages")).isTrue();
        assertThat(MailboxCleanupService.isSentName("Sent mail")).isTrue();
        // 自建相似名文件夹不得被识别为已发送
        assertThat(MailboxCleanupService.isSentName("Sent-newsletter")).isFalse();
        assertThat(MailboxCleanupService.isSentName("Sent backup")).isFalse();
        assertThat(MailboxCleanupService.isSentName("")).isFalse();
        assertThat(MailboxCleanupService.isSentName(null)).isFalse();
    }
}
