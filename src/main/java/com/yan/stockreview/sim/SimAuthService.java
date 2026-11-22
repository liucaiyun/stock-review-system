package com.yan.stockreview.sim;

import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.repository.SimAccountRepository;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 模拟盘登录与账户初始化。
 *
 * <p>会话存在内存里（{@code Map<token, Session>}），进程重启即全部失效。
 * 不写 cookie 数据库、不做永久 token，是因为这套系统只监听本机、
 * 用来说「我今天登录过」就够了，没必要引入能长期被盗用的凭证。
 *
 * <p>首次启动会自动建一个默认账户（admin / sim123456），
 * 初始资金 10 万——只在本机可用，登录后建议立刻改密码。
 */
@Service
public class SimAuthService {

    private static final Logger log = LoggerFactory.getLogger(SimAuthService.class);

    /** 会话有效期：8 小时 */
    private static final long SESSION_TTL_MS = 8 * 3600 * 1000L;

    @Value("${sim.default-username:admin}")
    private String defaultUsername;

    @Value("${sim.default-password:sim123456}")
    private String defaultPassword;

    @Value("${sim.initial-capital:100000}")
    private double initialCapital;

    private final SimAccountRepository accountRepo;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public SimAuthService(SimAccountRepository accountRepo) {
        this.accountRepo = accountRepo;
    }

    public record Session(Long accountId, String username, String displayName, long expireAt) {
        boolean expired() {
            return System.currentTimeMillis() > expireAt;
        }
    }

    /**
     * 启动时确保默认账户存在。已存在则不动（不重置密码、不重置资金）。
     */
    public void ensureDefaultAccount() {
        if (accountRepo.existsByUsername(defaultUsername)) {
            return;
        }
        SimAccount a = new SimAccount();
        a.setUsername(defaultUsername);
        String salt = PasswordHasher.newSalt();
        a.setSalt(salt);
        a.setPasswordHash(PasswordHasher.hash(defaultPassword, salt));
        a.setDisplayName("模拟盘主账户");
        a.setInitialCapital(initialCapital);
        a.setCash(initialCapital);
        accountRepo.save(a);
        log.info("已创建模拟盘默认账户：{}（初始资金 {} 元）。请登录后修改密码。", defaultUsername, initialCapital);
    }

    /** 登录，成功返回 token 和账户信息 */
    public Map<String, Object> login(String username, String password) {
        SimAccount a = accountRepo.findByUsername(username == null ? "" : username.trim()).orElse(null);
        if (a == null || !PasswordHasher.verify(password, a.getSalt(), a.getPasswordHash())) {
            throw new IllegalArgumentException("用户名或密码错误");
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        long expireAt = System.currentTimeMillis() + SESSION_TTL_MS;
        sessions.put(token, new Session(a.getId(), a.getUsername(), a.getDisplayName(), expireAt));
        a.setLastLoginAt(LocalDateTime.now());
        accountRepo.save(a);
        return Map.of(
                "token", token,
                "accountId", a.getId(),
                "username", a.getUsername(),
                "displayName", a.getDisplayName() == null ? a.getUsername() : a.getDisplayName(),
                "initialCapital", a.getInitialCapital() == null ? 0 : a.getInitialCapital(),
                "expireAt", expireAt
        );
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    /** 校验 token，返回会话；无效返回 null */
    public Session verify(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return null;
        }
        if (s.expired()) {
            sessions.remove(token);
            return null;
        }
        return s;
    }

    /** 修改密码 */
    public void changePassword(Long accountId, String oldPassword, String newPassword) {
        SimAccount a = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在"));
        if (!PasswordHasher.verify(oldPassword, a.getSalt(), a.getPasswordHash())) {
            throw new IllegalArgumentException("原密码错误");
        }
        if (newPassword == null || newPassword.length() < 6) {
            throw new IllegalArgumentException("新密码至少 6 位");
        }
        String salt = PasswordHasher.newSalt();
        a.setSalt(salt);
        a.setPasswordHash(PasswordHasher.hash(newPassword, salt));
        accountRepo.save(a);
    }

    /** 清理过期会话（随定时任务顺手调用即可） */
    public void purgeExpired() {
        sessions.entrySet().removeIf(e -> e.getValue().expired());
    }
}
