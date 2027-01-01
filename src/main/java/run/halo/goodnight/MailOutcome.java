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
            if (current instanceof MessagingException) {
                if (message.contains("timeout") || message.contains("timed out")) {
                    return UNKNOWN;
                }
                // 只有明确发生在投递前（认证/连接/解析）的失败才判定为确认未投递；
                // 发送后的连接中断、协议异常等一律按「结果未知」处理，避免换通道重复投递。
                if (message.contains("authentication")
                    || message.contains("auth")
                    || message.contains("unknown host")
                    || message.contains("could not connect")
                    || message.contains("couldn't connect")
                    || message.contains("connection refused")
                    || message.contains("not connected")
                    || message.contains("no route to host")
                    || message.contains("unable to resolve")) {
                    return FAILED;
                }
                return UNKNOWN;
            }
            current = current.getCause();
        }
        return UNKNOWN;
    }
}
