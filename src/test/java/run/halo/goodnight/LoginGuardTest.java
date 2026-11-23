package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** 发信台登录锁定逻辑单测。 */
class LoginGuardTest {

    @Test
    void 连续失败达到阈值后锁定() {
        var guard = new LoginGuard();
        var ip = "1.2.3.4";
        for (var i = 1; i < LoginGuard.MAX_FAILURES; i++) {
            assertFalse(guard.recordFailure(ip), "第 " + i + " 次失败不应锁定");
        }
        assertTrue(guard.recordFailure(ip), "达到阈值的失败应触发锁定");
        assertTrue(guard.lockedSeconds(ip) > 0, "锁定后应返回剩余秒数");
    }

    @Test
    void 锁定期内继续失败不刷新锁定() {
        var guard = new LoginGuard();
        var ip = "1.2.3.5";
        for (var i = 0; i < LoginGuard.MAX_FAILURES; i++) {
            guard.recordFailure(ip);
        }
        var before = guard.lockedSeconds(ip);
        guard.recordFailure(ip);
        var after = guard.lockedSeconds(ip);
        assertTrue(after <= before, "锁定期内失败不应延长锁定时间");
    }

    @Test
    void 登录成功后清零失败计数() {
        var guard = new LoginGuard();
        var ip = "1.2.3.6";
        for (var i = 0; i < LoginGuard.MAX_FAILURES; i++) {
            guard.recordFailure(ip);
        }
        assertTrue(guard.lockedSeconds(ip) > 0);
        guard.recordSuccess(ip);
        assertEquals(0, guard.lockedSeconds(ip), "成功后应清除锁定");
        for (var i = 1; i < LoginGuard.MAX_FAILURES; i++) {
            assertFalse(guard.recordFailure(ip), "清零后重新计数，未达阈值不应锁定");
        }
    }

    @Test
    void 不同IP互不影响() {
        var guard = new LoginGuard();
        for (var i = 0; i < LoginGuard.MAX_FAILURES; i++) {
            guard.recordFailure("9.9.9.9");
        }
        assertTrue(guard.lockedSeconds("9.9.9.9") > 0);
        assertEquals(0, guard.lockedSeconds("8.8.8.8"), "其它 IP 不应被锁定");
    }
}
