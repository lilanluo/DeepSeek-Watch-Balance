# DeepSeek 余额 · 手表端

在智能手表上查看 **DeepSeek 开放平台**账户余额、消耗与 Token 用量的小工具。

纯 Java + 本地 WebView 实现，**不含任何原生库**，32 位 / 64 位设备都能装，APK 约 120 KB。

![首页](preview.png)

- 包名：`com.dswatch.balance`
- 版本：1.2（versionCode 3）
- 最低系统：Android 8.0（API 26）
- 分辨率适配：按 372 × 430 设计，运行时按屏幕等比缩放并居中

---

## 功能

| 功能 | 说明 |
|---|---|
| 余额 / 消耗 / Token | 来自开放平台网页端接口，支持今天 / 昨天 / 近 7 天 / 近 30 天 / 本月 / 上月 |
| 首屏两列 | 可用余额、今日消耗、今日 Tokens、累计消费 |
| 按 Key 切换 | 点底部长条弹出面板；DSH 默认 Key 置顶且不可删，其余按创建时间倒序 |
| 单 Key 明细 | 选中某个 Key 后，余额与进度条仍是账号级，消耗 / Tokens / 输入 / 输出 / 调用次数切到该 Key |
| 长按删除 | 长按 650ms →「删除这个 API？」→「确认删除？」两步确认，才会真的调用删除接口 |
| 进度条 | 余额 ÷（余额 + 今日消耗），≥50% 绿、20–50% 黄、<20% 红，不显示百分比数字 |
| 相对时间 | 右上角显示「刚刚 / N 分钟前」，点右侧图标手动刷新 |
| 账号资料 | 头像、昵称、手机号（没有手机号时显示邮箱） |
| 头像缓存 | 首次联网下载后存本地，之后启动直接用本地图；内容变了才更新 |
| 屏幕常亮 | 默认开启，可在设置里关 |
| 深色 / 浅色 | 默认深色，可在设置里切浅色 |
| 断网 | 显示上次缓存；手动刷新会提示「没有网络」 |

---

## 数字显示规则

三个数字域各自一套门槛，**全部只截断、不四舍五入**，数据异常显示 `—` 而不是 0。

**金额 · 可用余额 / 今日消耗**

| 区间 | 显示 |
|---|---|
| < 1000 | 原样，带千分位两位小数，如 `1,234.56` |
| ≥ 1000 | `1.00K` |
| ≥ 100 万 | `1.00M` |
| ≥ 10 亿 | `1.00B` |

**金额 · 累计消费**

| 区间 | 显示 |
|---|---|
| < 1 万 | 原样，如 `9,999.99` |
| ≥ 1 万 | `10.00K` |
| ≥ 100 万 | `1.00M` |
| ≥ 10 亿 | `1.00B` |

**Tokens · 今日 Tokens / 输入 / 输出**

| 区间 | 显示 |
|---|---|
| < 1 万 | 整数，如 `8560` |
| ≥ 1 万 | `10.00K` |
| ≥ 100 万 | `1.00M` |
| 无 B 档 | — |

**调用次数**

| 区间 | 显示 |
|---|---|
| < 1 万 | 整数 +「次」，如 `5361 次` |
| ≥ 1 万 | `10.00K` |
| ≥ 100 万 | `1.00M` |
| ≥ 10 亿 | `1.00B` |

单位（K / M / B）走单独样式：22px、灰色 `#9A9AA4`，与数字基线对齐，比数字本体小一号。

截断示例：`12,345.678 → 12.34K`（不会进位成 12.35K）、`33,560,000 → 33.56M`。

---

## 界面

- **首页**：顶栏头像 + 昵称 + 相对时间 + 刷新按钮；两列金额与 Tokens；底部「全部 API / 单 Key」长条与进度条
- **个人页**：大头像、昵称、手机号（无手机号显示邮箱）、底部退出登录
- **API 面板**：整屏卡片，行高 86px，选中行右侧打勾
- **弹窗**：标题上方一行是 API 名称（22px 灰），正文说明 20px，两个按钮同尺寸（宽 270 × 高 56、圆角 15、字号 26px）
- **提示条（toast）**：居中胶囊，高 46px、字号 26px，2.6 秒自动消失

---

## 安装

```bash
adb install -r DeepSeekBalance-v1.2.apk
```

装过同名但签名不同的包时，先 `adb uninstall com.dswatch.balance`。

## 首次使用

1. 打开「DeepSeek 余额」
2. 点「扫码登录」，手表上直接弹出二维码
3. 手机微信扫码 → 手机确认
4. 抓到凭证后自动回首页并拉数据

16 秒内没抓到二维码会退回网页版登录页，可手动操作。凭证存在应用私有目录，下次打开免登录。

---

## 构建

依赖 JDK 17+、Android SDK（build-tools 34、platforms;android-33）。

```bash
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk17
KEYSTORE_PASS=你的签名密码 ./build.sh
```

`build.sh` 走纯命令行链路：`aapt2 → javac → d8 → zipalign → apksigner`，产物为 `DeepSeekBalance-v1.2.apk`。

- `keystore.jks` 不入库；缺失时脚本会现场生成一个（密码取自 `KEYSTORE_PASS`）
- 改版本号：`VERSION=1.3 ./build.sh`，同时改 `AndroidManifest.xml` 里的 `versionName` / `versionCode`

---

## 数据来源

只调用四个只读接口：

```
GET /api/v0/users/get_user_summary
GET /api/v0/users/get_api_keys
GET /api/v0/usage/by_api_key/cost
GET /api/v0/usage/by_api_key/amount
```

账号资料（昵称 / 头像 / 手机号 / 邮箱）单独走：

```
GET /auth-api/v0/users/current
```

写入接口只有一个，且只有在你长按 → 删除 → 二次确认之后才会发：

```
POST /api/v0/users/edit_api_keys   {action:"delete", ...}
```

---

## 隐私

- 登录凭证只保存在应用私有目录（`SharedPreferences`），不上传任何服务器
- 头像缓存在本地 `files/avatar/`，退出登录时一并清除
- 除 DeepSeek 官方域名外没有第三方请求

---

## 源码结构

```
app/src/main/java/com/dswatch/balance/
  MainActivity.java   界面容器、登录 WebView、JS 桥接、头像缓存
  Api.java            接口封装、解析、数值截断
  Store.java          本地存储
app/src/main/assets/
  ui/index.html       全部界面（HTML + CSS + JS）
  inject.js           登录页注入：抓凭证、切到扫码标签
build.sh              命令行构建脚本
```

---

## 已知限制

1. 登录依赖开放平台网页结构，平台改版可能失效，此时手动操作登录页即可
2. 接口字段变化会提示「数据异常」，不会把 0 当成余额显示
3. 单 Key 的输入 / 输出依赖用量接口返回分项，取不到时三列显示 `—`
4. 断网判断依赖系统网络状态，连了无出口的 Wi-Fi 会等到请求超时才提示
5. 不做后台常驻，只有在前台时才刷新

## 排查

```bash
adb logcat -s dswatch:V
```

关键日志：`token captured` 抓到凭证、`refresh: 401 unauthorized` 凭证过期、`refresh: blocked by waf` 被风控拦截、`avatar cached` 头像已缓存。
