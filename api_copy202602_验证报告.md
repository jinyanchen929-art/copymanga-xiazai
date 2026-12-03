# `api.copy202602.com` 可用性验证报告

验证时间：2026-12-03 10:1x（GMT+8）
验证方式：`nslookup` / `ping` / `curl.exe`（Schannel TLS）+ Venera 风格 App 签名头

---

## 1. DNS 解析 ✅ 正常

```
服务器: router.h3c.com (192.168.40.1)
api.copy202602.com
  A    104.21.46.93
  A    172.67.137.83
  AAAA 2606:4700:3033::6815:2e5d
  AAAA 2606:4700:3033::ac43:8953
```

托管在 **Cloudflare**，IPv4/IPv6 均解析正常。

## 2. 网络连通性 ✅ 正常

```
ping 104.21.46.93: 发送 2 / 接收 2 / 丢失 0 (0%)
最短 174ms / 最长 174ms / 平均 174ms
```

无丢包，TLS 握手正常（curl 能完成 HTTPS 请求）。

## 3. 接口逐项验证

| 接口 | HTTP | 数据 | 说明 |
|---|---|---|---|
| `/api/v3/system/network2?platform=3` | 200 | `api` 列表 2 项 | ✅ 线路下发正常 |
| `/api/v3/h5/homeIndex` | 200 | recComics / hotComics / newComics / rankDayComics / rankWeekComics / finishComics **全部 0 条** | ⚠️ 连通但无数据 |
| `/api/v3/comics?limit=5&offset=0&ordering=-datetime_updated&theme=&top=` | 200 | `total=0, list=[]` | ⚠️ 空列表 |
| `/api/v3/search/comic?limit=5&offset=0&q=test&q_type=` | 200 | 1 条 | ✅ 搜索可用 |
| `/api/v3/ranks?...&audience_type=1&date_type=1` | **210** | `Error: "1" 不是有效的選擇` | ⚠️ 参数枚举不匹配（我方传参问题，非域名故障）；改传 0 仍报 `"0" 不是有效的選擇` |

## 4. 结论

**域名本身完全可用**（DNS / 连通 / TLS / 线路下发 / 搜索接口均正常），
**但该线路的数据是空的**：首页各榜单、漫画列表全部返回 0 条。

这是与 `api.copy202601.com` 相同的"空壳线路"现象——服务端返回 200 + `请求成功`，
但 `results.list` 为空。若仅凭状态码判断，会误认为线路健康，用户实际看到的是"0 章 / 无内容"。

### 建议

1. **不加入默认线路**：数据为空，加入后反而会让用户看到空白列表。
2. 可作为**候选线路**放在回退链末尾，但必须依赖现有的「空数据自动换线路」机制
   （`chaptersFast` / `chapterImages` 的空列表兜底）才能避免影响体验。
3. `ranks` 的 210 是我方参数枚举与该线路不匹配，需实测服务端接受的值；
   不影响域名可用性结论。

### 与既有发现的一致性

本结论印证了 v2.6 的实测：`copy202601` / `copy4000` / `copy202602` 这类官方/新域名
都可能返回"HTTP 200 但 total:0"，**线路可用性判定必须校验数据非空，不能只看状态码**。
