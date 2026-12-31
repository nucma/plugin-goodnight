package run.halo.goodnight;

/**
 * 全局发信锁被其它批次占用。
 *
 * <p>只有这种异常代表「本次尚未发出任何邮件、可以安全稍后重试」；
 * 发送过程中其它 IllegalStateException（如正文外置失败）绝不能按锁冲突整批重试。</p>
 */
public class SendLockBusyException extends IllegalStateException {

    public SendLockBusyException(String message) {
        super(message);
    }
}
