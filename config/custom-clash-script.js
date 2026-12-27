function main(config) {
    const AUTO = "Auto";
    const DIRECT = "Direct";
    const FALLBACK = "Final";
    /** 是否屏蔽走代理的 UDP 443 (QUIC/HTTP3)，避免经 UDP 黑洞或 TCP-over-TCP 节点拉视频卡死并毫秒级回退 TCP */
    const REJECT_PROXY_QUIC = true;
    /** 规则源镜像模式："github"（默认，保持 raw.githubusercontent.com 零回归）| "jsdelivr" | "custom" */
    const RULE_PROVIDER_MIRROR_MODE = "github";
    /**
     * 自定义镜像前缀（仅 RULE_PROVIDER_MIRROR_MODE === "custom" 时生效）。
     * - 以 "/gh" 结尾（如 "https://fastly.jsdelivr.net/gh"）时按 jsDelivr 格式拼接："<prefix>/<repo>@<branch>/<subPath>"
     * - 否则按 GitHub raw 代理格式拼接："<prefix>/https://raw.githubusercontent.com/<repo>/<branch>/<subPath>"
     */
    const RULE_PROVIDER_CUSTOM_MIRROR_PREFIX = "";
    /**
     * 可选：双端 Tailscale 共存开关（默认 false，零回归）。
     * - Android 端（TAILSCALE_MODE = "builtin"）：使用 Mihomo 内置 type: tailscale (tsnet) 出站，参考 config/tailscale-coexist.example.yaml 添加 TAILSCALE 出站，严禁加 dialer-proxy。
     * - Windows 桌面端（TAILSCALE_MODE = "desktop-official"）：配合官方 Tailscale Windows 客户端，在 TUN 中排除 100.64.0.0/10 与 fd7a:115c:a1e0::/48 并置顶放行 tailscale*.exe。
     */
    const ENABLE_TAILSCALE_COEXIST = false;
    const TAILSCALE_MODE = "builtin"; // "builtin" | "desktop-official"
    const TAILSCALE_PROXY_NAME = "TAILSCALE";
    /** 可选：配合 REJECT_PROXY_QUIC = true，跳过 UDP/443 REJECT 注入的规则集名称列表（默认空数组 100% 零回归） */
    const ALLOW_PROXY_QUIC_RULESETS = [];
    /** 可选：配合 REJECT_PROXY_QUIC = true，在拦截前通过 NOT 排除保留原始策略组路由的放行域名后缀列表（默认空数组 100% 零回归） */
    const ALLOW_PROXY_QUIC_DOMAINS = [];
    /**
     * 可选：目标平台裁剪模式（默认 "all" 保持全平台兼容零回归）。
     * - "all"：全平台规则集（c-proc-rej 已后移至域名 MRS 之后，大幅减少无谓进程/UID 查询）
     * - "android"：跳过纯 Windows 进程拒绝规则 c-proc-rej，避免 Android 触发无效 system_server UID IPC
     * - "desktop"：跳过纯 Android 进程白名单规则 c-proc-wl-dir，避免桌面端扫描包名规则
     */
    const TARGET_PLATFORM = "all"; // "all" | "android" | "desktop"
    /** 收录所有支持 Google（含 Gemini / AI Studio / Antigravity）的地区节点：Google 系 + AI / Unity / DeepSeek 统一走这里 */
    const GOOGLE = "Google";
    /** 下载/大流量入口（select）：默认 Download-Auto，可手动秒切 Auto 作为逃生口 */
    const DOWNLOAD = "Download";
    /** 下载自动回退组（fallback）：仅放指定海外节点，末尾附 Auto 自动兜底 */
    const DOWNLOAD_AUTO = "Download-Auto";
    /** 独立模式（无桌面预构建组）下 Download-Auto 默认收录的订阅标记 */
    const DOWNLOAD_SUB_MARK = "✅";
    /** 不支持 Google / Gemini / AI Studio / Antigravity 的国家/地区国旗（中国大陆、港澳、俄白及受制裁/受限地区） */
    const UNSUPPORTED_GOOGLE_FLAGS = new Set([
        "🇨🇳", // 中国大陆
        "🇭🇰", // 香港
        "🇲🇴", // 澳门
        "🇷🇺", // 俄罗斯
        "🇧🇾", // 白俄罗斯
        "🇮🇷", // 伊朗
        "🇰🇵", // 朝鲜
        "🇸🇾", // 叙利亚
        "🇨🇺", // 古巴
        "🇻🇪", // 委内瑞拉
        "🇦🇫", // 阿富汗
        "🇲🇲", // 缅甸
    ]);
    /** 无国旗节点兜底匹配不支持 Google 的地区名称（保留中国台湾/台北等；英文加词边界避免误伤 Tirana / Cubao 等） */
    const UNSUPPORTED_GOOGLE_NAME_RE =
        /香港|澳门|中国(?!台湾|台北|高雄|台中|台南|新北|桃园|新竹|基隆|嘉义)|大陆|回国|俄罗斯|莫斯科|圣彼得堡|白俄罗斯|明斯克|伊朗|德黑兰|朝鲜|北韩|古巴|叙利亚|委内瑞拉|阿富汗|缅甸|克里米亚|\b(?:Hong\s*Kong|Macau|Macao|China|Mainland|Russia|Moscow|Belarus|Minsk|Iran|Tehran|North\s*Korea|DPRK|Cuba|Syria|Venezuela|Afghanistan|Myanmar|Burma|Crimea)\b/i;
    /** 无国旗节点安全缩写匹配（CN(?!2) 避开 CN2 线路；MO 要求大写且避开 US-MO / /mo；不匹配 CU/BY 避免误伤 CU9929 或英文 by） */
    const UNSUPPORTED_GOOGLE_CODE_RE =
        /(?:^|[^A-Za-z])(?:HK(?:G|T|BN|IX)?|RU|CN(?!2))(?:$|[^A-Za-z])/i;
    const UNSUPPORTED_MACAU_CODE_RE = /(?:^|[^A-Za-z/-])MO(?:$|[^A-Za-z])/;
    const INFO_NODE_RE =
        /剩余流量|套餐到期|到期时间|过期时间|距离下次重置|重置流量|更新订阅|最新官网|官方网站|防失联|网址发布|traffic|expire/i;
    /** Google 组排除的订阅标记（❤ 同时兼容 ❤️ 与不带 U+FE0F 的 ❤） */
    const EXCLUDED_GOOGLE_SUB_MARKS = ["❤", "💶", "🦜", "💍"];

    const DEFAULT_AUTO = "🚀 节点选择";
    const DEFAULT_DIRECT = "🎯 全球直连";
    const DEFAULT_FALLBACK = "🐟 漏网之鱼";

    /** 占位：将「未在 PROXY_GROUP_ORDER 中单独列出的组」按当前数组中的相对顺序插入到此处（一般为订阅里其余策略组） */
    const PROXY_GROUP_ORDER_REST = "__REST__";

    /**
     * 最终 proxy-groups 在客户端中的显示顺序。
     * 除 PROXY_GROUP_ORDER_REST 外每一项为 group.name，须与上方 AUTO / GOOGLE 等常量一致。
     * DIRECT / FALLBACK 来自订阅里「全球直连」「漏网之鱼」经脚本改名后的 name，不写进列表时等同「未点名」，会走 __REST__ 或末尾兜底。
     */
    const PROXY_GROUP_ORDER = [
        AUTO,
        GOOGLE,
        DOWNLOAD,
        DOWNLOAD_AUTO,
        DIRECT,
        FALLBACK,
        PROXY_GROUP_ORDER_REST,
    ];

    /**
     * ========== 本地测试规则（改这里即可，无需动下方流水线） ==========
     * 生成后会插入到 rules 最前面，优先于订阅规则集匹配。
     *
     * 字段说明：
     * - type：Mihomo 规则类型，如 DOMAIN / DOMAIN-SUFFIX / DOMAIN-KEYWORD / PROCESS-NAME / IP-CIDR 等
     * - pattern：匹配内容（域名、进程名、IP 等）；type 为 MATCH 时可省略
     * - target：策略组，可用上方常量 AUTO / GOOGLE / DIRECT / FALLBACK / REJECT，或任意已有组名
     * - noResolve：可选，IP 类规则设为 true 时追加 ,no-resolve
     *
     * 进程规则需客户端开启 find-process-mode（建议 strict），否则 PROCESS-NAME 不生效。
     *
     * 示例：
     * { type: "DOMAIN-SUFFIX", pattern: "test.example.com", target: AUTO },
     * { type: "DOMAIN-KEYWORD", pattern: "debug", target: AUTO },
     * { type: "PROCESS-NAME", pattern: "chrome.exe", target: GOOGLE },
     * { type: "PROCESS-NAME", pattern: "WeChat.exe", target: DIRECT },
     * { type: "MATCH", target: "REJECT" }, // reject all
     */
    const LOCAL_TEST_RULES = [
        // { type: "MATCH", target: "REJECT" }, // reject all
        // { type: "DOMAIN-SUFFIX", pattern: "example.com", target: AUTO },
        // { type: "PROCESS-NAME", pattern: "YourApp.exe", target: AUTO },
    ];

    /** @param {{ type: string; pattern?: string; target: string; noResolve?: boolean }} rule */
    const formatLocalTestRule = (rule) => {
        if (!rule || !rule.type || !rule.target || (rule.type !== "MATCH" && !rule.pattern)) {
            console.warn("LOCAL_TEST_RULES: skip invalid entry", rule);
            return null;
        }
        if (rule.type === "MATCH") {
            return `MATCH,${rule.target}`;
        }
        const suffix = rule.noResolve ? ",no-resolve" : "";
        return `${rule.type},${rule.pattern},${rule.target}${suffix}`;
    };

    /**
     * @param {Array<Record<string, unknown>>} groups
     * @param {string[]} template
     */
    const reorderProxyGroupsByTemplate = (groups, template) => {
        const explicit = new Set(template.filter((t) => t !== PROXY_GROUP_ORDER_REST));
        const used = new Set();
        const out = [];

        const appendRest = () => {
            for (const g of groups) {
                if (!g || typeof g.name !== "string") {
                    continue;
                }
                if (used.has(g.name) || explicit.has(g.name)) {
                    continue;
                }
                used.add(g.name);
                out.push(g);
            }
        };

        for (const token of template) {
            if (token === PROXY_GROUP_ORDER_REST) {
                appendRest();
                continue;
            }
            const g = groups.find((x) => x && x.name === token);
            if (g && !used.has(g.name)) {
                used.add(g.name);
                out.push(g);
            }
        }

        for (const g of groups) {
            if (!g || typeof g.name !== "string") {
                continue;
            }
            if (!used.has(g.name)) {
                used.add(g.name);
                out.push(g);
            }
        }

        return out;
    };

    const AUTO_GROUP_PROPS = {
        name: AUTO,
        type: "fallback",
        url: "https://www.gstatic.com/generate_204",
        interval: 7200,
        timeout: 2000,
        "selected-timeout": 2000,
        "max-failed-times": 2,
        "max-connect-times": 60,
        "expected-status": 204,
        lazy: false,
        "disable-udp": false,
    };

    const BUILTIN_POLICY_NAMES = new Set(["DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE"]);

    const stripProviderIncludeFields = (group) => {
        delete group.use;
        delete group["include-all"];
        delete group["include-all-proxies"];
        delete group["include-all-providers"];
        delete group.filter;
        delete group["exclude-filter"];
        delete group["exclude-type"];
    };

    const stripAutoTestFields = (group) => {
        delete group.url;
        delete group.interval;
        delete group.timeout;
        delete group["selected-timeout"];
        delete group.lazy;
        delete group["expected-status"];
        delete group["max-failed-times"];
        delete group["max-connect-times"];
        delete group.tolerance;
        stripProviderIncludeFields(group);
    };

    const modifyProxyGroup = (group) => {
        if (!group || typeof group !== "object") {
            return group;
        }
        if (group.name === DEFAULT_AUTO) {
            return { ...group, ...AUTO_GROUP_PROPS };
        }
        if (Array.isArray(group.proxies)) {
            group.proxies = group.proxies.map((proxy) =>
                proxy === DEFAULT_AUTO ? AUTO : proxy
            );
        }
        return group;
    };

    try {
        if (!config || typeof config !== "object") {
            console.error("Config is null or undefined");
            return null;
        }
        const hasProxies = Array.isArray(config.proxies) && config.proxies.length > 0;
        const tailscaleProxyNames = new Set(
            (Array.isArray(config.proxies) ? config.proxies : [])
                .filter(
                    (p) =>
                        p &&
                        typeof p.name === "string" &&
                        p.name &&
                        typeof p.type === "string" &&
                        p.type.toLowerCase() === "tailscale"
                )
                .map((p) => p.name)
        );
        const hasProxyProviders =
            config["proxy-providers"] &&
            typeof config["proxy-providers"] === "object" &&
            Object.keys(config["proxy-providers"]).length > 0;
        if (!Array.isArray(config["proxy-groups"]) || config["proxy-groups"].length === 0) {
            if (!hasProxies && !hasProxyProviders) {
                console.error("Config has neither proxy-groups nor proxies");
                return config;
            }
            const seedAutoGroup = hasProxies
                ? {
                      ...AUTO_GROUP_PROPS,
                      proxies: config.proxies
                          .map((p) => (p && typeof p.name === "string" ? p.name : ""))
                          .filter((name) => name && !tailscaleProxyNames.has(name)),
                  }
                : {
                      ...AUTO_GROUP_PROPS,
                      use: Object.keys(config["proxy-providers"]),
                  };
            config["proxy-groups"] = [
                seedAutoGroup,
                { name: DIRECT, type: "select", proxies: ["DIRECT", AUTO] },
                { name: FALLBACK, type: "select", proxies: [AUTO, "DIRECT"] },
            ];
        }

        // PROCESS-NAME 规则依赖进程查找；off 时规则集不会生效
        config["proxy-groups"] = config["proxy-groups"].map(modifyProxyGroup);

        if (config["proxy-groups"].length > 0) {
            let autoIndex = config["proxy-groups"].findIndex((g) => g && g.name === AUTO);
            if (autoIndex < 0) {
                autoIndex = 0;
                const oldAutoName = config["proxy-groups"][0].name;
                config["proxy-groups"][0] = { ...config["proxy-groups"][0], ...AUTO_GROUP_PROPS };
                if (typeof oldAutoName === "string" && oldAutoName !== AUTO) {
                    config["proxy-groups"].slice(1).forEach((group) => {
                        if (Array.isArray(group.proxies)) {
                            group.proxies = group.proxies.map((p) => (p === oldAutoName ? AUTO : p));
                        }
                    });
                }
            }

            /** 仅裁剪紧跟在数字序号后的大写单字母后缀（如 "香港 01A" -> "香港 01"），避免误伤英文地区名（Japan/Singapore/GIA）或破坏定价键名 */
            const removeLastChar = (name) => {
                if (typeof name === "string" && name.length > 2 && /\d[A-Z]$/.test(name)) {
                    return name.slice(0, -1);
                }
                return name;
            };

            const groupNames = new Set([AUTO, GOOGLE, DOWNLOAD, DOWNLOAD_AUTO, DIRECT, FALLBACK]);
            for (const g of config["proxy-groups"]) {
                if (g && typeof g.name === "string" && g.name) {
                    groupNames.add(g.name);
                }
            }

            const exitFlagCache = new Map();
            /** 零数组分配提取节点名中的最后一个地区国旗 emoji（连续两个 Regional Indicator 码位 U+1F1E6..U+1F1FF），兼容 Boa / QuickJS / V8 */
            const extractExitRegionFlag = (name) => {
                let cached = exitFlagCache.get(name);
                if (cached !== undefined) {
                    return cached;
                }
                let lastFlag = "";
                const len = name.length;
                for (let i = 0; i < len; ) {
                    const cp1 = name.codePointAt(i);
                    const step1 = cp1 > 0xffff ? 2 : 1;
                    if (cp1 >= 0x1f1e6 && cp1 <= 0x1f1ff && i + step1 < len) {
                        const cp2 = name.codePointAt(i + step1);
                        if (cp2 >= 0x1f1e6 && cp2 <= 0x1f1ff) {
                            const step2 = cp2 > 0xffff ? 2 : 1;
                            lastFlag = name.slice(i, i + step1 + step2);
                            i += step1 + step2;
                            continue;
                        }
                    }
                    i += step1;
                }
                exitFlagCache.set(name, lastFlag);
                return lastFlag;
            };

            const cleanNameCache = new Map();
            const isCleanProxyName = (proxy) => {
                if (typeof proxy !== "string") {
                    return false;
                }
                let hit = cleanNameCache.get(proxy);
                if (hit !== undefined) {
                    return hit;
                }
                hit =
                    !groupNames.has(proxy) &&
                    !BUILTIN_POLICY_NAMES.has(proxy) &&
                    !tailscaleProxyNames.has(proxy) &&
                    !INFO_NODE_RE.test(proxy);
                cleanNameCache.set(proxy, hit);
                return hit;
            };

            const CHINA_MAINLAND_NAME_RE =
                /中国(?!台湾|台北|高雄|台中|台南|新北|桃园|新竹|基隆|嘉义)|大陆|回国|\b(?:China|Mainland)\b/i;
            const CHINA_MAINLAND_CODE_RE = /(?:^|[^A-Za-z])CN(?!2)(?:$|[^A-Za-z])/i;

            const isChinaMainlandNode = (proxy) => {
                if (typeof proxy !== "string") {
                    return false;
                }
                const exitFlag = extractExitRegionFlag(proxy);
                if (exitFlag) {
                    return exitFlag === "🇨🇳";
                }
                return CHINA_MAINLAND_NAME_RE.test(proxy) || CHINA_MAINLAND_CODE_RE.test(proxy);
            };

            /**
             * 支持 Google（含 Gemini / AI Studio / Antigravity）的地区节点：
             * 在裁剪尾字母前判定，且排除策略组、内置策略与订阅信息伪节点；
             * 含国旗时以最后一个国旗（落地地区）为准，避免误伤「🇺🇸 美国 CN2 GIA」「🇯🇵 日本 广港IPLC」「🇨🇳➡️🇯🇵 沪日专线」等中转节点；
             * 无国旗时回退中英文地区名与安全缩写匹配。
             */
            const isGoogleSupportedRegionNode = (proxy) => {
                if (!isCleanProxyName(proxy)) {
                    return false;
                }
                const exitFlag = extractExitRegionFlag(proxy);
                if (exitFlag) {
                    return !UNSUPPORTED_GOOGLE_FLAGS.has(exitFlag);
                }
                return (
                    !UNSUPPORTED_GOOGLE_NAME_RE.test(proxy) &&
                    !UNSUPPORTED_GOOGLE_CODE_RE.test(proxy) &&
                    !UNSUPPORTED_MACAU_CODE_RE.test(proxy)
                );
            };

            /** 旧版无预设 Google 组时，额外按 EXCLUDED_GOOGLE_SUB_MARKS（❤️ / 💶 / 🦜 / 💍）过滤 */
            const isGoogleSupportedNode = (proxy) =>
                typeof proxy === "string" &&
                !EXCLUDED_GOOGLE_SUB_MARKS.some((mark) => proxy.includes(mark)) &&
                isGoogleSupportedRegionNode(proxy);

            const autoGroup = config["proxy-groups"][autoIndex];
            const autoHasProviderBacking =
                (Array.isArray(autoGroup.use) && autoGroup.use.length > 0) ||
                autoGroup["include-all"] === true ||
                autoGroup["include-all-providers"] === true ||
                (autoGroup["include-all-proxies"] === true && hasProxies);
            const proxyList = Array.isArray(config.proxies) ? config.proxies : [];
            const rawLeafNamesFromConfig = proxyList
                .map((p) => (p && typeof p.name === "string" ? p.name : ""))
                .filter((name) => name && isCleanProxyName(name));
            const rawAutoEntries = Array.isArray(autoGroup.proxies) ? autoGroup.proxies : [];
            const cleanedAutoEntries = rawAutoEntries.filter(isCleanProxyName);
            const rawAutoProxies =
                cleanedAutoEntries.length > 0
                    ? cleanedAutoEntries
                    : rawLeafNamesFromConfig.length > 0
                      ? rawLeafNamesFromConfig
                      : rawAutoEntries.filter(
                            (p) =>
                                typeof p === "string" &&
                                !groupNames.has(p) &&
                                !tailscaleProxyNames.has(p) &&
                                !INFO_NODE_RE.test(p)
                        );
            if (rawAutoProxies.length > 0) {
                autoGroup.proxies = [...rawAutoProxies];
            } else if (autoHasProviderBacking) {
                // Provider-backed subscription with no inline proxies: do NOT inject "DIRECT" at index 0
                // of a fallback group (which would hijack 100% of traffic to DIRECT).
                delete autoGroup.proxies;
            } else {
                autoGroup.proxies = ["DIRECT"];
            }
            const existingGoogleIndex = config["proxy-groups"].findIndex(
                (g, idx) => idx !== autoIndex && g && g.name === GOOGLE
            );
            const hasPreconfiguredGoogle = existingGoogleIndex >= 0;
            const existingGoogleGroup = hasPreconfiguredGoogle
                ? config["proxy-groups"][existingGoogleIndex]
                : null;
            if (hasPreconfiguredGoogle) {
                config["proxy-groups"].splice(existingGoogleIndex, 1);
                autoIndex = config["proxy-groups"].indexOf(autoGroup);
            }

            const existingDownloadAutoIndex = config["proxy-groups"].findIndex(
                (g, idx) => idx !== autoIndex && g && g.name === DOWNLOAD_AUTO
            );
            const hasPreconfiguredDownloadAuto = existingDownloadAutoIndex >= 0;
            const existingDownloadAutoGroup = hasPreconfiguredDownloadAuto
                ? config["proxy-groups"][existingDownloadAutoIndex]
                : null;
            if (hasPreconfiguredDownloadAuto) {
                config["proxy-groups"].splice(existingDownloadAutoIndex, 1);
                autoIndex = config["proxy-groups"].indexOf(autoGroup);
            }

            const existingDownloadIndex = config["proxy-groups"].findIndex(
                (g, idx) => idx !== autoIndex && g && g.name === DOWNLOAD
            );
            if (existingDownloadIndex >= 0) {
                config["proxy-groups"].splice(existingDownloadIndex, 1);
                autoIndex = config["proxy-groups"].indexOf(autoGroup);
            }

            const rawGoogleSourceProxies = hasPreconfiguredGoogle
                ? Array.isArray(existingGoogleGroup?.proxies)
                    ? existingGoogleGroup.proxies
                    : []
                : rawAutoProxies;
            let googleIndexes;
            if (hasPreconfiguredGoogle) {
                // 桌面端已按用户的订阅与地区筛选生成 Google 组：兜底排除不支持 Google/AI 的地区，同时清理伪节点/组名引用
                googleIndexes = rawGoogleSourceProxies
                    .map((proxy, index) => (isGoogleSupportedRegionNode(proxy) ? index : -1))
                    .filter((index) => index >= 0);
            } else {
                googleIndexes = rawGoogleSourceProxies
                    .map((proxy, index) => (isGoogleSupportedNode(proxy) ? index : -1))
                    .filter((index) => index >= 0);
            }

            const rawDownloadSourceProxies = hasPreconfiguredDownloadAuto
                ? Array.isArray(existingDownloadAutoGroup?.proxies)
                    ? existingDownloadAutoGroup.proxies
                    : []
                : rawAutoProxies;
            const downloadAutoIndexes = rawDownloadSourceProxies
                .map((proxy, index) => {
                    if (!isCleanProxyName(proxy)) {
                        return -1;
                    }
                    if (hasPreconfiguredDownloadAuto) {
                        return index;
                    }
                    return proxy.includes(DOWNLOAD_SUB_MARK) && !isChinaMainlandNode(proxy) ? index : -1;
                })
                .filter((index) => index >= 0);

            const rawProxyNames = new Set();
            const candidateCounts = new Map();
            for (const proxy of proxyList) {
                if (!proxy || typeof proxy.name !== "string") {
                    continue;
                }
                rawProxyNames.add(proxy.name);
                const candidate = removeLastChar(proxy.name);
                candidateCounts.set(candidate, (candidateCounts.get(candidate) || 0) + 1);
            }

            const proxyRenameMap = new Map();
            for (const proxy of proxyList) {
                if (!proxy || typeof proxy.name !== "string") {
                    continue;
                }
                const oldName = proxy.name;
                const candidate = removeLastChar(oldName);
                const canRename =
                    candidate !== oldName &&
                    candidateCounts.get(candidate) === 1 &&
                    !rawProxyNames.has(candidate) &&
                    !groupNames.has(candidate) &&
                    !BUILTIN_POLICY_NAMES.has(candidate);
                const finalName = canRename ? candidate : oldName;
                proxyRenameMap.set(oldName, finalName);
                proxy.name = finalName;
            }

            config["proxy-groups"].forEach((group) => {
                if (Array.isArray(group.proxies)) {
                    group.proxies = group.proxies.map((proxy) => proxyRenameMap.get(proxy) ?? proxy);
                }
            });

            const autoGroupProxies = Array.isArray(autoGroup.proxies) ? autoGroup.proxies : [];
            const renamedGoogleSourceProxies = hasPreconfiguredGoogle
                ? rawGoogleSourceProxies.map((proxy) => proxyRenameMap.get(proxy) ?? proxy)
                : autoGroupProxies;
            const googleProxies = googleIndexes
                .map((index) => renamedGoogleSourceProxies[index])
                .filter(Boolean);
            const cleanAutoFallback = autoGroupProxies.filter(
                (p) =>
                    typeof p === "string" &&
                    !groupNames.has(p) &&
                    !tailscaleProxyNames.has(p) &&
                    !INFO_NODE_RE.test(p)
            );
            const supportedFromAuto = autoGroupProxies.filter(isGoogleSupportedRegionNode);
            const googleFallbackProxies =
                supportedFromAuto.length > 0
                    ? supportedFromAuto
                    : cleanAutoFallback.length > 0
                      ? cleanAutoFallback
                      : ["DIRECT"];
            if (googleProxies.length === 0) {
                console.warn(`未匹配到支持 Google 的地区节点，${GOOGLE} 策略组回退为可用节点列表`);
            }

            const proxyTypeByName = new Map();
            for (const proxy of proxyList) {
                if (!proxy || typeof proxy.name !== "string") {
                    continue;
                }
                proxyTypeByName.set(
                    proxy.name,
                    typeof proxy.type === "string" ? proxy.type.toLowerCase() : ""
                );
            }

            const DOWNLOAD_LOW_PRIORITY_TYPES = new Set(["http", "socks5"]);
            const renamedDownloadSourceProxies = hasPreconfiguredDownloadAuto
                ? rawDownloadSourceProxies.map((proxy) => proxyRenameMap.get(proxy) ?? proxy)
                : autoGroupProxies;
            const downloadSeen = new Set();
            const downloadDeduped = downloadAutoIndexes
                .map((index) => renamedDownloadSourceProxies[index])
                .filter((name) => {
                    if (!name || downloadSeen.has(name)) {
                        return false;
                    }
                    downloadSeen.add(name);
                    return true;
                });
            const downloadPreferred = [];
            const downloadDeprioritized = [];
            for (const name of downloadDeduped) {
                if (DOWNLOAD_LOW_PRIORITY_TYPES.has(proxyTypeByName.get(name))) {
                    downloadDeprioritized.push(name);
                } else {
                    downloadPreferred.push(name);
                }
            }
            const downloadAutoProxies = [...downloadPreferred, ...downloadDeprioritized];

            // Google 收录支持 Google 的地区节点；整份继承 Auto 的 fallback / url / interval /
            // max-connect-times，才会自己测速、参与积分重排，
            // 并在标题后显示 (connectTimes/maxConnectTimes)。
            const providerOnlyMode =
                rawAutoProxies.length === 0 && !hasPreconfiguredGoogle && autoHasProviderBacking;
            const googleGroup = {
                ...autoGroup,
                name: GOOGLE,
                "max-connect-times": 100,
                proxies: googleProxies.length > 0 ? googleProxies : [...googleFallbackProxies],
            };
            if (providerOnlyMode && googleProxies.length === 0) {
                // Preserve provider `use`/`include-all` for pure proxy-provider subscriptions and filter out
                // unsupported Google regions + info pseudo-nodes via Mihomo's native exclude-filter.
                delete googleGroup.proxies;
                const providerExclude =
                    "(?i)(🇨🇳|🇭🇰|🇲🇴|🇷🇺|🇧🇾|🇮🇷|🇰🇵|🇸🇾|🇨🇺|🇻🇪|🇦🇫|🇲🇲|香港|Hong\\s*Kong|澳门|Macau|Macao|大陆|回国|俄罗斯|Russia|白俄罗斯|Belarus|伊朗|Iran|朝鲜|古巴|叙利亚|委内瑞拉|阿富汗|缅甸|Myanmar|剩余流量|套餐到期|到期时间|官方网站)";
                googleGroup["exclude-filter"] =
                    typeof googleGroup["exclude-filter"] === "string" && googleGroup["exclude-filter"]
                        ? `${googleGroup["exclude-filter"]}|${providerExclude}`
                        : providerExclude;
            } else {
                stripProviderIncludeFields(googleGroup);
            }

            const downloadGroup = {
                name: DOWNLOAD,
                type: "select",
                proxies: [DOWNLOAD_AUTO, AUTO],
            };

            const downloadAutoGroup = {
                ...autoGroup,
                name: DOWNLOAD_AUTO,
                type: "fallback",
                url: "https://www.gstatic.com/generate_204",
                interval: 600,
                timeout: 1500,
                "selected-timeout": 1500,
                "max-failed-times": 2,
                "max-connect-times": 60,
                "expected-status": 204,
                lazy: true,
                "disable-udp": false,
                proxies:
                    downloadAutoProxies.length > 0
                        ? downloadAutoProxies.includes(AUTO)
                            ? downloadAutoProxies
                            : [...downloadAutoProxies, AUTO]
                        : [AUTO],
            };
            stripProviderIncludeFields(downloadAutoGroup);

            config["proxy-groups"].splice(autoIndex + 1, 0, googleGroup, downloadGroup, downloadAutoGroup);

            const nodeGroupNames = [autoGroup.name, GOOGLE];
            config["proxy-groups"].forEach((group) => {
                if (
                    !group ||
                    group === autoGroup ||
                    group === googleGroup ||
                    group === downloadGroup ||
                    group === downloadAutoGroup
                ) {
                    return;
                }
                if (group.name === DEFAULT_DIRECT || group.name === DIRECT) {
                    // 已经叫 Direct 时也要落成 select。停在 fallback / url-test 上时，
                    // DIRECT 还没测速成功就会被跳过，组会落到 Auto 或别的节点。
                    group.name = DIRECT;
                    group.type = "select";
                    group.proxies = ["DIRECT", ...nodeGroupNames];
                    stripAutoTestFields(group);
                } else if (group.name === DEFAULT_FALLBACK || group.name === FALLBACK) {
                    group.name = FALLBACK;
                    group.type = "select";
                    group.proxies = [...nodeGroupNames, "DIRECT"];
                    stripAutoTestFields(group);
                } else if (!group.type || group.type === "select") {
                    group.proxies = [...nodeGroupNames, "DIRECT"];
                } else if (Array.isArray(group.proxies)) {
                    // 保留订阅中非 select 自动测速/负载均衡组的原有节点，仅同步改名引用
                    group.proxies = group.proxies.map((p) => {
                        if (p === DEFAULT_DIRECT) return DIRECT;
                        if (p === DEFAULT_FALLBACK) return FALLBACK;
                        return p;
                    });
                }
            });

            if (!config["proxy-groups"].some((g) => g && g.name === DIRECT)) {
                config["proxy-groups"].push({
                    name: DIRECT,
                    type: "select",
                    proxies: ["DIRECT", ...nodeGroupNames],
                });
            }
            if (!config["proxy-groups"].some((g) => g && g.name === FALLBACK)) {
                config["proxy-groups"].push({
                    name: FALLBACK,
                    type: "select",
                    proxies: [...nodeGroupNames, "DIRECT"],
                });
            }

            config["proxy-groups"] = reorderProxyGroupsByTemplate(config["proxy-groups"], PROXY_GROUP_ORDER);
        }

        /**
         * 统一构造规则源基址 URL。
         * @param {string} repo 例如 "MetaCubeX/meta-rules-dat"
         * @param {string} branch 例如 "meta" / "release"
         * @param {string} subPath 可选子路径，例如 "geo" / "mrs" / ""
         */
        const resolveRuleProviderBase = (repo, branch, subPath = "") => {
            const cleanSubPath = String(subPath || "").replace(/^\/+|\/+$/g, "");
            const suffix = cleanSubPath ? `/${cleanSubPath}` : "";
            if (RULE_PROVIDER_MIRROR_MODE === "jsdelivr") {
                return `https://cdn.jsdelivr.net/gh/${repo}@${branch}${suffix}`;
            }
            if (RULE_PROVIDER_MIRROR_MODE === "custom") {
                const prefix = RULE_PROVIDER_CUSTOM_MIRROR_PREFIX.trim().replace(/\/+$/, "");
                if (!prefix) {
                    throw new Error(
                        'RULE_PROVIDER_MIRROR_MODE="custom" requires a non-empty RULE_PROVIDER_CUSTOM_MIRROR_PREFIX'
                    );
                }
                if (prefix.endsWith("/gh")) {
                    return `${prefix}/${repo}@${branch}${suffix}`;
                }
                return `${prefix}/https://raw.githubusercontent.com/${repo}/${branch}${suffix}`;
            }
            return `https://raw.githubusercontent.com/${repo}/${branch}${suffix}`;
        };

        /** 自建规则集发布分支（MikeKen-Ken/custome-rule release：c-* 及一手源聚合编译的 games-cn / cn / trackerslist / ads） */
        const CUSTOME_RAW_BASE = resolveRuleProviderBase("MikeKen-Ken/custome-rule", "release", "");
        /** MetaCubeX/meta-rules-dat（v2fly geosite / Loyalsoldier geoip 每日生成）：geosite 与 geoip 分目录，URL 单独拼接 */
        const METACUBEX_GEO_BASE = resolveRuleProviderBase("MetaCubeX/meta-rules-dat", "meta", "geo");
        /** Loyalsoldier/geoip 原生 .mrs 发布分支 */
        const LOYALSOLDIER_GEOIP_BASE = resolveRuleProviderBase("Loyalsoldier/geoip", "release", "mrs");

        /** 与 custome-rule release 文件名一致：c-* 自建 + 一手源聚合编译规则集 */
        const CUSTOME_EXTRA_RULESETS = new Set(["games-cn", "cn", "trackerslist", "ads"]);
        const isCustomeRuleset = (name) => name.startsWith("c-") || CUSTOME_EXTRA_RULESETS.has(name);

        const ruleProvidersList = [
            // MetaCubeX/meta-rules-dat（v2fly / Loyalsoldier 一手活跃源，12 条）
            ["private", "private.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/private.mrs`],
            ["privateip", "privateip.mrs", "ipcidr", "mrs", 86400, `${METACUBEX_GEO_BASE}/geoip/private.mrs`],
            ["ntp", "category-ntp.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/category-ntp.mrs`],
            ["stun", "category-stun.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/category-stun.mrs`],
            ["microsoft-cn", "microsoft-cn.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/microsoft@cn.mrs`],
            ["apple-cn", "apple-cn.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/apple@cn.mrs`],
            ["ai", "ai.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/category-ai-!cn.mrs`],

            // Loyalsoldier/geoip 原生 .mrs（1 条）
            ["cnip", "cnip.mrs", "ipcidr", "mrs", 86400, `${LOYALSOLDIER_GEOIP_BASE}/cn.mrs`],

            // MikeKen-Ken/custome-rule 一手源聚合编译（4 条）
            ["ads", "ads.mrs", "domain", "mrs", 86400],
            ["trackerslist", "trackerslist.mrs", "domain", "mrs", 86400],
            ["games-cn", "games-cn.mrs", "domain", "mrs", 28800],
            ["cn", "cn.mrs", "domain", "mrs", 86400],

            // fake-ip-filter 专用（dns.fake-ip-filter 引用；c-real-ip 由 CI 从 MetaCubeX 游戏列表过滤 Steam 域并合并国内补丁生成）
            ["c-real-ip", "c-real-ip.mrs", "domain", "mrs"],

            ["c-reject", "c-reject.mrs", "domain", "mrs"],
            ["c-proc-rej", "c-proc-rej.list", "classical", "text"],
            ["c-proc-wl-dir", "c-proc-wl-dir.list", "classical", "text"],
            ["c-proc-dir", "c-proc-dir.list", "classical", "text"],
            ["c-proc-pxy", "c-proc-pxy.list", "classical", "text"],
            ["c-proc-jp", "c-proc-jp.list", "classical", "text"],
            ["c-proc-google", "c-proc-google.list", "classical", "text"],
            ["c-wl-dir", "c-wl-dir.mrs", "domain", "mrs"],
            // c-wl-pxy.yaml 当前为空，CI 不会发布 c-wl-pxy.mrs；有域名后再取消注释
            // ["c-wl-pxy", "c-wl-pxy.mrs", "domain", "mrs"],
            ["c-pxy", "c-pxy.mrs", "domain", "mrs"],
            ["c-jp", "c-jp.mrs", "domain", "mrs"],
            ["c-dir", "c-dir.mrs", "domain", "mrs"],
            ["c-dl", "c-dl.mrs", "domain", "mrs"],

            // Telegram（MetaCubeX geosite + geoip）→ Download 组
            ["telegram", "telegram.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/telegram.mrs`],
            ["telegramip", "telegramip.mrs", "ipcidr", "mrs", 86400, `${METACUBEX_GEO_BASE}/geoip/telegram.mrs`],

            // 容器镜像仓库（Docker / GHCR / GCR / Quay 等，仅 9 条纯镜像域名）→ Download 组
            ["container", "category-container.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/category-container.mrs`],

            // Google 系（MetaCubeX meta-rules-dat）：geosite:google 已含 YouTube / Gemini / Drive / googleapis.cn
            // 第 6 项为完整 URL，覆盖默认 `${CUSTOME_RAW_BASE}/${filename}` 拼接
            ["google", "google.mrs", "domain", "mrs", 86400, `${METACUBEX_GEO_BASE}/geosite/google.mrs`],
            ["googleip", "googleip.mrs", "ipcidr", "mrs", 86400, `${METACUBEX_GEO_BASE}/geoip/google.mrs`],
        ];

        const resolveRulesetBase = (name) => {
            if (isCustomeRuleset(name)) {
                return CUSTOME_RAW_BASE;
            }
            return "";
        };

        const DAILY_UPSTREAM_RULESETS = new Set([
            "private",
            "privateip",
            "ntp",
            "stun",
            "ads",
            "trackerslist",
            "microsoft-cn",
            "apple-cn",
            "ai",
            "cn",
            "cnip",
            "telegram",
            "telegramip",
            "container",
            "google",
            "googleip",
        ]);

        // 每个 provider 间隔错开 2 分钟，平滑并发 TLS 请求与解析期内存/GC 峰值（rule-providers 刷新仅持单 provider loadBufMutex，不持 tunnel.configMux）
        // 元组第 5 项可指定基础 interval（秒）；上游日更规则集基础 86400s（24h），自建 c-* / games-cn 基础 28800s（8h），再叠加 index * 120s 错峰
        config["rule-providers"] = Object.fromEntries(
            ruleProvidersList.map(
                ([name, filename, behavior, format, intervalOverride, urlOverride], index) => {
                    const base = resolveRulesetBase(name);
                    const defaultInterval = DAILY_UPSTREAM_RULESETS.has(name) ? 86400 : 28800;
                    const interval = (intervalOverride ?? defaultInterval) + index * 120;
                    const url = urlOverride ?? (base ? `${base}/${filename}` : "");
                    if (!url) {
                        throw new Error(`Rule provider "${name}" is missing a download URL`);
                    }
                    return [
                        name,
                        {
                            type: "http",
                            behavior,
                            format,
                            path: `./ruleset/${filename}`,
                            url,
                            interval,
                        },
                    ];
                }
            )
        );

        /** ipcidr 规则集须 no-resolve，与 rule-providers 的 behavior 一致 */
        const ipCidrRuleSets = new Set(
            ruleProvidersList.filter(([, , behavior]) => behavior === "ipcidr").map(([name]) => name)
        );

        const formatRuleSet = (setName, target) =>
            ipCidrRuleSets.has(setName)
                ? `RULE-SET,${setName},${target},no-resolve`
                : `RULE-SET,${setName},${target}`;

        const allowQuicRuleSetNames = new Set(
            ALLOW_PROXY_QUIC_RULESETS.map((name) => String(name || "").trim()).filter(Boolean)
        );
        const allowQuicDomainMatchers = ALLOW_PROXY_QUIC_DOMAINS.map((domain) =>
            String(domain || "")
                .trim()
                .replace(/^\+\./, "")
                .replace(/^\./, "")
                .toLowerCase()
        )
            .filter(Boolean)
            .map((host) => `(NOT,((DOMAIN-SUFFIX,${host})))`);

        const formatProxyQuicRejectRule = (setName) => {
            const parts = ["(NETWORK,UDP)", "(DST-PORT,443)", ...allowQuicDomainMatchers];
            if (setName) {
                parts.push(
                    ipCidrRuleSets.has(setName)
                        ? `(RULE-SET,${setName},no-resolve)`
                        : `(RULE-SET,${setName})`
                );
            }
            return `AND,(${parts.join(",")}),REJECT`;
        };

        /**
         * 连接规则流水线：数组顺序即匹配优先级。
         * - reject：拒绝
         * - direct：直连（单集 name 或批量 names）
         * - proxy：走代理（单集 name 或批量 names）
         * - footer：漏网 MATCH
         */
        const isAndroidTarget = TARGET_PLATFORM === "android";
        const isDesktopTarget = TARGET_PLATFORM === "desktop";
        const RULE_PIPELINE = [
            { kind: "reject", name: "c-reject" },

            // 私网优先于进程规则，避免 LAN 流量及 Android 端触发无谓的进程/UID 查询
            { kind: "direct", names: ["private", "privateip"] },
            { kind: "direct", names: isDesktopTarget ? ["c-wl-dir"] : ["c-proc-wl-dir", "c-wl-dir"] },

            // c-wl-pxy.yaml 当前为空，与上方 ruleProvidersList 保持同步注释
            // { kind: "proxy", name: "c-wl-pxy", target: AUTO },

            // 广告拦截优先于 Google 组：doubleclick 等 Google 广告域名仍走 REJECT
            { kind: "reject", name: "ads" },

            // 将仅含桌面 .exe 的 c-proc-rej 后移至高频域名 MRS 之后，恢复 find-process-mode: strict 惰性收益
            ...(isAndroidTarget ? [] : [{ kind: "reject", name: "c-proc-rej" }]),

            // 容器镜像仓库（含 +.gcr.io）前移至 google 之前，避免 GCR 大流量被 Google 高价值节点截胡
            { kind: "proxy", name: "container", target: DOWNLOAD },

            // Google 系：域名 + Google IP 段 + Google 进程 → Google 组（支持 Google 的地区节点）
            // 位于 c-dir 之前：想让某个 Google 域名直连，须写进 c-wl-dir（c-dir 不会生效）
            { kind: "proxy", names: ["google", "googleip", "c-proc-google"], target: GOOGLE },

            { kind: "direct", names: ["c-proc-dir", "c-dir"] },

            // 大流量下载与 Telegram 媒体：位于 ai 之前避免被 ai 里的 +.hf.co 截胡
            { kind: "proxy", names: ["c-dl", "telegram", "telegramip"], target: DOWNLOAD },

            // 进程 / 域名 / AI 三组 → Google 组（支持 Google 的地区节点）；
            // 位于 c-dir 之后，写进 c-dir 的域名照旧优先直连
            { kind: "proxy", names: ["c-proc-jp", "c-jp", "ai"], target: GOOGLE },
            { kind: "proxy", name: "c-proc-pxy", target: AUTO },
            { kind: "proxy", name: "c-pxy", target: AUTO },

            {
                kind: "direct",
                names: [
                    "games-cn",
                    "microsoft-cn",
                    "apple-cn",
                    "trackerslist",
                    "cn",
                    "cnip",
                ],
            },

            { kind: "footer" },
        ];

        const pipelineRules = RULE_PIPELINE.flatMap((entry) => {
            switch (entry.kind) {
                case "reject":
                    return [formatRuleSet(entry.name, "REJECT")];
                case "direct": {
                    const names = entry.names ?? [entry.name];
                    return names.map((n) => formatRuleSet(n, DIRECT));
                }
                case "proxy": {
                    const names = entry.names ?? [entry.name];
                    return names.flatMap((n) =>
                        REJECT_PROXY_QUIC && !allowQuicRuleSetNames.has(n)
                            ? [formatProxyQuicRejectRule(n), formatRuleSet(n, entry.target)]
                            : [formatRuleSet(n, entry.target)]
                    );
                }
                case "footer":
                    return REJECT_PROXY_QUIC
                        ? [formatProxyQuicRejectRule(""), `MATCH,${FALLBACK}`]
                        : [`MATCH,${FALLBACK}`];
                default:
                    return [];
            }
        });

        const localRules = LOCAL_TEST_RULES.map(formatLocalTestRule).filter(Boolean);
        let finalRules = [...localRules, ...pipelineRules];
        if (ENABLE_TAILSCALE_COEXIST) {
            const ensureUniqueCidrs = (list, required) => {
                const out = Array.isArray(list) ? [...list] : [];
                const seen = new Set(out.map((item) => String(item).trim().toLowerCase()));
                for (const cidr of required) {
                    const key = cidr.toLowerCase();
                    if (!seen.has(key)) {
                        out.push(cidr);
                        seen.add(key);
                    }
                }
                return out;
            };
            const escapeRegExp = (str) => String(str).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
            const TAILSCALE_V4_CIDR = "100.64.0.0/10";
            const TAILSCALE_V6_CIDR = "fd7a:115c:a1e0::/48";
            const LAN_V4_CIDR = "192.168.0.0/16";

            if (TAILSCALE_MODE === "desktop-official") {
                if (
                    Array.isArray(config.proxies) &&
                    config.proxies.some(
                        (p) => p && typeof p.type === "string" && p.type.toLowerCase() === "tailscale"
                    )
                ) {
                    console.warn(
                        'TAILSCALE_MODE="desktop-official" 使用官方 Tailscale Windows 客户端，请移除 Mihomo 内置 type: tailscale 出站以避免节点/端口冲突'
                    );
                }
                if (config.tun && typeof config.tun === "object" && !Array.isArray(config.tun)) {
                    config.tun["route-exclude-address"] = ensureUniqueCidrs(
                        config.tun["route-exclude-address"],
                        [LAN_V4_CIDR, TAILSCALE_V4_CIDR, TAILSCALE_V6_CIDR]
                    );
                }
                if (
                    config.sniffer &&
                    typeof config.sniffer === "object" &&
                    !Array.isArray(config.sniffer) &&
                    Array.isArray(config.sniffer["skip-dst-address"])
                ) {
                    config.sniffer["skip-dst-address"] = ensureUniqueCidrs(
                        config.sniffer["skip-dst-address"],
                        [LAN_V4_CIDR, TAILSCALE_V4_CIDR, TAILSCALE_V6_CIDR]
                    );
                }
                const targetAlt =
                    TAILSCALE_PROXY_NAME === "TAILSCALE"
                        ? "TAILSCALE"
                        : `(?:${escapeRegExp(TAILSCALE_PROXY_NAME)}|TAILSCALE)`;
                const conflictTailscaleOutboundRe = new RegExp(
                    `^IP-CIDR6?\\s*,\\s*(?:100\\.64\\.0\\.0\\/10|fd7a:115c:a1e0::\\/48)\\s*,\\s*${targetAlt}(?:\\s*,.*)?$`,
                    "i"
                );
                const desktopTailscaleRules = [
                    "PROCESS-NAME,tailscale.exe,DIRECT",
                    "PROCESS-NAME,tailscaled.exe,DIRECT",
                    "PROCESS-NAME,tailscale-ipn.exe,DIRECT",
                    `IP-CIDR,${TAILSCALE_V4_CIDR},DIRECT,no-resolve`,
                    `IP-CIDR6,${TAILSCALE_V6_CIDR},DIRECT,no-resolve`,
                ];
                const desktopRuleSet = new Set(desktopTailscaleRules.map((r) => r.toLowerCase()));
                finalRules = finalRules.filter((r) => {
                    if (typeof r !== "string") {
                        return true;
                    }
                    const trimmed = r.trim();
                    return (
                        !conflictTailscaleOutboundRe.test(trimmed) &&
                        !desktopRuleSet.has(trimmed.toLowerCase())
                    );
                });
                finalRules.unshift(...desktopTailscaleRules);
                if (config.dns && typeof config.dns === "object" && !Array.isArray(config.dns)) {
                    const existingPolicy =
                        config.dns["nameserver-policy"] &&
                        typeof config.dns["nameserver-policy"] === "object" &&
                        !Array.isArray(config.dns["nameserver-policy"])
                            ? config.dns["nameserver-policy"]
                            : {};
                    const hasTsNetPolicy = Object.keys(existingPolicy).some((selector) =>
                        selector.toLowerCase().includes("ts.net")
                    );
                    if (!hasTsNetPolicy) {
                        config.dns["nameserver-policy"] = {
                            "+.ts.net": ["100.100.100.100#DIRECT"],
                            ...existingPolicy,
                        };
                    }
                }
            } else if (TAILSCALE_MODE === "builtin") {
                if (Array.isArray(config.proxies)) {
                    for (const p of config.proxies) {
                        if (
                            p &&
                            typeof p.type === "string" &&
                            p.type.toLowerCase() === "tailscale" &&
                            p["dialer-proxy"]
                        ) {
                            console.warn(
                                `检测到 type: tailscale 节点 "${p.name}" 配置了 dialer-proxy，已自动移除以防阻断 STUN/DERP 与 UDP 打洞`
                            );
                            delete p["dialer-proxy"];
                        }
                    }
                }
                const hasTailscaleTarget =
                    (Array.isArray(config.proxies) &&
                        config.proxies.some((p) => p && p.name === TAILSCALE_PROXY_NAME)) ||
                    (Array.isArray(config["proxy-groups"]) &&
                        config["proxy-groups"].some((g) => g && g.name === TAILSCALE_PROXY_NAME));
                if (!hasTailscaleTarget) {
                    console.warn(
                        `ENABLE_TAILSCALE_COEXIST 已开启，但未在 proxies 或 proxy-groups 中找到 "${TAILSCALE_PROXY_NAME}"，已跳过 Tailscale 规则注入；请参考 config/tailscale-coexist.example.yaml 添加`
                    );
                } else {
                    const conflictTailscaleDirectRe =
                        /^IP-CIDR6?\s*,\s*(?:100\.64\.0\.0\/10|fd7a:115c:a1e0::\/48)\s*,\s*(?:DIRECT|Direct|🎯\s*全球直连)(?:\s*,.*)?$/i;
                    const builtinTailscaleRules = [
                        `IP-CIDR,${TAILSCALE_V4_CIDR},${TAILSCALE_PROXY_NAME},no-resolve`,
                        `IP-CIDR6,${TAILSCALE_V6_CIDR},${TAILSCALE_PROXY_NAME},no-resolve`,
                    ];
                    const builtinRuleSet = new Set(builtinTailscaleRules.map((r) => r.toLowerCase()));
                    finalRules = finalRules.filter((r) => {
                        if (typeof r !== "string") {
                            return true;
                        }
                        const trimmed = r.trim();
                        return (
                            !conflictTailscaleDirectRe.test(trimmed) &&
                            !builtinRuleSet.has(trimmed.toLowerCase())
                        );
                    });
                    finalRules.unshift(...builtinTailscaleRules);
                }
            } else {
                console.warn(
                    `未知的 TAILSCALE_MODE "${TAILSCALE_MODE}"，请使用 "builtin"（Android）或 "desktop-official"（Windows 桌面端）；已跳过 Tailscale 规则注入`
                );
            }
        }
        config.rules = finalRules;

        if (Array.isArray(config?.dns?.["fake-ip-filter"])) {
            const legacyKwRuleRe = /^RULE-SET\s*,\s*c-real-ip-kw\s*,\s*real-ip$/i;
            const legacyFakeipRuleRe = /^RULE-SET\s*,\s*fakeip-filter\s*,\s*real-ip$/i;
            const steamcloudRule = "DOMAIN-KEYWORD,steamcloud,real-ip";
            const expandedFakeipRules = [
                "RULE-SET,private,real-ip",
                "RULE-SET,ntp,real-ip",
                "RULE-SET,stun,real-ip",
                "DOMAIN-WILDCARD,time.*.com,real-ip",
                "DOMAIN-WILDCARD,ntp.*.com,real-ip",
                "DOMAIN-WILDCARD,stun.*.*,real-ip",
                "DOMAIN-WILDCARD,stun.*.*.*,real-ip",
            ];
            const seen = new Set();
            const migrated = [];
            const pushUnique = (item) => {
                if (typeof item === "string") {
                    const key = item.trim();
                    if (seen.has(key)) return;
                    seen.add(key);
                }
                migrated.push(item);
            };
            for (const entry of config.dns["fake-ip-filter"]) {
                if (typeof entry === "string") {
                    const trimmed = entry.trim();
                    if (legacyKwRuleRe.test(trimmed)) {
                        pushUnique(steamcloudRule);
                        continue;
                    }
                    if (legacyFakeipRuleRe.test(trimmed)) {
                        expandedFakeipRules.forEach(pushUnique);
                        continue;
                    }
                }
                pushUnique(entry);
            }
            config.dns["fake-ip-filter"] = migrated;
        }

        // 兼容旧版 Merge 文件中仍残留于 dns.nameserver-policy 的 rule-set:...,fakeip-filter,... 引用，保持键顺序不变
        if (
            config?.dns?.["nameserver-policy"] &&
            typeof config.dns["nameserver-policy"] === "object" &&
            !Array.isArray(config.dns["nameserver-policy"])
        ) {
            const migratedPolicy = {};
            for (const [key, value] of Object.entries(config.dns["nameserver-policy"])) {
                if (/^rule-set\s*:/i.test(key)) {
                    const colonIdx = key.indexOf(":");
                    const prefix = key.slice(0, colonIdx + 1);
                    const sets = key
                        .slice(colonIdx + 1)
                        .split(",")
                        .map((s) => s.trim())
                        .filter((s) => s && s.toLowerCase() !== "fakeip-filter");
                    if (sets.length === 0) {
                        continue;
                    }
                    migratedPolicy[`${prefix}${sets.join(",")}`] = value;
                } else {
                    migratedPolicy[key] = value;
                }
            }
            config.dns["nameserver-policy"] = migratedPolicy;
        }

        if (config.proxies) {
            config.proxies = config.proxies.map((proxy) => {
                if (!proxy || typeof proxy !== "object") {
                    return proxy;
                }
                const proxyType = typeof proxy.type === "string" ? proxy.type.toLowerCase() : "";
                if (proxyType === "snell" && Number(proxy.version ?? 1) < 3) {
                    delete proxy.udp;
                } else if (proxyType === "hysteria2") {
                    delete proxy.up;
                    delete proxy.down;
                    if (!proxy["bbr-profile"]) {
                        proxy["bbr-profile"] = "aggressive";
                    }
                    if (!proxy.cwnd || Number(proxy.cwnd) <= 0) {
                        proxy.cwnd = 64;
                    }
                    if (!proxy["initial-stream-receive-window"]) {
                        proxy["initial-stream-receive-window"] = 4194304;
                    }
                    if (!proxy["max-stream-receive-window"]) {
                        proxy["max-stream-receive-window"] = 16777216;
                    }
                    if (!proxy["initial-connection-receive-window"]) {
                        proxy["initial-connection-receive-window"] = 8388608;
                    }
                    if (!proxy["max-connection-receive-window"]) {
                        proxy["max-connection-receive-window"] = 33554432;
                    }
                } else if (proxyType === "anytls") {
                    if (!proxy["idle-session-check-interval"]) {
                        proxy["idle-session-check-interval"] = 30;
                    }
                    if (!proxy["idle-session-timeout"]) {
                        proxy["idle-session-timeout"] = 60;
                    }
                    if (!proxy["min-idle-session"]) {
                        proxy["min-idle-session"] = 2;
                    }
                } else if (proxyType === "tuic") {
                    if (!proxy["congestion-controller"]) {
                        proxy["congestion-controller"] = "bbr";
                    }
                    if (!proxy["bbr-profile"]) {
                        proxy["bbr-profile"] = "aggressive";
                    }
                    if (proxy["reduce-rtt"] === undefined) {
                        proxy["reduce-rtt"] = true;
                    }
                }
                return proxy;
            });
        }

        return config;
    } catch (error) {
        console.error("Generate config error:", error);
        return null;
    }
}
