package run.halo.goodnight;

import jakarta.mail.MessagingException;
import java.io.EOFException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

/**
 * 单通道发信的三态结果（另含成功）。
 *
 * <ul>
 *   <li>{@link #SENT}：确认已投递；</li>
 *   <li>{@link #NOT_CONFIGURED}：通道未配置，可安全回退下一通道；</li>
 *   <li>{@link #FAILED}：确认未投递（认证失败/连接被拒/协议拒绝等），可安全回退下一通道；</li>
 *   <li>{@link #UNKNOWN}：结果未知（响应超时、发送中断，服务器可能已收信），禁止换通道重发。</li>
 * </ul>
 */
public enum MailOutcome {
    SENT, NOT_CONFIGURED, FAILED, UNKNOWN;

    /** 只有未配置与确认未投递允许回退到下一通道。 */
    public boolean fallbackAllowed() {
        return this == NOT_CONFIGURED || this == FAILED;
    }

    public boolean delivered() {
        return this == SENT;
    }

    /** 将发信异常归类：超时/网络中断视为结果未知，其余视为确认未投递。 */
    static MailOutcome fromError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof TimeoutException
                || current instanceof SocketTimeoutException
                || current instanceof SocketException
                || current instanceof EOFException) {
                return UNKNOWN;
            }
            String name = current.getClass().getName().toLowerCase(Locale.ROOT);
            String message = current.getMessage() == null
                ? "" : current.getMessage().toLowerCase(Locale.ROOT);
            if (name.contains("timeout")) {
                return UNKNOWN;
            }
            if (current instanceof MessagingException
                && (message.contains("timeout") || message.contains("timed out"))) {
                return UNKNOWN;
            }
            current = current.getCause();
        }
        return FAILED;
    }
}
