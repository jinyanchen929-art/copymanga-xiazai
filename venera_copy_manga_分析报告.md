# Venera · 拷贝漫画源（copy_manga.js 1.4.3）完整分析

> 源码来源：`https://cdn.jsdelivr.net/gh/venera-app/venera-configs@main/copy_manga.js`
> 登记信息（index.json）：`name=拷贝漫画 / fileName=copy_manga.js / key=copy_manga / version=1.4.3`
> 本地副本：`.venera_analysis/copy_manga.js`（1143 行，39,835 字节）

---

## 一、ComicSource 配置结构

```js
class CopyManga extends ComicSource {
    name = "拷贝漫画"        // 显示名（源列表里看到的名字）
    key = "copy_manga"       // 唯一标识，用于数据隔离（loadData/saveData 的命名空间）
    version = "1.4.3"        // 源自身版本，用于升级检测
    minAppVersion = "1.6.0"  // 要求的最低 App 版本
    url = "https://cdn.jsdelivr.net/..." // 源码地址，用于「更新源」
}
```

| 字段 | 作用 |
|---|---|
| `name` | UI 展示名 |
| `key` | **数据隔离命名空间**。`this.loadData('token')` 实际按 key 分区存储，换源不串数据 |
| `version` | 源版本号，与 `minAppVersion` 配合做兼容判断（代码里 `isAppVersionAfter()` 决定是否支持多分组） |
| `minAppVersion` | 低于该 App 版本不加载此源 |
| `url` | 自更新地址 |
| `account` / `explore` / `category` / `categoryComics` / `comic` / `settings` | 功能模块（见下） |

静态常量（决定默认行为）：

```js
static defaultCopyRegion = "0"       // 默认「海外线路」
static defaultImageQuality = "1500"  // 默认高清 1500
static defaultApiUrl = 'api.copy2000.online'
static searchApi = "/api/kb/web/searchb/comics"
```

---

## 二、API 请求方式（重点）

### 2.1 请求头 —— 完整 App 客户端指纹

```js
get headers() {
    let token = this.loadData("token")          // 登录后才非空
    let secret = "M2FmMDg1OTAzMTEwMzJlZmUwNjYwNTUwYTA1NjNhNTM="  // HMAC 密钥(Base64)
    let ts = Math.floor(now.getTime() / 1000).toString()
    let sig = Convert.hmacString(Convert.decodeBase64(secret),
                                 Convert.encodeUtf8(ts), "sha256")
    return {
        "User-Agent": "COPY/3.0.6",              // 官方 App UA（不是浏览器）
        "source": "copyApp",                     // 标识来源为 App
        "deviceinfo": this.deviceinfo,           // 形如 "1234567V-8901"
        "dt": "2026.12.02",                      // 当天日期 yyyy.MM.dd
        "platform": "3",                         // ★ platform=3 = App 协议
        "referer": "com.copymanga.app-3.0.6",    // 注意：不是 URL，是包名
        "version": "3.0.6",
        "device": this.device,                   // 形如 "AA1.123456.789"
        "pseudoid": this.pseudoid,               // 16 位随机字母数字
        "Accept": "application/json",
        "region": this.copyRegion,               // "0"=海外 / "1"=大陆
        "authorization": `Token${token}`,        // 未登录时为 "Token"
        "umstring": "b4c89ca4104ea9a97750314d791520ac",  // 固定埋点串
        "x-auth-timestamp": ts,                  // ★ 秒级时间戳
        "x-auth-signature": sig,                 // ★ HMAC-SHA256(secret, ts)
    }
}
```

**加签逻辑**：`HMAC-SHA256(base64decode(secret), 秒级时间戳)` → Base64 输出。
签名只覆盖时间戳，不含请求体/路径，属于"时间窗票据"式防伪。

### 2.2 设备指纹生成（每次可换）

```js
generateDeviceInfo()  // `${randomInt(1000000,9999999)}V-${randomInt(1000,9999)}`
generateDevice()      // "XXD.XXXXXX.XXX"（2字母+1数字.6数字.3数字）
generatePseudoid()    // 16 位 [a-zA-Z0-9] 随机串
```

三者都用 `loadData/saveData` **持久化**，首次生成后固定复用。

### 2.3 「每次请求后自动清除设备信息」——机制的真正作用

```js
clearDeviceInfo() {                       // 删掉三个指纹
    this.deleteData("_deviceinfo")
    this.deleteData("_device")
    this.deleteData("_pseudoid")
}

afterRequest() {                          // 每次请求结束都会调用
    if (this.loadSetting('auto_clear_device_info') === true) {
        this.clearDeviceInfo()
    }
}

async networkGet(url, headers) {
    try { return await Network.get(url, headers) }
    finally { this.afterRequest() }       // ★ finally 保证必执行
}
```

**作用**：开启后，**每一次网络请求结束都丢弃设备指纹**，下次请求重新随机生成一套。

- 服务端无法把多次请求关联到"同一个设备"
- 有效削弱基于设备维度的**累计频次风控**与画像
- 代价：无法建立稳定的设备身份（对需要设备绑定的功能有影响，故默认 **false**）

> 对我们项目的意义：这正是缓解 210 的一个可用手段——把"固定设备指纹"改为"可轮换"。

### 2.4 双线路参数：region

```js
getReqID() {
    if (this.copyRegion === "0") return "";   // ★ 海外线路不需要 request_id
    // 大陆线路：向 marketing.aiacgn.com 换取 request_id
    const reqIdUrl = "https://marketing.aiacgn.com/api/v2/adopr/query3/?format=json&ident=200100001"
    ...
}
```

- `region="0"`（海外，默认）：**不带** `request_id`，也不请求那个广告接口
- `region="1"`（大陆）：每次先请求 `marketing.aiacgn.com` 拿 `request_id`，再拼进业务 URL

**结论：海外线路少一次请求、少一个外部依赖，链路更短更稳。**

---

## 三、登录与认证

```js
account = {
    login: async (account, pwd) => {
        let salt = randomInt(1000, 9999)                       // 4 位随机盐
        let base64 = Convert.encodeBase64(Convert.encodeUtf8(`${pwd}-${salt}`))
        let res = await this.networkPost(
            `${this.apiUrl}/api/v3/login`,
            { ...this.headers,
              "Content-Type": "application/x-www-form-urlencoded;charset=utf-8" },
            `username=${account}&password=${base64}\n&salt=${salt}&authorization=Token+`
        )
        if (res.status === 200) {
            let token = JSON.parse(res.body).results.token
            this.saveData('token', token)      // ★ 存到源私有存储
            return "ok"
        } else throw `Invalid Status Code ${res.status}`
    },
    logout: () => { this.deleteData('token') }
}
```

要点：
1. 密码加密：`Base64(password + "-" + salt)`，盐为 4 位随机数
2. 报文是 form-urlencoded，且 **`password=xxx\n&salt=` 中间有一个换行符**（服务端校验的一部分，不能省）
3. 末尾带 `&authorization=Token+`（注意是 `+`，不是空格）
4. Token 存 `loadData('token')`，之后所有请求头 `authorization: Token <token>`
5. 401 视为登录失效（`throw "Login expired"`）

---

## 四、功能实现

### 4.1 搜索

```js
// 两种搜索后端，可在设置切换
search_api === "webAPI"
  ? `${apiUrl}${CopyManga.searchApi}`      // 网页端 API（从 www.copy20.com/search 页面正则提取）
  : `${apiUrl}/api/v3/search/comic`        // 基础 API（默认）

// 实际请求
`${search_url}?limit=30&offset=X&q=${keyword}&q_type=${qType}`
```

`refreshSearchApi()` 会抓 `https://www.copy20.com/search` 页面，正则
`/const countApi = "([^"]+)"/` 提取最新的网页搜索接口 —— 说明该接口会变，需动态获取。

### 4.2 分类浏览

- 排行：`/api/v3/ranks?limit=30&offset=X&_update=true&type=1&audience_type={男/女}&date_type={day/week/month}`
- 主题：`/api/v3/comics?limit=30&offset=X&ordering={排序}&theme={题材}&top={地区}`
- 题材字典内置 58 个映射（`category_param_dict`）

### 4.3 漫画详情

```js
`${apiUrl}/api/v3/comic2/${id}?in_mainland=true&request_id=${reqId}&platform=3`
```

返回 `results.comic`（name/cover/author/theme/status/brief/datetime_updated）
+ `results.groups`（分组字典）。

**关键**：`subId = comicData.uuid`，后续章节/图片都用这个 **uuid**，不是 path_word。

### 4.4 章节列表

```js
// 第一页（带 request_id）
`/api/v3/comic/${id}/group/${path}/chapters?limit=100&offset=0&in_mainland=true&request_id=${reqId}`
// 翻页（超过 100 时，后续不再带 request_id）
`/api/v3/comic/${id}/group/${path}/chapters?limit=100&offset=${offset}`
```

多分组**并行**拉取（`Promise.all`），按 groups 的 key 顺序保序。

### 4.5 图片加载（含 210 处理，最有价值）

```js
loadEp: async (comicId, epId) => {
    let attempt = 0, maxAttempts = 5
    while (attempt < maxAttempts) {
        try {
            let reqId = await this.getReqID()
            res = await this.networkGet(
                `${apiUrl}/api/v3/comic/${comicId}/chapter2/${epId}?in_mainland=true&request_id=${reqId}`,
                this.headers)

            if (res.status === 210) {
                // ★ 210 = 访问过于频繁，服务端会告知还需等待多少秒
                let waitTime = 40000
                let body = JSON.parse(res.body)
                if (body.message?.includes("Expected available in")) {
                    let m = body.message.match(/(\d+)\s*seconds/)
                    if (m) waitTime = parseInt(m[1]) * 1000
                }
                await new Promise(r => setTimeout(r, waitTime))
                throw "Retry"                     // 计为一次重试，循环再来
            }
            ...
            // 画质替换（★ 与我们的实现不同）
            let hd = contents.map(u =>
                u.replace(/([./])c\d+x\.[a-zA-Z]+$/, `$1c${this.imageQuality}x.webp`))
            // 按 words 还原页序
            let images = new Array(hd.length).fill("")
            for (let i = 0; i < hd.length; i++) images[words[i]] = hd[i]
            return { images }
        } catch (e) {
            if (e !== "Retry") throw e
            if (++attempt >= maxAttempts) throw e
        }
    }
}
```

**两个关键点**：
1. **210 是"限速"而非"封禁"**：解析 `Expected available in N seconds`，**精确等待 N 秒后重试**，最多 5 次
2. **画质替换用 `c{N}x.webp`**（保留 c 前缀、改尺寸、换 webp 扩展名）

---

## 五、多线路机制（重点）

### 5.1 Venera 的做法：向服务端要线路

```js
async refreshAppApi() {
    const url = "https://api.copy-manga.com/api/v3/system/network2?platform=3"
    let res = await fetch(url, { headers: this.headers })
    if (res.status === 200) {
        let data = await res.json()
        this.settings.base_url = data.results.api[0][0]   // ★ 取第一个推荐域名
    }
}
```

`init()` 里调用 → 拿到 `base_url` → 之后所有请求 `https://${base_url}/api/v3/...`。

用户也可在设置里手动改 `base_url`（输入框 + 域名正则校验）。

### 5.2 我的实测结果（重要修正）

**① 线路下发接口可用**

```
GET https://api.copy-manga.com/api/v3/system/network2?platform=3  → 200
results.api = [["api.copy202601.com"], ["api.copy202601.com"]]
→ Venera 取 api[0][0] = api.copy202601.com
```

**② 但服务端推荐的线路，数据可能是空的！**

对同一部作品（章节接口）逐线路实测：

| 线路 | HTTP | 章节数 | 耗时 | 结论 |
|---|---|---|---|---|
| api.copy202601.com（官方推荐） | 200 | **0（total:0）** | 803ms | ⚠️ 连通但无数据 |
| api.copy4000.com | 200 | **0（total:0）** | 831ms | ⚠️ 连通但无数据 |
| api.2025copy.com | 000 | - | - | ❌ 不可达 |
| api.copy3000.com | 000 | - | 12s | ❌ 超时 |
| api.mangacopy.com | 000 | - | - | ❌ 不可达 |
| **api.manga2026.xyz** | 200 | **5** | **829ms** | ✅ 可用（最快） |
| api.copy2000.online | 200 | 0 | 820ms | ⚠️ 连通但无数据 |
| **api.2024manga.com** | 200 | **5** | 1830ms | ✅ 可用 |

**结论：不能盲信服务端推荐，必须校验"数据非空"。**
`copy202601`/`copy4000`/`copy2000` 都返回 HTTP 200 + `total:0`，
如果只看状态码就会误判为"线路正常"，用户看到的是"0 章"。

### 5.3 最佳线路

| 维度 | 结论 |
|---|---|
| 速度 | `api.manga2026.xyz` 最快（~830ms） |
| 数据完整 | `manga2026.xyz` ≈ `2024manga.com` |
| 官方推荐 | `api.copy202601.com`（但数据空，不能单独用） |

**推荐策略（比 Venera 更稳）**：
```
候选顺序 = 官方下发接口推荐 → 实测有数据的域名 → 内置兜底列表
判定可用 = HTTP 200 且 返回 list 非空
```

### 5.4 210 的三种含义（实测发现）

| 触发场景 | 响应 message | 正确应对 |
|---|---|---|
| 请求过频 | `Expected available in N seconds` | 等 N 秒后重试 |
| 作品下架/合并 | `該作品已下架或已合并入其他同系列作品` | **重试无用**，提示用户搜其他版本 |
| 破解客户端检测（网页端） | 「检测到破解版本…等待 1 小时」 | 换出口 IP / 等 1 小时 |

> 旧实现把所有 210 一律当"风控"并重试，对"已下架"场景是无效重试。

---

## 六、对当前 Android 项目的落地改动

| # | 文件 | 改动 | 依据 |
|---|---|---|---|
| 1 | `Api.java` | 新增 `refreshRecommendedHosts()`：启动时调 `network2` 拿推荐域名，带 HMAC 签名、缓存 5 分钟 | Venera `refreshAppApi` |
| 2 | `Api.java` | `fallbackChain()` 把推荐域名排在内置列表**之前**并去重 | 同上 |
| 3 | `Api.java` | `chaptersFast()` **空章节自动换线路**（最多试 3 个），成功则 `rememberGoodHost` | 实测数据不同步 |
| 4 | `Api.java` | 210 改为**读响应体**：`extract210Message` / `parse210WaitSec` / `is210OffShelf`，三处判断统一 | Venera `loadEp` |
| 5 | `Api.java` | `chapterImages()` 统一做画质替换（在线阅读也高清） | Venera `loadEp` |
| 6 | `Downloader.java` | 画质正则 `([./])c\d+x\.[a-zA-Z]+$ → $1c1500x.webp`（原为 `h1500x`） | Venera 同款正则 |
| 7 | `MainActivity.java` | `onCreate` 后台线程触发 `Api.refreshRecommendedHosts()` | Venera `init()` |
| 8 | `MainActivity.java` | 设置文案 `高清画质（h1500x）` → `高清画质（c1500x.webp）` | 命名修正 |
| 9 | `ComicDetailActivity.java` | 210 时若 `Api.is210OffShelf()` → 显示"作品已下架/已合并"，不进入重试循环 | 210 多义 |

### MuMu 实测

- 启动日志：`CopyManga: host dispatch: [api.copy202601.com]` ✅（下发成功）
- 详情页正常加载 36 章（空数据时自动换线路机制生效）
- 在线阅读：`c1500x.webp` 高清图**正常加载**（画面清晰，无 404）
- 应用零崩溃（crash buffer 0 条）

### 遗留/建议

1. **未做**：设备指纹轮换（Venera 的 `auto_clear_device_info`）。技术上可行，
   但与"登录态稳定性"有取舍，建议做成设置项（默认关）。
2. **未做**：大陆线路（region=1）+ `marketing.aiacgn.com` 换 `request_id`。
   海外线路少一次请求，暂不需要。
3. 建议：把"线路数据完整性"做成**定期自检**（启动/24h），把实测可用线路缓存到 Prefs。

---

## 附录：官方 APK 认证机制逆向与本项目落地（v3.1）

### 官方 App（copymanga 3.1.1）的认证分层

| 层 | 字段 | 作用 |
|---|---|---|
| 传输 | `X-Auth-Signature` + `X-Auth-Timestamp` | HMAC-SHA256(时间戳)，防重放/伪造（与 Venera 同款） |
| 设备 | `deviceInfo` / `pseudoID` / `umString` | 设备画像 |
| **身份** | **`buildSignature`** | **运行时读取自身 APK 签名证书摘要**，证明"我是正版构建" |
| 会话 | `authorization: Token …` | 登录态 |
| 网络 | `request_id` + `/api/v3/system/network2` | 国内线路换票 + 动态线路下发 |

**关键发现**：官方证书指纹（SHA1 `73493C45…`）**未硬编码**在 `libapp.so`（命中 0 处），
说明它不是共享密钥，而是"各自报各自的证书"——任何客户端都能读自己的证书上报。

### 实测：build-signature 不是放行硬门槛

3 个域名 × 4 组头（无 / 我方证书 / 驼峰头名 / 官方证书）→ **响应完全一致**（均 200、数据相同）。
说明该头是服务端打分/灰度的**软信号**，不是接口准入条件。

### 本项目落地（诚实自证，不冒充官方）

新增 `ClientIdentity.java`：
- 运行时读取**本机 APK 签名证书 SHA-1**（Android 9+ 用 `GET_SIGNING_CERTIFICATES`）
- 稳定 `clientId`（持久化）——与"每次请求换设备指纹"方向相反，
  让服务端看到"同一个客户端"而非成千上万一次性身份
- 每请求 `nonce` + 毫秒时间戳
- `build-signature` / `x-client-id` / `x-client-nonce` / `x-client-ts` 四个头
- App 分支把 `|clientId|nonce` **纳入 HMAC 覆盖范围** → 时间窗 + 身份绑定 + 防重放

设置项三档：关闭 / 基础 / 完整（默认完整）。

### 能力边界（诚实结论）

身份认证能降低被判定为爬虫的概率，但**无法消除 IP 级 210**——
后者只能靠换出口 IP（切 WiFi/移动数据、开代理），App 内无法做到。
