package com.dswatch.balance;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 开放平台网页端接口的封装。
 * 只读接口四个，另有一个删除接口，仅在用户两次确认后由 UI 主动调用。
 */
public class Api {

    static final String TAG = "dswatch";

    public static final String BASE = "https://platform.deepseek.com";

    /** 用普通手机 Chrome 的 UA，避免被 WAF 识别成 WebView 直接 429 */
    static final String UA =
            "Mozilla/5.0 (Linux; Android 12; OPPO Watch 3) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    /** 登录页要用桌面 UA，平台才会渲染电脑版登录页（有二维码） */
    static final String UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    public static class AuthError extends Exception {
        public AuthError() { super("unauthorized"); }
    }
    public static class WafError extends Exception {
        public WafError() { super("blocked"); }
    }
    public static class ParseError extends Exception {
        public ParseError(String m) { super(m); }
    }

    // ------------------------------------------------------------------ HTTP

    static String open(String path, String token, String cookie) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json, text/plain, */*");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        c.setRequestProperty("Referer", BASE + "/usage");
        c.setRequestProperty("Origin", BASE);

        if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);

        int code = c.getResponseCode();
        String body = read(code >= 400 ? c.getErrorStream() : c.getInputStream());

        // 会话失效时平台会 302 到登录页，之前一律当「数据异常」，用户不知道该重登
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) throw new AuthError();
        if (code == 401) throw new AuthError();
        if (code == 403 || code == 429) {
            Log.w(TAG, "http " + code + " " + path + " body=" + head(body));
            throw new WafError();
        }
        if (code != 200) {
            Log.w(TAG, "http " + code + " " + path + " body=" + head(body));
            throw new ParseError("HTTP " + code);
        }
        if (body == null || body.length() == 0) throw new ParseError("empty body");
        if (body.charAt(0) != '{') {
            Log.w(TAG, "non-json " + path + " body=" + head(body));
            throw new WafError(); // 返回了 HTML 拦截页
        }
        return body;
    }

    /** 下载头像这类图片资源，返回原始字节（失败返回 null，不抛异常） */
    static byte[] fetchImage(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "image/*,*/*;q=0.8");
            int code = c.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "avatar http " + code);
                return null;
            }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return bo.toByteArray();
        } catch (Exception e) {
            Log.w(TAG, "avatar download failed: " + e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 取 JSON 并判业务码。
     * 平台习惯用 HTTP 200 + code≠0 表达错误，只看 HTTP 码会把「登录过期」报成「数据异常」。
     */
    static JSONObject getJson(String path, String token, String cookie) throws Exception {
        String body = open(path, token, cookie);
        JSONObject root;
        try {
            root = new JSONObject(body);
        } catch (Exception e) {
            Log.w(TAG, "bad json " + path + " body=" + head(body));
            throw e;
        }
        int biz = root.optInt("code", 0);
        if (biz != 0) {
            Log.w(TAG, "biz " + biz + " " + path + " body=" + head(body));
            if (biz == 401 || biz == 403 || biz == 40001 || biz == 40003) throw new AuthError();
            throw new ParseError("biz " + biz);
        }
        return root;
    }

    static String head(String s) {
        if (s == null) return "null";
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    static String read(InputStream in) {
        if (in == null) return null;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    // -------------------------------------------------------------- 时间参数

    /** @return {start, end, tz} 单位为秒 */
    static long[] todayRange() {
        return rangeRange("今天");
    }

    /**
     * 按界面选择的时间范围算出 {start, end, tz}，单位为秒。
     * range 为空或未知时按「今天」处理。
     */
    static long[] rangeRange(String range) {
        long nowMs = System.currentTimeMillis();
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        long today0 = c.getTimeInMillis();        // 今天本地 0 点
        long next0 = today0 + 86400000L;          // 明天本地 0 点

        /*
         * 用量接口要求窗口按「天」对齐：start 是某天 0 点，end 是某天 0 点
         * （end = start + N×86400）。end 若停在「现在」会返回 INVALID_PARAM，
         * 所以含当天的范围统一把 end 放到明天 0 点，未来小时桶本来就是空的。
         */
        long startMs, endMs;
        if ("昨天".equals(range)) {
            startMs = today0 - 86400000L;
            endMs = today0;
        } else if ("近 7 天".equals(range)) {
            startMs = today0 - 6L * 86400000L;
            endMs = next0;
        } else if ("近 30 天".equals(range)) {
            startMs = today0 - 29L * 86400000L;
            endMs = next0;
        } else if ("本月".equals(range)) {
            c.set(Calendar.DAY_OF_MONTH, 1);
            startMs = c.getTimeInMillis();
            endMs = next0;
        } else if ("上月".equals(range)) {
            c.set(Calendar.DAY_OF_MONTH, 1);
            long thisMonth0 = c.getTimeInMillis();
            c.add(Calendar.MONTH, -1);
            startMs = c.getTimeInMillis();
            endMs = thisMonth0;
        } else {   // 今天 / 默认
            startMs = today0;
            endMs = next0;
        }

        long start = startMs / 1000L;
        long end = endMs / 1000L;
        int raw = TimeZone.getDefault().getOffset(nowMs) / 1000;
        int tz = Math.round(raw / 900f) * 900;   // 必须是 900 的整数倍

        // 与网页端一致：把不足一小时的偏移量补到时间戳上，再对齐到整点（本地 0 点本身即整点）
        int shift = tz - 3600 * (int) Math.floor(tz / 3600.0);
        start += shift;
        end += shift;
        start -= start % 3600;
        end -= end % 3600;
        return new long[]{start, end, tz};
    }

    // ------------------------------------------------------------------ 取数

    /**
     * 账号资料：昵称、头像、邮箱、手机号。
     * 藏在 /auth-api 下（不是 /api），Authorization 用同一个 userToken 即可。
     * 返回的 email / mobile_number 是平台脱敏后的样子（125*****68@qq.com）。
     */
    static JSONObject fetchProfile(String token, String cookie) throws Exception {
        JSONObject root = new JSONObject(open("/auth-api/v0/users/current", token, cookie));
        return biz(root, "profile");
    }

    public static JSONObject fetchAll(String token, String selectedKey, String cookie, String range) throws Exception {
        final String tk = token;
        final String ck = cookie;
        long[] r = rangeRange(range);
        final String qs = "?start=" + r[0] + "&end=" + r[1] + "&tz=" + r[2];

        // 四个接口并行：串行最坏要等 4×20 秒，手表上看起来就是死机
        ExecutorService pool = Executors.newFixedThreadPool(4);
        JSONObject summary = null;
        JSONObject keysResp = null;
        JSONObject costResp = null;
        JSONObject amountResp = null;
        try {
            Future<JSONObject> fSummary = pool.submit(new Callable<JSONObject>() {
                public JSONObject call() throws Exception {
                    return getJson("/api/v0/users/get_user_summary", tk, ck);
                }
            });
            Future<JSONObject> fKeys = pool.submit(new Callable<JSONObject>() {
                public JSONObject call() throws Exception {
                    return getJson("/api/v0/users/get_api_keys", tk, ck);
                }
            });
            Future<JSONObject> fCost = pool.submit(new Callable<JSONObject>() {
                public JSONObject call() throws Exception {
                    return getJson("/api/v0/usage/by_api_key/cost" + qs, tk, ck);
                }
            });
            Future<JSONObject> fAmount = pool.submit(new Callable<JSONObject>() {
                public JSONObject call() throws Exception {
                    return getJson("/api/v0/usage/by_api_key/amount" + qs, tk, ck);
                }
            });

            summary = await(fSummary);        // 余额拿不到就没有展示价值，直接抛
            keysResp = awaitQuiet(fKeys);     // 其余三个失败只降级，不拖垮整页
            costResp = awaitQuiet(fCost);
            amountResp = awaitQuiet(fAmount);
        } finally {
            pool.shutdownNow();
        }

        JSONObject o = new JSONObject();

        // 1) 账户概要：余额
        JSONObject sb = biz(summary, "get_user_summary");
        double balance = 0, bonus = 0;
        JSONArray bw = sb.optJSONArray("bonus_wallets");
        JSONArray nw = sb.optJSONArray("normal_wallets");
        if (nw != null) {
            for (int i = 0; i < nw.length(); i++) {
                JSONObject w = nw.getJSONObject(i);
                if ("CNY".equals(w.optString("currency"))) balance += num(w.optString("balance"));
            }
        }
        if (bw != null) {
            for (int i = 0; i < bw.length(); i++) {
                JSONObject w = bw.getJSONObject(i);
                if ("CNY".equals(w.optString("currency"))) {
                    bonus += num(w.optString("balance"));
                    balance += num(w.optString("balance"));
                }
            }
        }
        if (nw == null && bw == null) throw new ParseError("no wallets");

        double totalCost = -1;
        JSONArray tcs = sb.optJSONArray("total_costs");
        if (tcs != null) {
            for (int i = 0; i < tcs.length(); i++) {
                JSONObject c = tcs.getJSONObject(i);
                if ("CNY".equals(c.optString("currency"))) {
                    totalCost = round2(num(c.optString("amount")));
                }
            }
        }

        o.put("balance", round2(balance));
        o.put("totalCost", totalCost);
        o.put("bonus", round2(bonus));

        // 2) Key 列表
        Map<String, JSONObject> keyById = new HashMap<String, JSONObject>();
        List<JSONObject> keyList = new ArrayList<JSONObject>();
        boolean keysOk = false;
        if (keysResp != null) {
            try {
                JSONObject kb = biz(keysResp, "get_api_keys");
                JSONArray arr = kb.optJSONArray("api_keys");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject k = arr.getJSONObject(i);
                        String id = k.optString("tracking_id", "");
                        JSONObject item = new JSONObject();
                        item.put("id", id);
                        item.put("sid", k.optString("sensitive_id", ""));
                        item.put("name", "DSH".equals(k.optString("key_type"))
                                ? "DSH · Key" : k.optString("name", "未命名"));

                        // created_at 有的版本给秒、有的给毫秒，1e11 以上按毫秒处理
                        long raw = k.optLong("created_at", 0);
                        item.put("createdAt", raw > 100000000000L ? raw : raw * 1000L);

                        item.put("dsh", "DSH".equals(k.optString("key_type")));
                        item.put("cost", 0.0);
                        item.put("tokens", 0L);
                        item.put("requests", 0L);
                        keyList.add(item);
                        keyById.put(id, item);
                    }
                }
                keysOk = true;
            } catch (Exception e) {
                keysOk = false;
                Log.w(TAG, "keys failed: " + e);
                keyList.clear();
                keyById.clear();
            }
        }

        // 3) 金额：series（模型调用）和 function_series（工具调用，如联网搜索 / 网页抓取）
        //    是两类不同用量的费用，必须相加。旧版只在 series 为空时才看 function_series，
        //    导致一旦用了工具，这部分钱被整个漏掉 —— 这就是金额「有时候差一点点」的原因。
        //    另外旧版每加一条 series 就 round2 一次，逐步舍入也会累积误差，改为最后统一 round。
        double todayCost = -1;
        boolean costOk = false;
        if (costResp != null) {
            try {
                JSONObject cb = biz(costResp, "cost");
                JSONArray data = cb.optJSONArray("data");
                double total = 0;
                Map<String, Double> keyCostRaw = new HashMap<String, Double>();
                if (data != null) {
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject cur = data.getJSONObject(i);
                        if (!"CNY".equals(cur.optString("currency"))) continue;
                        total += accumulateCost(cur.optJSONArray("series"), keyCostRaw);
                        total += accumulateCost(cur.optJSONArray("function_series"), keyCostRaw);
                        break; // 只取一个币种
                    }
                }
                for (Map.Entry<String, Double> e : keyCostRaw.entrySet()) {
                    JSONObject item = keyById.get(e.getKey());
                    if (item != null) item.put("cost", round2(e.getValue()));
                }
                todayCost = round2(total);
                costOk = true;
            } catch (Exception e) {
                costOk = false;
                Log.w(TAG, "cost failed: " + e);
            }
        }

        // 4) Token / 调用次数
        //    series 的 REQUEST 是实际 API 调用；function_series 的 FUNCTION_CALL 是工具调用
        //    （联网搜索 / 网页抓取），也是「调用 API」的一部分。旧版只数 series 的 REQUEST，
        //    忽略 function_series，导致用了工具时调用次数偏小 —— 这是次数偏差的原因。
        long inTok = -1, outTok = -1, tokens = -1, requests = -1;
        boolean amountOk = false;
        if (amountResp != null) {
            try {
                JSONObject ab = biz(amountResp, "amount");
                JSONArray series = ab.optJSONArray("series");
                long in = 0, out = 0, req = 0;
                if (series != null) {
                    for (int i = 0; i < series.length(); i++) {
                        JSONObject s = series.getJSONObject(i);
                        JSONArray buckets = s.optJSONArray("buckets");
                        if (buckets == null) continue;
                        long sIn = 0, sOut = 0, sReq = 0;
                        for (int j = 0; j < buckets.length(); j++) {
                            JSONObject u = buckets.getJSONObject(j).optJSONObject("usage");
                            if (u == null) continue;
                            sIn += u.optLong("PROMPT_CACHE_HIT_TOKEN", 0)
                                    + u.optLong("PROMPT_CACHE_MISS_TOKEN", 0);
                            sOut += u.optLong("RESPONSE_TOKEN", 0);
                            sReq += u.optLong("REQUEST", 0);
                        }
                        in += sIn;
                        out += sOut;
                        req += sReq;
                        JSONObject item = keyById.get(trackingId(s));
                        if (item != null) {
                            item.put("tokens", item.optLong("tokens", 0) + sIn + sOut);
                            item.put("requests", item.optLong("requests", 0) + sReq);
                            // 单 Key 的输入/输出分开记，主页切换成单 API 时也能显示同样的三列
                            item.put("inTok", item.optLong("inTok", 0) + sIn);
                            item.put("outTok", item.optLong("outTok", 0) + sOut);
                        }
                    }
                }
                // 工具调用次数：function_series 的 usage 只有 FUNCTION_CALL 字段
                JSONArray fseries = ab.optJSONArray("function_series");
                if (fseries != null) {
                    for (int i = 0; i < fseries.length(); i++) {
                        JSONObject s = fseries.getJSONObject(i);
                        long calls = sumLongBuckets(s.optJSONArray("buckets"), "FUNCTION_CALL");
                        req += calls;
                        JSONObject item = keyById.get(trackingId(s));
                        if (item != null) item.put("requests", item.optLong("requests", 0) + calls);
                    }
                }
                inTok = in;
                outTok = out;
                requests = req;
                tokens = in + out;
                amountOk = true;
            } catch (Exception e) {
                amountOk = false;
                Log.w(TAG, "amount failed: " + e);
                // 失败时保持 -1，界面显示「—」而不是 0
                inTok = -1;
                outTok = -1;
                tokens = -1;
                requests = -1;
            }
        }

        // 按 Key 的用量取不到时，不要把 0 当成真实值
        if (!costOk || !keysOk) {
            for (int i = 0; i < keyList.size(); i++) keyList.get(i).put("cost", -1.0);
        }
        if (!amountOk || !keysOk) {
            for (int i = 0; i < keyList.size(); i++) {
                keyList.get(i).put("tokens", -1L);
                keyList.get(i).put("requests", -1L);
                keyList.get(i).put("inTok", -1L);
                keyList.get(i).put("outTok", -1L);
            }
        }

        o.put("todayCost", todayCost);
        o.put("tokens", tokens);
        o.put("inTok", inTok);
        o.put("outTok", outTok);
        o.put("requests", requests);
        o.put("partial", !(keysOk && costOk && amountOk));

        // 排序：DSH 置顶，其余按创建时间倒序
        Collections.sort(keyList, new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                boolean da = a.optBoolean("dsh"), db = b.optBoolean("dsh");
                if (da != db) return da ? -1 : 1;
                long ca = a.optLong("createdAt"), cb = b.optLong("createdAt");
                return ca == cb ? 0 : (ca < cb ? 1 : -1);
            }
        });

        JSONArray out = new JSONArray();
        for (int i = 0; i < keyList.size(); i++) out.put(keyList.get(i));
        o.put("keys", out);

        o.put("range", range == null || range.length() == 0 ? "今天" : range);
        o.put("fetchedAt", System.currentTimeMillis());
        return o;
    }

    static JSONObject await(Future<JSONObject> f) throws Exception {
        try {
            return f.get(25, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw new Exception(c == null ? e : c);
        }
    }

    static JSONObject awaitQuiet(Future<JSONObject> f) {
        try {
            return f.get(25, TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    /** 删除 Key：唯一会写入的接口，只由用户在手表上两次确认后触发 */
    public static void deleteKey(String token, String trackingId, String name,
                                 long createdAtMs, String redactedKey, String cookie) throws Exception {
        int biz = postDelete(token, trackingId, name, createdAtMs, redactedKey, cookie);
        if (biz != 0) throw new ParseError("biz " + biz);
    }

    static int postDelete(String token, String trackingId, String name, long createdAtMs,
                          String redactedKey, String cookie) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/api/v0/users/edit_api_keys").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");  // 中文 Key 名要带 charset
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("Referer", BASE + "/api_keys");
        c.setRequestProperty("Origin", BASE);
        if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);

        JSONObject body = new JSONObject();
        body.put("action", "delete");
        body.put("tracking_id", trackingId);
        body.put("name", name);
        body.put("created_at", toSeconds(createdAtMs));
        body.put("redacted_key", redactedKey == null ? JSONObject.NULL : redactedKey);

        c.getOutputStream().write(body.toString().getBytes("UTF-8"));
        int code = c.getResponseCode();
        String resp = read(code >= 400 ? c.getErrorStream() : c.getInputStream());

        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) throw new AuthError();
        if (code == 401) throw new AuthError();
        if (code == 403 || code == 429) throw new WafError();
        if (code != 200) throw new ParseError("HTTP " + code);
        if (resp == null || resp.length() == 0 || resp.charAt(0) != '{') throw new ParseError("bad body");
        int biz = new JSONObject(resp).optInt("code", 0);
        if (biz != 0) Log.w(TAG, "delete biz " + biz + " body=" + head(resp));
        return biz;
    }

    // ------------------------------------------------------------------ 工具

    static JSONObject biz(JSONObject root, String what) throws ParseError {
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            Log.w(TAG, what + " no data: " + head(root.toString()));
            throw new ParseError(what + ": no data");
        }
        JSONObject b = data.optJSONObject("biz_data");
        if (b == null) {
            Log.w(TAG, what + " no biz_data: " + head(data.toString()));
            throw new ParseError(what + ": no biz_data");
        }
        return b;
    }

    static String trackingId(JSONObject series) {
        JSONObject k = series.optJSONObject("api_key");
        return k == null ? "" : k.optString("tracking_id", "");
    }

    static double sumBuckets(JSONArray buckets, String field) {
        double s = 0;
        if (buckets == null) return 0;
        for (int i = 0; i < buckets.length(); i++) {
            JSONObject b = buckets.optJSONObject(i);
            if (b == null) continue;
            s += num(b.optString(field, "0"));
        }
        return s;
    }

    /** 累加一组 series 的 cost，同时按 tracking_id 记到各 Key 上；不在这一步 round */
    static double accumulateCost(JSONArray series, Map<String, Double> keyCostRaw) {
        double total = 0;
        if (series == null) return 0;
        for (int i = 0; i < series.length(); i++) {
            JSONObject s = series.optJSONObject(i);
            if (s == null) continue;
            double sum = sumBuckets(s.optJSONArray("buckets"), "cost");
            total += sum;
            String tid = trackingId(s);
            if (tid != null && tid.length() > 0) {
                Double prev = keyCostRaw.get(tid);
                keyCostRaw.put(tid, (prev == null ? 0.0 : prev) + sum);
            }
        }
        return total;
    }

    /** 累加 function_series 里各 bucket 的 usage 整数字段（如 FUNCTION_CALL） */
    static long sumLongBuckets(JSONArray buckets, String field) {
        long s = 0;
        if (buckets == null) return 0;
        for (int i = 0; i < buckets.length(); i++) {
            JSONObject b = buckets.optJSONObject(i);
            if (b == null) continue;
            JSONObject u = b.optJSONObject("usage");
            if (u == null) continue;
            s += u.optLong(field, 0);
        }
        return s;
    }

    /** 秒 / 毫秒都能接受的换算，避免接口换成毫秒后日期飞到五万年 */
    static long toSeconds(long ms) {
        return ms > 100000000000L ? ms / 1000L : ms;
    }

    static double num(String v) {
        try {
            double d = Double.parseDouble(v);
            return Double.isNaN(d) || Double.isInfinite(d) ? 0 : d;
        } catch (Exception e) {
            return 0;
        }
    }

    // 只截断到两位小数，不做四舍五入（多余的位数直接丢掉）
    static double round2(double v) {
        double x = v * 100.0;
        return Math.floor(x + 1e-6) / 100.0;
    }
}
