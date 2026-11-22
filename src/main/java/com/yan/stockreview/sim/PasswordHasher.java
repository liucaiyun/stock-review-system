package com.yan.stockreview.sim;

import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 模拟盘口令的派生与校验。
 *
 * <p>用 PBKDF2WithHmacSHA256 + 随机盐，迭代 12 万次。
 * 即使是本地单机、即使这套系统只监听 127.0.0.1，也没有理由把口令明文写进数据库——
 * 一旦库文件被复制走（备份、同步盘、误传），明文就是直接泄露。
 *
 * <p>不做「记住我」的长期 token，改用服务端内存 session，
 * 进程重启即失效，避免在浏览器里留一个永不过期的凭证。
 */
public final class PasswordHasher {

    private static final String ALGO = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 120_000;
    private static final int KEY_LENGTH = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordHasher() {}

    public static String newSalt() {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt);
    }

    public static String hash(String password, String saltBase64) {
        if (password == null) {
            throw new IllegalArgumentException("口令不能为空");
        }
        try {
            byte[] salt = Base64.getDecoder().decode(saltBase64);
            KeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_LENGTH);
            SecretKeyFactory factory = SecretKeyFactory.getInstance(ALGO);
            byte[] key = factory.generateSecret(spec).getEncoded();
            return Base64.getEncoder().encodeToString(key);
        } catch (Exception ex) {
            throw new IllegalStateException("口令派生失败：" + ex.getMessage(), ex);
        }
    }

    /** 常量时间比较，避免通过响应时间差猜口令 */
    public static boolean verify(String password, String saltBase64, String expectedHash) {
        if (password == null || expectedHash == null || saltBase64 == null) {
            return false;
        }
        String actual = hash(password, saltBase64);
        return constantTimeEquals(actual, expectedHash);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) {
            return false;
        }
        int result = 0;
        for (int i = 0; i < a.length(); i++) {
            result |= a.charAt(i) ^ b.charAt(i);
        }
        return result == 0;
    }
}
