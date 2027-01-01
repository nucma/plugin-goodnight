package run.halo.goodnight;

import jakarta.mail.AuthenticationFailedException;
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

    /** 标记已进入 Transport.send 投递阶段的结构化异常（与异常文案完全解耦）。 */
    static final class DeliveryPhaseException extends RuntimeException {
        DeliveryPhaseException(Throwable cause) {
            super(cause);
        }
    }

    /**
     * 结构化阶段分类：只有明确发生在投递前（认证失败 / 连接建立失败 / DNS 解析失败）
     * 才判 FAILED 允许换通道；已进入 Transport.send 的一律 UNKNOWN，绝不按 message 子串判断。
     */
    /** SMTP AUTH 失败必然发生在 MAIL FROM / DATA 之前（确定未投递），可安全换通道。 */
    static boolean isAuthenticationFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof AuthenticationFailedException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static MailOutcome fromError(Throwable error) {
        // 认证失败属于投递前阶段，即使被外层 Transport.send 包裹也确定未投递，允许换通道
        if (isAuthenticationFailure(error)) {
            return FAILED;
        }
        Throwable current = error;
        while (current != null) {
            if (current instanceof DeliveryPhaseException) {
                return UNKNOWN;
            }
            if (current instanceof AuthenticationFailedException) {
                return FAILED;
            }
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
                // 仅识别明确的连接层失败短语；不再用宽泛的 "auth" 子串（投递后异常文案含 auth 会误判 FAILED）
                if (message.contains("unknown host")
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
