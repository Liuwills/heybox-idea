package com.heybox.idea.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * 小黑盒 API 请求签名算法（移植自 heybox 参考实现 src/api/signature.ts）。
 *
 * <p>算法步骤：
 * <ol>
 *   <li>规范化 API 路径（统一首尾斜杠，过滤空段）</li>
 *   <li>分别对时间戳、路径、nonce 做字母表编码</li>
 *   <li>三路编码交错拼接并截取前 20 位，计算 MD5</li>
 *   <li>取 MD5 末尾 6 个字符的 ASCII 码做 4 字节矩阵变换，求和取模 100 作为校验码</li>
 *   <li>取 MD5 前 5 位做字母表编码作为前缀，与前缀 + 两位校验码拼成 7 位 hkey</li>
 * </ol>
 */
public final class Signature {

    private static final String ALPHABET = "AB45STUVWZEFGJ6CH01D237IXYPQRKLMN89";

    private Signature() {
    }

    /** 签名结果：hkey + 秒级时间戳 + 大写 MD5 nonce。 */
    public static final class Value {
        public final String hkey;
        public final long time;
        public final String nonce;

        Value(String hkey, long time, String nonce) {
            this.hkey = hkey;
            this.time = time;
            this.nonce = nonce;
        }
    }

    public static Value generate(String apiPath) {
        long timestamp = System.currentTimeMillis() / 1000L;
        String nonce = md5(timestamp + String.valueOf(Math.random())).toUpperCase(Locale.ROOT);
        return generateFor(apiPath, timestamp, nonce);
    }

    /** 使用给定时间和 nonce 生成签名，便于离线单元测试。 */
    public static Value generateFor(String apiPath, long timestamp, String nonce) {
        String hkey = ov(apiPath, timestamp + 1, nonce);
        return new Value(hkey, timestamp, nonce);
    }

    private static String md5(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    private static int vm(int e) {
        return (e & 128) != 0 ? ((e << 1) ^ 27) & 255 : e << 1;
    }

    private static int qm(int e) {
        return vm(e) ^ e;
    }

    private static int dollarM(int e) {
        return qm(vm(e));
    }

    private static int ym(int e) {
        return dollarM(qm(vm(e)));
    }

    private static int gm(int e) {
        return ym(e) ^ dollarM(e) ^ qm(e);
    }

    private static int[] km(int[] e) {
        int[] t = new int[4];
        t[0] = gm(e[0]) ^ ym(e[1]) ^ dollarM(e[2]) ^ qm(e[3]);
        t[1] = qm(e[0]) ^ gm(e[1]) ^ ym(e[2]) ^ dollarM(e[3]);
        t[2] = dollarM(e[0]) ^ qm(e[1]) ^ gm(e[2]) ^ ym(e[3]);
        t[3] = ym(e[0]) ^ dollarM(e[1]) ^ qm(e[2]) ^ gm(e[3]);
        System.arraycopy(t, 0, e, 0, 4);
        return e;
    }

    /** 通过字母表前 offset 个（offset 为负时取 len + offset）字符映射文本。 */
    private static String av(String text, String alphabet, int offset) {
        int end = offset < 0 ? alphabet.length() + offset : Math.min(offset, alphabet.length());
        if (end <= 0) return "";
        String sliced = alphabet.substring(0, end);
        StringBuilder result = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            result.append(sliced.charAt(text.charAt(i) % sliced.length()));
        }
        return result.toString();
    }

    private static String sv(String text, String alphabet) {
        StringBuilder result = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            result.append(alphabet.charAt(text.charAt(i) % alphabet.length()));
        }
        return result.toString();
    }

    private static String interleave(String... arr) {
        int maxLen = 0;
        for (String s : arr) maxLen = Math.max(maxLen, s.length());
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < maxLen; i++) {
            for (String s : arr) {
                if (i < s.length()) result.append(s.charAt(i));
            }
        }
        return result.toString();
    }

    private static String ov(String path, long timestamp, String nonce) {
        StringBuilder normalized = new StringBuilder();
        for (String part : path.split("/")) {
            if (!part.isEmpty()) normalized.append('/').append(part);
        }
        normalized.append('/');

        String encT = av(String.valueOf(timestamp), ALPHABET, -2);
        String encP = sv(normalized.toString(), ALPHABET);
        String encN = sv(nonce, ALPHABET);
        String interleaved = interleave(encT, encP, encN);
        if (interleaved.length() > 20) interleaved = interleaved.substring(0, 20);

        String hash = md5(interleaved);
        String last6 = hash.substring(hash.length() - 6);
        int[] codes = new int[6];
        for (int i = 0; i < 6; i++) codes[i] = last6.charAt(i);
        int[] transformed = km(codes);
        int sum = 0;
        for (int value : transformed) sum += value;
        String checksum = String.valueOf(sum % 100);
        if (checksum.length() < 2) checksum = "0" + checksum;
        String prefix = av(hash.substring(0, 5), ALPHABET, -4);
        return prefix + checksum;
    }
}
