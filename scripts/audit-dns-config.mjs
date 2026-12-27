#!/usr/bin/env node
/**
 * 确定性静态 DNS 泄露与配置审计门禁（纯本地静态分析，不联网、不调用 AI、不修改系统注册表）。
 *
 * 默认审计：
 *   1) config/new-clash-config.yaml（模板本身）
 *   2) 经 config/custom-clash-script.js main(mockConfig) 渲染后的完整运行配置
 *
 * CLI：
 *   node scripts/audit-dns-config.mjs [--file <path>] [--check-windows-smhnr] [--json]
 */

import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import vm from "node:vm";
import { execFileSync } from "node:child_process";
import { createRequire } from "node:module";
import { fileURLToPath, pathToFileURL } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
export const REPO_ROOT = path.resolve(__dirname, "..");

const BUILTIN_TARGETS = new Set(["DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE"]);

const IP_MATCH_RULE_TYPES = new Set(["IP-CIDR", "IP-CIDR6", "GEOIP", "IP-ASN", "IP-SUFFIX"]);

const LOGIC_RULE_TYPES = new Set(["AND", "OR", "NOT", "SUB-RULE"]);

const DNS_KEY_TYPOS = new Map([
    ["nameserver-police", "nameserver-policy"],
    ["nameserver-policys", "nameserver-policy"],
    ["respect-rule", "respect-rules"],
    ["fake-ip-fliter", "fake-ip-filter"],
    ["fake-ip-filte", "fake-ip-filter"],
    ["fake-ip-filters", "fake-ip-filter"],
    ["fake-ip-filter-modes", "fake-ip-filter-mode"],
    ["proxy-server-nameservers", "proxy-server-nameserver"],
    ["proxy-server-nameserver-police", "proxy-server-nameserver-policy"],
    ["proxy-server-nameserver-policys", "proxy-server-nameserver-policy"],
    ["direct-nameservers", "direct-nameserver"],
    ["default-nameservers", "default-nameserver"],
    ["fall-back", "fallback"],
    ["fallbacks", "fallback"],
    ["prefer-h3s", "prefer-h3"],
    ["enhanced-modes", "enhanced-mode"],
    ["use-host", "use-hosts"],
    ["use-system-host", "use-system-hosts"],
    ["cache-algorithms", "cache-algorithm"],
]);

const PROXY_POLICY_RULESETS = new Set([
    "c-pxy",
    "c-jp",
    "c-wl-pxy",
    "c-dl",
    "c-proc-pxy",
    "c-proc-jp",
    "c-proc-google",
    "google",
    "googleip",
    "ai",
    "telegram",
    "telegramip",
    "container",
    "geolocation-!cn",
    "gfw",
    "proxy",
    "openai",
    "anthropic",
    "claude",
    "gemini",
]);

const DOMESTIC_DNS_IPS = new Set([
    "223.5.5.5",
    "223.6.6.6",
    "119.29.29.29",
    "119.28.28.28",
    "120.53.53.53",
    "114.114.114.114",
    "114.114.115.115",
    "180.76.76.76",
    "1.2.4.8",
    "210.2.4.8",
    "101.226.4.6",
    "2400:3200::1",
    "2400:3200:baba::1",
    "2402:4e00::",
]);

const DOMESTIC_DNS_HOST_RE =
    /(?:^|\.)(?:alidns\.com|doh\.pub|dot\.pub|dns\.pub|360\.cn|bytedns\d*\.com|cnnic\.cn)$/i;

const ENCRYPTED_OR_SPECIAL_SCHEME_RE = /^(?:https|tls|quic|h3|dhcp):\/\//i;
const PLAINTEXT_SCHEME_RE = /^(?:udp|tcp):\/\//i;

let cachedYaml = null;

export async function loadYamlModule() {
    if (cachedYaml) {
        return cachedYaml;
    }
    const esmCandidate = path.join(REPO_ROOT, "clash-verge-rev/node_modules/js-yaml/dist/js-yaml.mjs");
    if (fs.existsSync(esmCandidate)) {
        const mod = await import(pathToFileURL(esmCandidate).href);
        cachedYaml = mod.default ?? mod;
        return cachedYaml;
    }
    const cjsCandidate = path.join(REPO_ROOT, "clash-verge-rev/node_modules/js-yaml/index.js");
    if (fs.existsSync(cjsCandidate)) {
        const req = createRequire(import.meta.url);
        cachedYaml = req(cjsCandidate);
        return cachedYaml;
    }
    const mod = await import("js-yaml");
    cachedYaml = mod.default ?? mod;
    return cachedYaml;
}

export async function loadYamlFile(filePath) {
    const yaml = await loadYamlModule();
    const content = fs.readFileSync(filePath, "utf8");
    const parsed = yaml.load(content);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        throw new Error(`YAML file did not parse to an object: ${filePath}`);
    }
    return parsed;
}

export function buildMockSubscriptionConfig(baseConfig) {
    const cloned = structuredClone(baseConfig);
    cloned.proxies = [
        { name: "🇯🇵 JP-01", type: "vless", server: "jp.example.com", port: 443 },
        { name: "🇺🇸 US-01", type: "vless", server: "us.example.com", port: 443 },
        { name: "✅ SG-01", type: "trojan", server: "sg.example.com", port: 443 },
    ];
    cloned["proxy-groups"] = [
        { name: "🚀 节点选择", type: "select", proxies: ["🇯🇵 JP-01", "🇺🇸 US-01", "✅ SG-01"] },
        { name: "🎯 全球直连", type: "select", proxies: ["DIRECT", "🚀 节点选择"] },
        { name: "🐟 漏网之鱼", type: "select", proxies: ["🚀 节点选择", "DIRECT"] },
    ];
    return cloned;
}

export function renderConfigWithScript(baseConfig, scriptPath = path.join(REPO_ROOT, "config/custom-clash-script.js"), sourceTransform = null) {
    let source = fs.readFileSync(scriptPath, "utf8");
    if (typeof sourceTransform === "function") {
        source = sourceTransform(source);
    }
    const logs = [];
    const sandbox = {
        console: {
            log: (...args) => logs.push({ level: "log", args }),
            warn: (...args) => logs.push({ level: "warn", args }),
            error: (...args) => logs.push({ level: "error", args }),
        },
        Set,
        Map,
        Object,
        Array,
        String,
        Number,
        Boolean,
        RegExp,
        Error,
        Math,
    };
    vm.createContext(sandbox);
    vm.runInContext(source, sandbox, { filename: scriptPath });
    if (typeof sandbox.main !== "function") {
        throw new Error(`Script does not define global function main(config): ${scriptPath}`);
    }
    const result = sandbox.main(structuredClone(baseConfig));
    if (!result || typeof result !== "object") {
        throw new Error(`Script main(config) returned invalid config: ${String(result)}`);
    }
    return { config: result, logs };
}

function extractHostAndScheme(rawEntry) {
    const trimmed = String(rawEntry ?? "").trim();
    const withoutFragment = trimmed.split("#", 1)[0].trim();
    const schemeMatch = withoutFragment.match(/^([a-z0-9+.-]+):\/\//i);
    const scheme = schemeMatch ? schemeMatch[1].toLowerCase() : "";
    let rest = schemeMatch ? withoutFragment.slice(schemeMatch[0].length) : withoutFragment;
    const slashIdx = rest.indexOf("/");
    if (slashIdx >= 0) {
        rest = rest.slice(0, slashIdx);
    }
    let host = rest;
    if (host.startsWith("[")) {
        const closeIdx = host.indexOf("]");
        host = closeIdx >= 0 ? host.slice(1, closeIdx) : host.slice(1);
    } else if (host.includes(":") && !net.isIPv6(host)) {
        const lastColon = host.lastIndexOf(":");
        host = host.slice(0, lastColon);
    }
    return { raw: trimmed, withoutFragment, scheme, host: host.trim(), hasHashDirect: /#direct\b/i.test(trimmed) };
}

function isPlaintextIpEntry(entry) {
    const { scheme, host } = extractHostAndScheme(entry);
    if (!host) {
        return false;
    }
    if (scheme === "https" || scheme === "tls" || scheme === "quic" || scheme === "h3" || scheme === "dhcp") {
        return false;
    }
    if (!scheme || scheme === "udp" || scheme === "tcp") {
        return net.isIP(host) !== 0;
    }
    return false;
}

function isDomesticOrPlaintextDns(entry) {
    const s = String(entry ?? "").trim();
    if (!s) {
        return { bad: false, reason: "" };
    }
    if (/^(?:system|dhcp:\/\/)/i.test(s)) {
        return { bad: true, reason: `local/system DNS "${s}"` };
    }
    const { scheme, host, hasHashDirect } = extractHostAndScheme(s);
    if (hasHashDirect) {
        return { bad: true, reason: `forced #DIRECT DNS "${s}"` };
    }
    if (!scheme || PLAINTEXT_SCHEME_RE.test(s)) {
        return { bad: true, reason: `plaintext DNS "${s}"` };
    }
    if (!ENCRYPTED_OR_SPECIAL_SCHEME_RE.test(s)) {
        return { bad: true, reason: `unrecognized/unencrypted DNS "${s}"` };
    }
    if (DOMESTIC_DNS_IPS.has(host.toLowerCase()) || DOMESTIC_DNS_HOST_RE.test(host)) {
        return { bad: true, reason: `domestic DNS "${s}"` };
    }
    return { bad: false, reason: "" };
}

function normalizeServerList(val) {
    if (Array.isArray(val)) {
        return val.map((x) => String(x));
    }
    if (typeof val === "string") {
        return [val];
    }
    return [];
}

function splitTopLevelCommas(str) {
    const parts = [];
    let depth = 0;
    let start = 0;
    for (let i = 0; i < str.length; i += 1) {
        const ch = str[i];
        if (ch === "(") depth += 1;
        else if (ch === ")") depth = Math.max(0, depth - 1);
        else if (ch === "," && depth === 0) {
            parts.push(str.slice(start, i).trim());
            start = i + 1;
        }
    }
    parts.push(str.slice(start).trim());
    return parts;
}

function extractLogicSubRules(payloadStr) {
    const s = payloadStr.trim();
    if (!s.startsWith("(") || !s.endsWith(")")) {
        return [];
    }
    const inner = s.slice(1, -1);
    const items = [];
    let depth = 0;
    let start = -1;
    for (let i = 0; i < inner.length; i += 1) {
        const ch = inner[i];
        if (ch === "(") {
            if (depth === 0) start = i;
            depth += 1;
        } else if (ch === ")") {
            depth -= 1;
            if (depth === 0 && start >= 0) {
                items.push(inner.slice(start + 1, i).trim());
                start = -1;
            }
        }
    }
    return items;
}

function hasNoResolveParam(parts, startIndex) {
    return parts.slice(startIndex).some((p) => p.trim().toLowerCase() === "no-resolve");
}

function auditSingleRule(ruleStr, { isLeaf, providers, hasProviders, validTargets, addFinding }) {
    const trimmed = String(ruleStr ?? "").trim();
    if (!trimmed) {
        return;
    }
    const parts = splitTopLevelCommas(trimmed);
    const type = (parts[0] || "").toUpperCase();

    if (LOGIC_RULE_TYPES.has(type)) {
        const payload = parts[1] || "";
        if (!isLeaf) {
            const target = type === "SUB-RULE" ? parts[2] : parts[2];
            if (type !== "SUB-RULE" && target && validTargets && !validTargets.has(target)) {
                addFinding("Error", "rule-missing-target", `Rule "${trimmed}" references unknown policy target "${target}"`);
            }
        }
        for (const sub of extractLogicSubRules(payload)) {
            auditSingleRule(sub, { isLeaf: true, providers, hasProviders, validTargets, addFinding });
        }
        return;
    }

    if (type === "MATCH") {
        if (!isLeaf) {
            const target = parts[1] || "";
            if (!target || (validTargets && !validTargets.has(target))) {
                addFinding("Error", "rule-missing-target", `Rule "${trimmed}" references unknown policy target "${target}"`);
            }
        }
        return;
    }

    const payload = parts[1] || "";
    const target = isLeaf ? "" : parts[2] || "";
    const paramStart = isLeaf ? 2 : 3;

    if (!isLeaf && target && validTargets && !validTargets.has(target)) {
        addFinding("Error", "rule-missing-target", `Rule "${trimmed}" references unknown policy target "${target}"`);
    }

    if (IP_MATCH_RULE_TYPES.has(type) && !hasNoResolveParam(parts, paramStart)) {
        addFinding("High", "ip-rule-missing-no-resolve", `Rule "${trimmed}" (${type}) is missing "no-resolve"`);
    }

    if (type === "RULE-SET") {
        const provider = providers[payload];
        if (hasProviders && !provider) {
            addFinding("Error", "rule-undefined-ruleset", `Rule "${trimmed}" references undefined RULE-SET "${payload}"`);
        } else if (provider && String(provider.behavior || "").toLowerCase() === "ipcidr" && !hasNoResolveParam(parts, paramStart)) {
            addFinding(
                "High",
                "ipcidr-ruleset-missing-no-resolve",
                `Rule "${trimmed}" references ipcidr RULE-SET "${payload}" without "no-resolve"`
            );
        }
    }
}

export function auditConfigObject(config, label = "<memory>") {
    const findings = [];
    const addFinding = (severity, code, message) => {
        findings.push({ severity, code, label, message });
    };

    if (!config || typeof config !== "object" || Array.isArray(config)) {
        addFinding("Error", "invalid-config", "Config root must be a YAML mapping/object");
        return summarizeFindings(label, findings);
    }

    const providers =
        config["rule-providers"] && typeof config["rule-providers"] === "object" && !Array.isArray(config["rule-providers"])
            ? config["rule-providers"]
            : {};
    const hasProviders = Object.prototype.hasOwnProperty.call(config, "rule-providers");

    if (Object.prototype.hasOwnProperty.call(config, "dns-config")) {
        addFinding("Error", "dns-key-typo", 'Top-level key "dns-config" looks like a typo for "dns"');
    }

    const dns = config.dns;
    if (!dns || typeof dns !== "object" || Array.isArray(dns)) {
        addFinding("Error", "dns-disabled", "Missing dns block or dns.enable is not true");
    } else {
        for (const key of Object.keys(dns)) {
            const suggested = DNS_KEY_TYPOS.get(key);
            if (suggested) {
                addFinding("Error", "dns-key-typo", `DNS key "${key}" is a typo for "${suggested}"`);
            }
        }

        if (dns.enable !== true) {
            addFinding("Error", "dns-disabled", `dns.enable must be true (got ${JSON.stringify(dns.enable)})`);
        }

        const respectRules = dns["respect-rules"] === true;
        const preferH3 = dns["prefer-h3"] === true;
        const proxyServerNs = normalizeServerList(dns["proxy-server-nameserver"]);

        if (respectRules && proxyServerNs.length === 0) {
            addFinding(
                "Error",
                "respect-rules-missing-proxy-ns",
                "dns.respect-rules is true, but dns.proxy-server-nameserver is missing or empty"
            );
        }

        if (respectRules && preferH3) {
            addFinding(
                "Error",
                "respect-rules-prefer-h3-deadlock",
                "dns.respect-rules: true and dns.prefer-h3: true must not be enabled together (official deadlock warning)"
            );
        }

        const defaultNs = normalizeServerList(dns["default-nameserver"]);
        for (const entry of defaultNs) {
            const trimmed = entry.trim();
            if (!trimmed || /^system$/i.test(trimmed) || /^dhcp:\/\//i.test(trimmed)) {
                continue;
            }
            const { host } = extractHostAndScheme(trimmed);
            if (!host || net.isIP(host) === 0) {
                addFinding(
                    "Error",
                    "default-nameserver-non-ip",
                    `dns.default-nameserver contains non-IP host "${trimmed}"`
                );
            }
        }

        const mainNs = normalizeServerList(dns.nameserver);
        for (const entry of mainNs) {
            if (isPlaintextIpEntry(entry)) {
                addFinding(
                    "High",
                    "nameserver-plaintext-ip",
                    `dns.nameserver contains plaintext IP "${entry}" (use https://, tls://, quic://, or dhcp://)`
                );
            }
        }

        const policy = dns["nameserver-policy"];
        if (policy && typeof policy === "object" && !Array.isArray(policy)) {
            const firstPolicyIdx = new Map();
            const entries = Object.entries(policy);
            for (let i = 0; i < entries.length; i++) {
                const [selector, value] = entries[i];
                const lowerSelector = selector.trim().toLowerCase();
                const matchesProxySet = [];
                if (lowerSelector.startsWith("rule-set:")) {
                    const sets = selector
                        .slice(selector.indexOf(":") + 1)
                        .split(",")
                        .map((s) => s.trim())
                        .filter(Boolean);
                    for (const rawName of sets) {
                        const s = rawName.toLowerCase();
                        if (!firstPolicyIdx.has(s)) {
                            firstPolicyIdx.set(s, i);
                        }
                        if (hasProviders && !providers[rawName]) {
                            addFinding(
                                "Error",
                                "policy-undefined-ruleset",
                                `dns.nameserver-policy["${selector}"] references undefined rule-set "${rawName}"`
                            );
                        }
                        if (PROXY_POLICY_RULESETS.has(s)) {
                            matchesProxySet.push(s);
                        }
                    }
                } else if (lowerSelector.startsWith("geosite:")) {
                    const cats = lowerSelector
                        .slice("geosite:".length)
                        .split(",")
                        .map((s) => s.trim())
                        .filter(Boolean);
                    for (const c of cats) {
                        if (PROXY_POLICY_RULESETS.has(c)) {
                            matchesProxySet.push(c);
                        }
                    }
                }
                if (matchesProxySet.length > 0) {
                    const servers = normalizeServerList(value);
                    for (const srv of servers) {
                        const check = isDomesticOrPlaintextDns(srv);
                        if (check.bad) {
                            addFinding(
                                "High",
                                "policy-proxy-to-domestic-dns",
                                `dns.nameserver-policy["${selector}"] routes proxy rule-set (${matchesProxySet.join(", ")}) to ${check.reason}`
                            );
                        }
                    }
                }
            }

            const orderedChecks = [
                [["c-wl-dir"], ["container", "google", "c-dl", "telegram", "c-jp", "ai", "c-pxy"]],
                [["container", "google"], ["c-dir"]],
                [["c-dir"], ["c-dl", "telegram", "c-jp", "ai", "c-pxy"]],
                [["container", "google", "c-dl", "telegram", "c-jp", "ai", "c-pxy"], ["cn", "apple-cn", "microsoft-cn", "games-cn"]],
            ];
            for (const [beforeSets, afterSets] of orderedChecks) {
                for (const before of beforeSets) {
                    if (!firstPolicyIdx.has(before)) continue;
                    const bi = firstPolicyIdx.get(before);
                    for (const after of afterSets) {
                        if (!firstPolicyIdx.has(after)) continue;
                        const ai = firstPolicyIdx.get(after);
                        if (bi > ai) {
                            addFinding(
                                "High",
                                "policy-order-mismatch",
                                `dns.nameserver-policy places "${after}" (index ${ai}) before "${before}" (index ${bi}), violating RULE_PIPELINE precedence`
                            );
                        }
                    }
                }
            }
        }

        if (
            String(dns["fake-ip-filter-mode"] || "").trim().toLowerCase() === "rule" &&
            Array.isArray(dns["fake-ip-filter"])
        ) {
            for (const entry of dns["fake-ip-filter"]) {
                if (typeof entry !== "string") continue;
                const trimmed = entry.trim();
                const parts = splitTopLevelCommas(trimmed);
                const action = parts.length >= 2 ? (parts[parts.length - 1] || "").trim().toLowerCase() : "";
                if (action !== "real-ip" && action !== "fake-ip") {
                    addFinding(
                        "Error",
                        "fake-ip-filter-invalid-action",
                        `dns.fake-ip-filter entry "${trimmed}" must end with ",real-ip" or ",fake-ip" when fake-ip-filter-mode is "rule"`
                    );
                }
            }
        }

        const fallback = normalizeServerList(dns.fallback);
        if (fallback.length > 0) {
            addFinding(
                "Warn",
                "fallback-non-empty",
                `dns.fallback is non-empty (${fallback.length} entries); typically redundant with respect-rules + DoH nameserver + nameserver-policy`
            );
        }
    }

    if (hasProviders && dns && Array.isArray(dns["fake-ip-filter"])) {
        for (const entry of dns["fake-ip-filter"]) {
            if (typeof entry !== "string") continue;
            const parts = splitTopLevelCommas(entry.trim());
            if ((parts[0] || "").toUpperCase() === "RULE-SET") {
                const setName = parts[1] || "";
                if (setName && !providers[setName]) {
                    addFinding(
                        "Error",
                        "fake-ip-undefined-ruleset",
                        `dns.fake-ip-filter "${entry}" references undefined RULE-SET "${setName}"`
                    );
                }
            }
        }
    }

    const hasGroupsOrProxies = Array.isArray(config["proxy-groups"]) || Array.isArray(config.proxies);
    const validTargets = hasGroupsOrProxies ? new Set(BUILTIN_TARGETS) : null;
    if (validTargets) {
        for (const g of Array.isArray(config["proxy-groups"]) ? config["proxy-groups"] : []) {
            if (g && typeof g.name === "string" && g.name) validTargets.add(g.name);
        }
        for (const p of Array.isArray(config.proxies) ? config.proxies : []) {
            if (p && typeof p.name === "string" && p.name) validTargets.add(p.name);
            if (
                p &&
                typeof p.type === "string" &&
                p.type.toLowerCase() === "tailscale" &&
                p["dialer-proxy"]
            ) {
                addFinding(
                    "Error",
                    "tailscale-dialer-proxy-forbidden",
                    `Tailscale outbound "${p.name || "<unnamed>"}" must not set dialer-proxy (breaks STUN/DERP and UDP hole-punching)`
                );
            }
        }
    }

    if (Array.isArray(config.rules)) {
        for (const rule of config.rules) {
            if (typeof rule === "string") {
                auditSingleRule(rule, { isLeaf: false, providers, hasProviders, validTargets, addFinding });
            }
        }
        const hasDesktopTailscaleDirect = config.rules.some(
            (r) => typeof r === "string" && /^IP-CIDR,\s*100\.64\.0\.0\/10,\s*DIRECT(?:\s*,.*)?$/i.test(r.trim())
        );
        const bypassesTsNet =
            dns &&
            Array.isArray(dns["fake-ip-filter"]) &&
            dns["fake-ip-filter"].some(
                (entry) => typeof entry === "string" && /\bts\.net\b/i.test(entry)
            );
        if (hasDesktopTailscaleDirect && bypassesTsNet) {
            const policyObj =
                dns["nameserver-policy"] &&
                typeof dns["nameserver-policy"] === "object" &&
                !Array.isArray(dns["nameserver-policy"])
                    ? dns["nameserver-policy"]
                    : {};
            const hasTsNetPolicy = Object.keys(policyObj).some((selector) =>
                selector.toLowerCase().includes("ts.net")
            );
            if (!hasTsNetPolicy) {
                addFinding(
                    "Warn",
                    "tailscale-missing-magicdns-policy",
                    'desktop-official Tailscale rules detected without "+.ts.net" in dns.nameserver-policy (MagicDNS may leak to public DoH)'
                );
            }
        }
    }

    return summarizeFindings(label, findings);
}

function summarizeFindings(label, findings) {
    const counts = { Error: 0, High: 0, Warn: 0 };
    for (const f of findings) {
        counts[f.severity] = (counts[f.severity] || 0) + 1;
    }
    return {
        label,
        counts,
        ok: counts.Error === 0 && counts.High === 0,
        findings,
    };
}

export function checkWindowsSmhnr() {
    if (process.platform !== "win32") {
        return {
            checked: false,
            severity: "Warn",
            message: "Skipped Windows SMHNR registry check on non-Windows host.",
        };
    }
    try {
        const out = execFileSync(
            "reg",
            ["query", "HKLM\\SOFTWARE\\Policies\\Microsoft\\Windows NT\\DNSClient", "/v", "DisableSmartNameResolution"],
            { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }
        );
        const match = out.match(/DisableSmartNameResolution\s+REG_DWORD\s+(0x[0-9a-f]+|\d+)/i);
        const value = match ? parseInt(match[1], match[1].startsWith("0x") ? 16 : 10) : null;
        if (value === 1) {
            return {
                checked: true,
                disabled: true,
                value,
                severity: "Info",
                message: "Windows SMHNR is disabled (DisableSmartNameResolution=1).",
            };
        }
        return {
            checked: true,
            disabled: false,
            value,
            severity: "Warn",
            message: `Windows SMHNR is not disabled (DisableSmartNameResolution=${value ?? "unset"}). Advisory only: consider setting Group Policy "Turn off smart multi-homed name resolution" = Enabled (see docs/desktop-troubleshooting-and-tuning.md).`,
        };
    } catch {
        return {
            checked: true,
            disabled: false,
            value: null,
            severity: "Warn",
            message:
                'Windows SMHNR key DisableSmartNameResolution is unset (default enabled). Advisory only: see docs/desktop-troubleshooting-and-tuning.md (no registry changes performed).',
        };
    }
}

function parseCliArgs(argv) {
    const files = [];
    let checkSmhnr = false;
    let jsonOut = false;
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--file") {
            const next = argv[i + 1];
            if (!next) {
                throw new Error("--file requires a path argument");
            }
            files.push(path.resolve(process.cwd(), next));
            i += 1;
        } else if (arg === "--check-windows-smhnr") {
            checkSmhnr = true;
        } else if (arg === "--json") {
            jsonOut = true;
        } else if (arg === "--help" || arg === "-h") {
            return { help: true, files, checkSmhnr, jsonOut };
        } else {
            throw new Error(`Unknown argument: ${arg}`);
        }
    }
    return { help: false, files, checkSmhnr, jsonOut };
}

export async function runCli(argv = process.argv.slice(2)) {
    const opts = parseCliArgs(argv);
    if (opts.help) {
        console.log("Usage: node scripts/audit-dns-config.mjs [--file <path>] [--check-windows-smhnr] [--json]");
        return 0;
    }

    const reports = [];
    if (opts.files.length > 0) {
        for (const f of opts.files) {
            const cfg = await loadYamlFile(f);
            reports.push(auditConfigObject(cfg, f));
        }
    } else {
        const basePath = path.join(REPO_ROOT, "config/new-clash-config.yaml");
        const baseCfg = await loadYamlFile(basePath);
        reports.push(auditConfigObject(baseCfg, "config/new-clash-config.yaml"));

        const mockCfg = buildMockSubscriptionConfig(baseCfg);
        const { config: renderedCfg } = renderConfigWithScript(mockCfg);
        reports.push(
            auditConfigObject(renderedCfg, "config/new-clash-config.yaml + config/custom-clash-script.js")
        );
    }

    const smhnr = opts.checkSmhnr ? checkWindowsSmhnr() : null;
    const blockingErrors = reports.reduce((sum, r) => sum + r.counts.Error, 0);
    const blockingHighs = reports.reduce((sum, r) => sum + r.counts.High, 0);
    const totalWarns = reports.reduce((sum, r) => sum + r.counts.Warn, 0);
    const ok = blockingErrors === 0 && blockingHighs === 0;

    if (opts.jsonOut) {
        console.log(JSON.stringify({ ok, blockingErrors, blockingHighs, totalWarns, reports, smhnr }, null, 2));
    } else {
        for (const r of reports) {
            console.log(
                `[audit-dns] ${r.label}: Error=${r.counts.Error}, High=${r.counts.High}, Warn=${r.counts.Warn}`
            );
            for (const f of r.findings) {
                console.log(`  - [${f.severity}] (${f.code}) ${f.message}`);
            }
        }
        if (smhnr) {
            console.log(`[windows-smhnr] [${smhnr.severity}] ${smhnr.message}`);
        }
        console.log(
            `[audit-dns] SUMMARY: ${ok ? "PASS" : "FAIL"} (Error=${blockingErrors}, High=${blockingHighs}, Warn=${totalWarns})`
        );
    }
    return ok ? 0 : 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
    runCli().then(
        (code) => process.exit(code),
        (err) => {
            console.error("[audit-dns] Fatal error:", err?.message || err);
            process.exit(2);
        }
    );
}
