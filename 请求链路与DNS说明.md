# Clash 配置：请求链路与 DNS 说明

> 基于 `config/new-clash-config.yaml` + `config/custom-clash-script.js` 整理（2026-12-21 已同步）。  
> 远程规则集（`ruleset/*.mrs`、`c-proc-*.list`）是否包含具体域名/进程，需以实际 ruleset 与运行日志为准。

---

## 1. 配置组成

| 文件 | 作用 |
| --- | --- |
| `config/new-clash-config.yaml` | 基础配置：TUN、DNS、`fake-ip-filter`、`nameserver-policy`、Sniffer、全局选项（`geodata-mode: false`） |
| `config/custom-clash-script.js` | 动态生成 `proxy-groups`、`rule-providers`（30 条活跃）、`rules`，并兼容迁移旧版 `fake-ip-filter` / `nameserver-policy` |
| `config/custom-merge-script.js` | 多订阅合并脚本（落地国旗优先 → `helpers.resolveFlag` → 英文国家/城市名兜底） |
| 远程 ruleset（30 条，已 100% 脱离 `DustinWin/ruleset_geodata`） | `MetaCubeX/meta-rules-dat@meta`（12 条）+ `Loyalsoldier/geoip@release`（1 条）+ `MikeKen-Ken/custome-rule@release`（17 条） |

---

## 2. 总体架构

```text
应用
  │
  ├─ DNS 查询 ──► TUN dns-hijack (any:53) ──► 内置 DNS (127.0.0.1:1053)
  │
  └─ TCP/UDP 连接 ──► TUN (vEthernet [macOS 自动剔除], stack: mixed, auto-route, strict-route)
                        │
                        ▼
                  规则匹配 (mode: rule)
                        │
          ┌─────────────┼─────────────┐
          ▼             ▼             ▼
       REJECT        DIRECT         代理策略组
                               (Auto / Google / Download / Final)
```

### 2.1 关键全局项

| 项 | 值 | 含义 |
| --- | --- | --- |
| `mode` | `rule` | 按规则选策略组（UI 直连/全局/离线也统一落为 `rule` + `MATCH,...`） |
| `enhanced-mode` | `fake-ip` | DNS 增强模式为假 IP |
| `fake-ip-range` | `198.18.0.1/16` | IPv4 假 IP 池（`ipv6: false` 默认关闭） |
| `fake-ip-filter-mode` | `rule` | 假/真 IP 由独立 DNS 规则决定 |
| `respect-rules` | `true` | DNS 查询按路由规则选出口；Direct 模式下客户端自动将 `dns.nameserver` 切为 `direct-nameserver` |
| `geodata-mode` | `false` | 全量走 `.mrs` `rule-providers`，不加载 GeoIP/GeoSite 数据库 |
| `store-fake-ip` | `true` | 假 IP 映射持久化 |
| `etag-support` | `true` | 规则集支持 HTTP ETag / 304 复用缓存 |
| `find-process-mode` | `strict` | 惰性进程查找（`c-proc-rej` 已后移至 `private`/`privateip` 之后减少 LAN 开销） |
| `sniffer` | 开启 | 从 HTTP/TLS/QUIC 还原域名（私网/组播 `skip-dst-address` 跳过） |
| `fallback` | 空 | 未启用 fallback 分流，由 `nameserver-policy` 精确分派 |

---

## 3. DNS：核心机制

### 3.1 `fake-ip-filter`（决定返回 `real-ip` 还是 `fake-ip`）

当前规则（已彻底拆分原 `DustinWin/fakeip-filter`）：

```yaml
fake-ip-filter-mode: rule
fake-ip-filter:
  - RULE-SET,private,real-ip           # MetaCubeX geosite/private
  - RULE-SET,ntp,real-ip               # MetaCubeX geosite/category-ntp
  - RULE-SET,stun,real-ip              # MetaCubeX geosite/category-stun
  - RULE-SET,trackerslist,real-ip      # custome-rule（XIU2 + ngosang 一手源）
  - RULE-SET,c-real-ip,real-ip         # custome-rule（Steam + 国内 App/网银/局域网/连通性）
  - DOMAIN-WILDCARD,time.*.com,real-ip # 中间通配保留在 YAML 内联
  - DOMAIN-WILDCARD,ntp.*.com,real-ip
  - DOMAIN-WILDCARD,stun.*.*,real-ip
  - DOMAIN-WILDCARD,stun.*.*.*,real-ip
  - DOMAIN-KEYWORD,steamcloud,real-ip
  - ...                                # 海外非国内 real-ip 精准条目（Nintendo/Xbox/Apple 更新/Battle.net 等）
  - MATCH,fake-ip
```

### 3.2 本地 DNS 上游与 `nameserver-policy`（按顺序首匹配）

| 配置项 | 上游 | 用途 |
| --- | --- | --- |
| `default-nameserver` | `tls://223.5.5.5:853`、`https://223.5.5.5/dns-query`、`https://120.53.53.53/dns-query` | Bootstrap 解析 |
| `proxy-server-nameserver` | `https://223.5.5.5/dns-query`、`https://120.53.53.53/dns-query`、`tls://223.5.5.5:853` | 解析代理节点服务器域名 |
| `nameserver` | `https://1.1.1.1/dns-query`、`https://8.8.8.8/dns-query`、`https://9.9.9.9/dns-query`、`tls://1.0.0.1:853` | 默认海外 DoH/DoT（Direct 模式自动切为 `direct-nameserver`） |
| `direct-nameserver` | `https://223.5.5.5/dns-query`、`https://120.53.53.53/dns-query`、`tls://223.5.5.5:853` | 直连出口解析（统一 IP 复用 HTTP/2 连接池） |

`nameserver-policy` 优先级：

1. **连通性探测与 Steam 国内 CDN**：`+.msftconnecttest.com`、`+.msftncsi.com`、`+.captive.apple.com`、`+.connect.rom.miui.com`、`+.steamcontent.com`、`+.steamserver.net` → 国内 `#DIRECT` DNS。
2. **代理覆盖集置前**：`rule-set:c-pxy,c-jp,google,ai` → 海外 DoH/DoT（防止与后续 `cn` / `apple-cn` 重叠的域名泄露给国内 DNS）。
3. **国内规则集（不含 `ntp` / `stun`）**：`rule-set:cn,private,c-wl-dir,c-dir,c-real-ip,trackerslist,games-cn,microsoft-cn,apple-cn` → 国内 `#DIRECT` DNS（避免海外 STUN / NTP 被国内 DNS 污染）。

---

## 4. 策略组（`custom-clash-script.js` 生成）

| 策略组 | 类型 | 说明 |
| --- | --- | --- |
| `Auto` | 原「🚀 节点选择」改名 | 主力自动/手动代理出口（UDP 过滤模式下仅含支持 UDP 节点） |
| `Google` | 自动生成 | 收录支持 Google / Gemini / AI Studio / Antigravity 的地区节点（自动排除 🇨🇳/🇭🇰/🇲🇴/🇷🇺 等受限地区与指定订阅标记） |
| `Download` | `select` | 大流量/下载/Telegram/容器镜像入口，默认 `Download-Auto`，可手动切 `Auto` |
| `Download-Auto` | `fallback` | 默认收录 `✅` 订阅的海外节点（绕过 UDP 过滤），末尾附 `Auto` 兜底 |
| `Direct` | 原「🎯 全球直连」改名 | 国内与局域网直连 |
| `Final` | 原「🐟 漏网之鱼」改名 | 漏网流量兜底 |

---

## 5. 路由规则顺序（自上而下）

`RULE_PIPELINE` 现行顺序（`REJECT_PROXY_QUIC = true` 时代理规则前会自动生成 `AND,((NETWORK,UDP),(DST-PORT,443),(RULE-SET,...)),REJECT`）：

1. `c-reject` → **REJECT**
2. `private`、`privateip`（`no-resolve`）→ **Direct**
3. `c-proc-rej` → **REJECT**（置于私网之后，减少 LAN 无谓进程查询）
4. `c-proc-wl-dir`、`c-wl-dir` → **Direct**（`c-wl-dir` 已移除过宽的 `+.volceapplog.com` 与 `+.snssdk.com`）
5. `ads` → **REJECT**（AWAvenue + 217heidai lite 单包；优先于 `Google` 以屏蔽 Google 广告）
6. `container` → **Download**（前移至 `google` 之前，防止 `+.gcr.io` 被 `Google` 截胡）
7. `google`、`googleip`（`no-resolve`）、`c-proc-google` → **Google**
8. `c-proc-dir`、`c-dir` → **Direct**（`c-proc-dir` 已并入原 `applications.list` 98 条并收窄海外碰撞通配）
9. `c-dl`、`telegram`、`telegramip`（`no-resolve`）→ **Download**（位于 `ai` 之前避免 `+.hf.co` 被截胡）
10. `c-proc-jp`、`c-jp`、`ai` → **Google**
11. `c-proc-pxy`、`c-pxy` → **Auto**
12. `games-cn`、`microsoft-cn`、`apple-cn`、`trackerslist`、`cn`、`cnip`（`no-resolve`）→ **Direct**
13. `AND,((NETWORK,UDP),(DST-PORT,443)),REJECT`（拒绝代理漏网 QUIC，回退 TCP）
14. `MATCH,Final`

*(注：`c-wl-pxy` 当前为空文件且保持注释停用。)*

---

## 6. 规则集上游与刷新机制

- **30 条活跃 `rule-providers`**，基础刷新间隔：每日上游集 `86400s`（24h），自建 `c-*` / `games-cn` `28800s`（8h），统一叠加 `index * 120s` 错峰，**30 项刷新间隔全部互不相同**。
- **`custome-rule` 自建发布链路**：每日 cron `30 22 * * *` + push 触发；鉴权拉取最新 `MikeKen-Ken/mihomo` Linux amd64 compatible 构建工具，同步 5 个一手源后经 `diff -rq` 门禁推送至 `release` 分支（已停用每日新建 GitHub Release/Tag 堆积）。
- **双端「代理广告拦截」开关**：桌面端 `enhance/mod.rs` 与 Android `process.go` 均对齐为优先插在 `RULE-SET,c-wl-dir,` 之后、`RULE-SET,google` 之前；桌面端新增 `rule-providers.ads` 存在性校验防止普通订阅报错。

---

## 7. 参考：内核行为依据

| 行为 | 代码位置（mihomo / 本仓库 core） |
| --- | --- |
| fake-ip 只映射、不 Exchange | `dns/middleware.go` → `withFakeIP` → `fakePool.Lookup` |
| 假 IP 还原域名 | `tunnel/tunnel.go` → `preHandleMetadata` |
| 代理传域名 | `constant/metadata.go` → `AddrType`；`adapter/outbound/util.go` → `serializesSocksAddr` |
| UDP 本地解析 | `adapter/outbound/base.go` → `ResolveUDP`；`tunnel/connection.go` → `processPacket` |
| Direct 模式切国内 DNS | 桌面 `clash-verge-rev/src-tauri/src/enhance/mod.rs`；Android `core/src/main/golang/native/config/process.go` |
| `nameserver-policy` 首匹配 | `config/config.go` + `dns/resolver.go` |

官方文档：[DNS 配置](https://wiki.metacubex.one/config/dns/) · [fake-ip-filter rule 模式](https://wiki.metacubex.one/config/dns/#fake-ip-filter-mode)
