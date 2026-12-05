package com.dswatch.balance;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 本地存储：登录凭证、缓存快照、界面偏好。
 * 落盘全在应用私有目录；token 用 Android Keystore 里的 AES-GCM 密钥加密，
 * 拿不到可用 Keystore 的机器自动退回明文，保证登录不被卡死。
 */
public class Store {

    private static final String FILE = "dswatch";
    private static final String ALIAS = "dswatch_token_key";
    private final SharedPreferences sp;

    public Store(Context ctx) {
        sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ---------- 登录态 ----------
    public String token() {
        String enc = sp.getString("tokenEnc", null);
        if (enc != null) {
            try {
                byte[] in = Base64.decode(enc, Base64.NO_WRAP);
                int ivLen = in[0] & 0xFF;
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, in, 1, ivLen));
                return new String(c.doFinal(in, 1 + ivLen, in.length - 1 - ivLen), "UTF-8");
            } catch (Exception e) {
                return null;   // 解不开就当没登录，让用户重扫码，别把 App 拖崩
            }
        }
        return sp.getString("token", null);   // 旧版本留下的明文
    }

    public void setToken(String t) {
        if (t == null || t.length() == 0) {
            sp.edit().remove("token").remove("tokenEnc").apply();
            return;
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(t.getBytes("UTF-8"));
            byte[] blob = new byte[1 + iv.length + ct.length];
            blob[0] = (byte) iv.length;
            System.arraycopy(iv, 0, blob, 1, iv.length);
            System.arraycopy(ct, 0, blob, 1 + iv.length, ct.length);
            sp.edit()
                    .putString("tokenEnc", Base64.encodeToString(blob, Base64.NO_WRAP))
                    .remove("token")
                    .apply();
        } catch (Exception e) {
            sp.edit().putString("token", t).remove("tokenEnc").apply();
        }
    }

    public void clearToken() {
        sp.edit().remove("token").remove("tokenEnc")
                .remove("cache").remove("cacheAt")
                .remove("selectedKey")
                .remove("uname")          // 换账号要重新取一次资料
                .remove("uavatar")
                .remove("uphone")
                .apply();
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            kg.generateKey();
        }
        return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
    }

    // ---------- 缓存 ----------
    public String cache() {
        return sp.getString("cache", null);
    }

    public long cacheAt() {
        return sp.getLong("cacheAt", 0L);
    }

    public void setCache(String json, long at) {
        sp.edit().putString("cache", json).putLong("cacheAt", at).apply();
    }

    // ---------- 偏好 ----------
    public boolean keepScreenOn() {
        return sp.getBoolean("keepOn", true); // 默认开启
    }

    public void setKeepScreenOn(boolean on) {
        sp.edit().putBoolean("keepOn", on).apply();
    }

    /** 深色模式，默认开 */
    public boolean dark() {
        return sp.getBoolean("dark", true);
    }

    public void setDark(boolean on) {
        sp.edit().putBoolean("dark", on).apply();
    }

    /** 每分钟自动刷新，默认开 */
    public boolean autoRefresh() {
        return sp.getBoolean("autoRefresh", true);
    }

    public void setAutoRefresh(boolean on) {
        sp.edit().putBoolean("autoRefresh", on).apply();
    }

    // ---------- 账号资料（来自 /auth-api/v0/users/current） ----------
    public String userName() {
        return sp.getString("uname", null);
    }

    public void setUserName(String n) {
        sp.edit().putString("uname", n).apply();
    }

    public String userAvatar() {
        return sp.getString("uavatar", null);
    }

    public void setUserAvatar(String u) {
        sp.edit().putString("uavatar", u).apply();
    }

    /** 头像本地缓存文件路径（绝对路径），没有缓存时为 null */
    public String avatarPath() {
        return sp.getString("uavatarPath", null);
    }

    public void setAvatarPath(String p) {
        sp.edit().putString("uavatarPath", p).apply();
    }

    /** 本地缓存头像的内容指纹，用来判断「拉到的图和本地是不是同一张」 */
    public String avatarMd5() {
        return sp.getString("uavatarMd5", null);
    }

    public void setAvatarMd5(String m) {
        sp.edit().putString("uavatarMd5", m).apply();
    }

    public String userPhone() {
        return sp.getString("uphone", null);
    }

    public void setUserPhone(String p) {
        sp.edit().putString("uphone", p).apply();
    }

    public String userEmail() {
        return sp.getString("uemail", null);
    }

    public void setUserEmail(String e) {
        sp.edit().putString("uemail", e).apply();
    }

    public String selectedKey() {
        String s = sp.getString("selectedKey", "");
        return s == null ? "" : s;
    }

    public void setSelectedKey(String id) {
        sp.edit().putString("selectedKey", id == null ? "" : id).apply();
    }

    // ---------- 时间范围（今天/昨天/近 7 天/近 30 天/本月/上月） ----------
    /** 默认「今天」 */
    public String range() {
        String s = sp.getString("range", "今天");
        return s == null || s.length() == 0 ? "今天" : s;
    }

    public void setRange(String r) {
        sp.edit().putString("range", r == null || r.length() == 0 ? "今天" : r).apply();
    }

    /**
     * 每次进入 App 都回到「今天 / 全部」。
     * 范围变化时一并清掉缓存，避免把上次所选范围的旧数据当成「今天」显示。
     * @return 是否发生了重置（供原生推送 App.onState 给界面刷新）
     */
    public boolean resetViewOnLaunch() {
        boolean rangeChanged = !"今天".equals(range());
        boolean selChanged = selectedKey().length() > 0;
        if (rangeChanged) {
            sp.edit().putString("range", "今天")
                    .remove("cache").remove("cacheAt").apply();
        }
        if (selChanged) {
            setSelectedKey("");
        }
        return rangeChanged || selChanged;
    }

    /** 启动时重置筛选：按需求，每次进入 App 都回到「全部」 */
    public void resetSelectionOnLaunch() {
        sp.edit().remove("selectedKey").apply();
    }
}
